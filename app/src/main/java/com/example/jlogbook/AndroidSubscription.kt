package com.example.jlogbook

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.time.Instant
import kotlin.coroutines.resume

// Manages store purchases and uses the Web Access account as the only entitlement source.
internal class AndroidSubscription(
    private val activity: MainActivity,
    private val state: LogbookState,
    private val scope: CoroutineScope
) {
    private data class Offer(val product: ProductDetails, val token: String, val price: String)

    private val operations = Mutex()
    private var catalog by mutableStateOf<JSONObject?>(null)
    private var verified by mutableStateOf(state.cachedBillingAccount())
    private var verifiedIdentity by mutableStateOf(state.billingIdentity)
    private var offer by mutableStateOf<Offer?>(null)
    private var client: BillingClient? = null
    private var openingCheckout by mutableStateOf(false)

    var busy by mutableStateOf(false)
        private set
    var feedback by mutableStateOf<String?>(null)
        private set

    val enabled get() = catalog?.optBoolean("enabled") == true
    val active get() = state.webEnabled && verifiedIdentity == state.billingIdentity &&
        verified?.optBoolean("active") == true && verified?.optLong("expiresAt", 0L)?.let {
            val limit = verified?.optLong("cachedUntil", it) ?: it
            minOf(it, limit) > Instant.now().epochSecond
        } == true
    val billingStore get() = verified?.text("store")
    val price get() = offer?.price
    val canPurchase get() = enabled && !active && !busy && !openingCheckout &&
        verified != null && verifiedIdentity == state.billingIdentity && offer != null

    fun refresh() = perform(clearFeedback = false) {
        catalog = state.billingConfiguration()
        if (!enabled || !state.webEnabled) {
            verified = null
            if (!enabled) {
                offer = null
                feedback = "Subscriptions are currently unavailable."
            }
            return@perform
        }
        updateStatus()
        if (active) {
            feedback = null
        } else {
            if (restorePlayPurchase()) return@perform
            offer = annualOffer()
        }
    }

    fun quote() = perform {
        catalog = state.billingConfiguration()
        check(enabled) { "Subscriptions are currently unavailable." }
        offer = annualOffer()
        if (offer == null) feedback = "The annual plan is currently unavailable in Google Play."
    }

    fun restore() = perform {
        updateStatus()
        if (active || restorePlayPurchase()) return@perform
        feedback = "No active subscription was found for this JLogbook account."
        if (offer == null) offer = annualOffer()
    }

    fun subscribe() = perform {
        val latest = updateStatus()
        if (active || restorePlayPurchase()) return@perform
        val annual = annualOffer() ?: error("The annual plan is currently unavailable in Google Play.")
        offer = annual
        val selection = BillingFlowParams.ProductDetailsParams.newBuilder()
            .setProductDetails(annual.product).setOfferToken(annual.token).build()
        val flow = BillingFlowParams.newBuilder().setProductDetailsParamsList(listOf(selection))
            .setObfuscatedAccountId(latest.getString("googleAccountToken")).build()
        val billing = connectedClient()
        openingCheckout = true
        val result = billing.launchBillingFlow(activity, flow)
        if (result.responseCode != BillingResponseCode.OK) {
            openingCheckout = false
            if (result.responseCode == BillingResponseCode.ITEM_ALREADY_OWNED) restorePlayPurchase()
            else result.checkBilling()
        }
    }

    fun manage() {
        val address = if (billingStore == "apple") "https://apps.apple.com/account/subscriptions"
        else "https://play.google.com/store/account/subscriptions?package=com.bencornett.jlogbook"
        activity.openWebsite(address)
    }

    fun close() { client?.endConnection() }

    private fun perform(clearFeedback: Boolean = true, operation: suspend () -> Unit) {
        scope.launch {
            operations.withLock {
                busy = true
                if (clearFeedback) feedback = null
                try {
                    operation()
                } catch (error: TimeoutCancellationException) {
                    feedback = "Google Play took too long to respond. Try again."
                } catch (error: CancellationException) {
                    throw error
                } catch (error: ServiceError) {
                    if (error.status == 401 || error.status == 404 && error.code == "web_access_off") {
                        verified = null
                    }
                    feedback = when (error.code) {
                        "subscription_not_active" -> "Google Play hasn’t confirmed an active subscription yet."
                        "unknown_action", "subscriptions_unavailable" -> "Subscriptions are currently unavailable."
                        else -> "JLogbook couldn’t check your subscription. Try again shortly."
                    }
                } catch (error: IllegalStateException) {
                    feedback = error.localizedMessage ?: "JLogbook couldn't complete the subscription check."
                } catch (_: Exception) {
                    feedback = "JLogbook couldn’t check your subscription. Try again shortly."
                } finally {
                    busy = false
                }
            }
        }
    }

    private suspend fun updateStatus(reference: String? = null): JSONObject {
        val identity = state.billingIdentity
        val result = state.billingAccount(reference)
        verifiedIdentity = identity
        verified = result
        return result
    }

    private suspend fun restorePlayPurchase(): Boolean {
        val product = catalog?.text("googleProduct") ?: return false
        val owner = verified?.text("googleAccountToken") ?: return false
        val billing = connectedClient()
        val query = QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.SUBS).build()
        val purchases = withTimeout(15000) {
            suspendCancellableCoroutine { continuation ->
                billing.queryPurchasesAsync(query) { result, entries ->
                    continuation.resume(result to entries)
                }
            }
        }
        purchases.first.checkBilling()
        val matching = purchases.second.filter { entry -> entry.productsList.any { it.productId == product } }
        if (matching.any { it.accountIdentifiers?.obfuscatedAccountId != owner }) {
            error("This Google Play subscription is linked to a different JLogbook account. Connect that account to restore access.")
        }
        val purchased = matching.filter { it.purchaseState == Purchase.PurchaseState.PURCHASED && !it.isSuspended }
        purchased.maxByOrNull { it.purchaseTime }?.let {
            updateStatus(it.purchaseToken)
            return active
        }
        if (matching.any { it.purchaseState == Purchase.PurchaseState.PENDING }) {
            feedback = "Your Google Play purchase is pending."
            return true
        }
        return false
    }

    private suspend fun annualOffer(): Offer? {
        val googleProduct = catalog?.text("googleProduct") ?: return null
        val basePlan = catalog?.text("googlePlan") ?: return null
        val billing = connectedClient()
        val request = QueryProductDetailsParams.Product.newBuilder().setProductId(googleProduct)
            .setProductType(BillingClient.ProductType.SUBS).build()
        val query = QueryProductDetailsParams.newBuilder().setProductList(listOf(request)).build()
        val (result, response) = withTimeout(15000) {
            suspendCancellableCoroutine { continuation ->
                billing.queryProductDetailsAsync(query) { result, response ->
                    continuation.resume(result to response)
                }
            }
        }
        result.checkBilling()
        val product = response.productDetailsList.singleOrNull { it.productId == googleProduct } ?: return null
        val annual = product.subscriptionOfferDetails?.singleOrNull { it.basePlanId == basePlan && it.offerId == null } ?: return null
        val price = annual.pricingPhases.pricingPhaseList.singleOrNull { it.billingPeriod == "P1Y" } ?: return null
        return Offer(product, annual.offerToken, price.formattedPrice)
    }

    private suspend fun connectedClient(): BillingClient {
        val billing = client ?: BillingClient.newBuilder(activity.applicationContext)
            .setListener { result, purchases ->
                perform {
                    openingCheckout = false
                    when (result.responseCode) {
                        BillingResponseCode.OK -> {
                            val purchased = purchases.orEmpty()
                            val pending = purchased.any { it.purchaseState == Purchase.PurchaseState.PENDING }
                            if (!restorePlayPurchase() && pending) feedback = "Your Google Play purchase is pending."
                        }
                        BillingResponseCode.USER_CANCELED -> Unit
                        BillingResponseCode.ITEM_ALREADY_OWNED -> restorePlayPurchase()
                        else -> result.checkBilling()
                    }
                }
            }
            .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
            .enableAutoServiceReconnection().build().also { client = it }
        if (billing.isReady) return billing
        val result = withTimeout(15000) {
            suspendCancellableCoroutine { continuation ->
                billing.startConnection(object : BillingClientStateListener {
                    override fun onBillingSetupFinished(result: BillingResult) { continuation.resume(result) }
                    override fun onBillingServiceDisconnected() = Unit
                })
            }
        }
        result.checkBilling()
        return billing
    }
}

private fun BillingResult.checkBilling() {
    check(responseCode == BillingResponseCode.OK) { "Google Play billing is unavailable. Check the Play Store and try again." }
}

@Composable
internal fun SubscriptionScreen(
    state: LogbookState, subscription: AndroidSubscription, open: (Screen) -> Unit, close: (() -> Unit)? = null
) {
    var showLink by rememberSaveable { mutableStateOf(false) }
    var showSubscribe by rememberSaveable { mutableStateOf(false) }
    val p = PaletteNow.current
    val content: @Composable () -> Unit = {
        Panel {
            PanelTitle("JLogbook subscription", "book")
            if (subscription.active) {
                val store = if (subscription.billingStore == "apple") "the App Store" else "Google Play"
                Txt("Active · Billed by $store", bold = true, color = p.green)
                ButtonTile("Manage subscription", "globe", primary = false) { subscription.manage() }
            } else if (!state.webEnabled) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ButtonTile("Already subscribed?", modifier = Modifier.weight(1f), primary = false) {
                        showLink = true
                        showSubscribe = false
                    }
                    ButtonTile("Subscribe", modifier = Modifier.weight(1f)) {
                        showSubscribe = true
                        showLink = false
                        subscription.quote()
                    }
                }
                if (showLink) {
                    Txt("Connect the logbook associated with your subscription. We’ll check your access after you connect.")
                    ButtonTile("Connect iPad", "devices") { open(Screen("pair")) }
                    ButtonTile("Recover without your iPad", "backup", primary = false) { open(Screen("web-recovery")) }
                }
                if (showSubscribe) {
                    subscription.price?.let { Txt("$it per year. Renews annually unless cancelled in Google Play.", color = p.muted) }
                    Txt("Connect a private JLogbook account to keep your subscription available across devices.")
                    ButtonTile("Create a JLogbook account", "plus", enabled = subscription.price != null && !subscription.busy) {
                        state.message = Message("Create a private JLogbook account?",
                            "This uploads this device’s flights, simulator sessions and corrections to your private logbook account. You can then subscribe through Google Play.",
                            "globe", "Continue", "Cancel", { state.enableWeb {} })
                    }
                }
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ButtonTile("Already subscribed?", modifier = Modifier.weight(1f), primary = false,
                        enabled = !subscription.busy) { subscription.restore() }
                    ButtonTile("Subscribe", modifier = Modifier.weight(1f), enabled = !subscription.busy) {
                        if (subscription.canPurchase) subscription.subscribe() else subscription.refresh()
                    }
                }
                subscription.price?.let { Txt("$it per year. Renews annually unless cancelled in Google Play.", color = p.muted) }
                ButtonTile("Connect a different logbook", "devices", primary = false, enabled = !subscription.busy) {
                    state.message = Message("Connect a different logbook?",
                        "This signs out of JLogbook Web on this phone so you can connect the account that holds your subscription.",
                        "devices", "Continue", "Cancel", { state.disconnectWeb { open(Screen("pair")) } })
                }
            }
            if (subscription.busy) Txt("Checking subscription…", color = p.muted)
            subscription.feedback?.let { Txt(it, color = p.muted) }
        }
    }
    if (close == null) {
        Column(Modifier.fillMaxWidth()) {
            PhoneHeader("JLogbook", state.night, state::setNight, import = {}, add = {}, sync = {})
            FlowPage { content() }
        }
    } else {
        SheetPage("Subscription", "book", close, content = { content() })
    }
}
