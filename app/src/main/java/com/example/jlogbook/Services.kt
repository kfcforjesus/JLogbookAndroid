package com.example.jlogbook

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.zip.Deflater
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal val portal = if (BuildConfig.SUBSCRIPTION_SANDBOX) {
    "https://jtools.com.au/JLogbookSandbox/"
} else {
    "https://jtools.com.au/JLogbook/"
}

internal val subscriptionSandboxSuffix = if (BuildConfig.SUBSCRIPTION_SANDBOX) ".subscription-sandbox" else ""
internal const val cwpOrigin = "https://roc.jetstar.com"
internal const val cwpRevisionPage = "$cwpOrigin/CWP_WA/CWP_Revision.aspx"
internal const val maxSnapshot = 16 * 1024 * 1024
private const val cloudLimit = 128 * 1024 * 1024
internal const val cloudBackupInterval = 86_400L

internal class CloudBackupLimit(val retryAt: Instant) : IllegalStateException(
    "Your next cloud backup is available ${retryAt.day().label()} at ${retryAt.clock()} UTC."
)

internal fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 255) }
internal fun randomBytes(size: Int) = ByteArray(size).also(SecureRandom()::nextBytes)
internal fun token() = randomBytes(32).hex()
internal fun urlEncode(value: String) = URLEncoder.encode(value, "UTF-8")
internal fun digest(value: ByteArray) = MessageDigest.getInstance("SHA-256").digest(value)
internal class ServiceError(val status: Int, val code: String, message: String) : Exception(message)

internal data class Reply(val status: Int, val bytes: ByteArray, val location: String? = null, val cookies: List<String> = emptyList()) {
    fun document() = JSONObject(bytes.toString(Charsets.UTF_8))
}

internal open class Transport {
    open fun call(
        url: String, method: String, headers: Map<String, String>, body: ByteArray? = null,
        limit: Int = maxSnapshot, timeout: Int = 30_000, prefixOnly: Boolean = false
    ): Reply {
        val uri = URI(url)
        require(uri.scheme == "https" && uri.host != null && uri.userInfo == null &&
            uri.fragment == null && uri.port in listOf(-1, 443)) { "The service address is invalid." }
        val connection = uri.toURL().openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 20_000
            connection.readTimeout = timeout
            connection.requestMethod = method
            headers.forEach(connection::setRequestProperty)
            if (body != null) {
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
            }
            val status = connection.responseCode
            val location = connection.getHeaderField("Location")
            val cookies = connection.headerFields.entries.filter { it.key.equals("Set-Cookie", true) }.flatMap { it.value }
            if (status in 300..399) return Reply(status, byteArrayOf(), location, cookies)
            val size = if (status in 200..299) limit else 8192
            require(prefixOnly || connection.contentLengthLong <= size) { "The server response is too large." }
            val bytes = (if (status in 200..299) connection.inputStream else connection.errorStream)
                ?.use { input ->
                    if (!prefixOnly) input.readBounded(size) else {
                        val output = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(16_384)
                        while (output.size() < size) {
                            val count = input.read(buffer, 0, minOf(buffer.size, size - output.size()))
                            if (count == -1) break
                            output.write(buffer, 0, count)
                        }
                        output.toByteArray()
                    }
                } ?: byteArrayOf()
            return Reply(status, bytes, location, cookies)
        } finally {
            connection.disconnect()
        }
    }
}

internal class WebApi(private val transport: Transport = Transport()) {
    fun call(action: String, credential: String? = null, request: JSONObject? = null): JSONObject {
        require(action.matches(Regex("[a-z-]+")))
        val body = request?.toString()?.toByteArray()
        require((body?.size ?: 0) <= maxSnapshot) { "This logbook is too large for web sync." }
        val headers = mutableMapOf("Accept" to "application/json", "User-Agent" to "JLogbook Android/1.0")
        if (action == "download") headers["X-JLog-Roster-Sync"] = "1"
        credential?.let { headers["X-JLog-Device-Token"] = it }
        body?.let { headers["Content-Type"] = "application/json" }
        val reply = transport.call(portal + "api.php?action=" + action, if (body == null) "GET" else "POST", headers, body, timeout = 90_000)
        if (reply.status == 200) return reply.document()
        val code = runCatching { reply.document().text("error") }.getOrDefault("")
        val message = when (code) {
            "device_link_expired" -> "The linking code has expired. Generate a new code."
            "device_link_unapproved" -> "Approve this device on your connected iPad or iPhone first."
            "device_already_connected" -> "This device is already connected."
            "phone_already_linked" -> "This phone can connect to one iPad. Finish or disconnect your current connection first."
            "ipad_required" -> "Enter the linking code displayed on your iPad."
            "last_connected_device" -> "Connect another device before disconnecting this phone."
            "opening_balance_conflict" -> "The linked devices have different opening totals. Their saved totals have been kept."
            "web_access_off" -> "This device’s Web access is inactive."
            "profile_changed" -> "The pilot profile changed. Load the latest copy and try again."
            "invalid_recovery_key" -> "The recovery key is invalid."
            "invalid_device" -> if (action == "device-link-start") "This JLogbook server does not yet support Android pairing." else "This device could not be identified."
            else -> when (reply.status) {
                404 -> if (action.startsWith("device-link") && code == "unknown_action")
                    "Device linking is unavailable on this server." else "The requested Web access record is unavailable."
                409 -> "The logbook changed during sync. Try again."
                413 -> "The logbook is too large for web sync."
                429 -> "Too many requests. Wait a moment and try again."
                else -> "JLogbook Web is unavailable (HTTP ${reply.status})."
            }
        }
        throw ServiceError(reply.status, code, message)
    }
}

// Uses the dedicated JRoster receiving key independently of the Web Access account.
internal class JRosterRelayApi(private val transport: Transport = Transport()) {
    fun start(key: String): JSONObject = call("jroster-start", key, request = JSONObject())

    fun pull(key: String, revision: String?, statusOnly: Boolean): JSONObject {
        val query = (revision?.let { "&revision=" + urlEncode(it) } ?: "") +
            if (statusOnly) "&metadata=1" else ""
        return call("jroster-pull", key, query = query)
    }

    fun disconnect(key: String) {
        call("jroster-disconnect", key, request = JSONObject())
    }

    private fun call(action: String, key: String, query: String = "", request: JSONObject? = null): JSONObject {
        require(key.matches(Regex("[0-9a-f]{64}"))) { "Connect JRoster again to check for flights." }
        val body = request?.toString()?.toByteArray()
        val reply = transport.call("${portal}api.php?action=$action$query", if (body == null) "GET" else "POST",
            mapOf("Accept" to "application/json", "Content-Type" to "application/json", "X-JLog-Roster-Token" to key),
            body, limit = 8_000_000)
        if (reply.status == 200) return reply.document()
        val code = runCatching { reply.document().text("error") }.getOrDefault("")
        val message = when (code) {
            "roster_link_expired" -> "The JRoster connection expired. Connect again to resume importing."
            "roster_link_exists" -> "Disconnect the existing JRoster connection before pairing again."
            else -> "JLogbook couldn’t reach the JRoster connection. Try again."
        }
        throw ServiceError(reply.status, code, message)
    }
}

internal class DeviceSecrets(context: Context) {
    private val preferences = context.getSharedPreferences("private-credentials$subscriptionSandboxSuffix", Context.MODE_PRIVATE)
    private val keyAlias = "jlogbook.private.credentials.v1$subscriptionSandboxSuffix"

    @Synchronized
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(keyAlias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(keyAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    fun clear() {
        check(preferences.edit().clear().commit()) { "JLogbook couldn’t clear stored credentials." }
    }

    fun read(name: String): JSONObject? {
        val value = preferences.getString(name, null) ?: return null
        val bytes = Base64.decode(value, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        cipher.updateAAD(name.toByteArray())
        return JSONObject(cipher.doFinal(bytes, 12, bytes.size - 12).toString(Charsets.UTF_8))
    }

    fun write(name: String, value: JSONObject?) {
        val editor = preferences.edit()
        if (value == null) editor.remove(name) else {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            cipher.updateAAD(name.toByteArray())
            val cipherText = cipher.iv + cipher.doFinal(value.toString().toByteArray())
            editor.putString(name, Base64.encodeToString(cipherText, Base64.NO_WRAP))
        }
        check(editor.commit()) { "JLogbook couldn’t save this device’s connection." }
    }
}

internal class CloudKey private constructor(private val secret: ByteArray) {
    val code get() = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(secret)

    // Keep locally stored keys readable by older builds.
    val storedCode get() = "JL1" + secret.hex().uppercase()
    val bearer get() = derive("jlog backup account v1").hex()

    private fun derive(label: String): ByteArray {
        fun hmac(key: ByteArray, input: ByteArray) = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(input)
        }
        return hmac(hmac(ByteArray(32), secret), label.toByteArray() + 1.toByte())
    }

    fun seal(payload: JSONObject): ByteArray {
        val data = payload.toString().toByteArray()
        require(data.size <= cloudLimit - 28) { "The snapshot is too large." }
        val nonce = randomBytes(12)
        val cipher = cipher(Cipher.ENCRYPT_MODE, nonce)
        return nonce + cipher.doFinal(compressCloudBackup(data))
    }

    fun open(payload: ByteArray): JSONObject {
        require(payload.size in 28..cloudLimit) { "The snapshot is damaged or too large." }
        val cipher = cipher(Cipher.DECRYPT_MODE, payload.copyOfRange(0, 12))
        val plaintext = openCloudBackupPayload(cipher.doFinal(payload, 12, payload.size - 12))
        return JSONObject(plaintext.toString(Charsets.UTF_8)).also {
            require(it.optInt("version") == 1) { "This backup version is not supported." }
            validatedBackup(it.getJSONObject("logbook"))
        }
    }

    private fun cipher(mode: Int, nonce: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, SecretKeySpec(derive("jlog backup encryption v1"), "AES"), GCMParameterSpec(128, nonce))
        updateAAD("JLog cloud snapshot v1".toByteArray())
    }

    companion object {
        private const val invalidCode = "Enter a valid JLogbook recovery code."

        fun fresh() = CloudKey(randomBytes(32))

        fun read(code: String): CloudKey {
            val compact = code.filterNot(Char::isWhitespace)
            if (compact.length == 43) {
                val bytes = try {
                    java.util.Base64.getUrlDecoder().decode(compact)
                } catch (_: IllegalArgumentException) {
                    throw IllegalArgumentException(invalidCode)
                }
                val key = CloudKey(bytes)
                require(bytes.size == 32 && key.code == compact) { invalidCode }
                return key
            }

            val digits = compact.uppercase().filterNot { it == '-' }
            require(digits.matches(Regex("JL1[0-9A-F]{64}"))) { invalidCode }
            return CloudKey(digits.drop(3).chunked(2).map { it.toInt(16).toByte() }.toByteArray())
        }
    }
}

// Raw DEFLATE after the same marker and big-endian plaintext length used on iOS.
private val compressedBackupMarker = "JLOGZ1".toByteArray(Charsets.US_ASCII)
private val compressedBackupHeaderSize = compressedBackupMarker.size + Int.SIZE_BYTES

private fun compressCloudBackup(source: ByteArray): ByteArray {
    val capacity = source.size - compressedBackupHeaderSize - 1
    if (capacity < 1) return source
    val output = ByteArray(capacity)
    val compressor = Deflater(Deflater.DEFAULT_COMPRESSION, true)
    try {
        compressor.setInput(source)
        compressor.finish()
        val count = compressor.deflate(output)
        if (!compressor.finished()) return source
        return ByteBuffer.allocate(compressedBackupHeaderSize + count)
            .put(compressedBackupMarker).putInt(source.size).put(output, 0, count).array()
    } finally {
        compressor.end()
    }
}

private fun openCloudBackupPayload(source: ByteArray): ByteArray {
    if (source.size < compressedBackupMarker.size ||
        !source.copyOf(compressedBackupMarker.size).contentEquals(compressedBackupMarker)) return source
    val invalid = "JLogbook couldn’t verify this compressed backup."
    require(source.size > compressedBackupHeaderSize) { invalid }
    val size = ByteBuffer.wrap(source, compressedBackupMarker.size, Int.SIZE_BYTES).int
    require(size in 1..cloudLimit - 28) { invalid }
    val output = ByteArray(size + 1)
    val inflater = Inflater(true)
    try {
        inflater.setInput(source, compressedBackupHeaderSize, source.size - compressedBackupHeaderSize)
        var written = 0
        while (!inflater.finished() && written < output.size) {
            val count = inflater.inflate(output, written, output.size - written)
            if (count == 0) break
            written += count
        }
        require(inflater.finished() && written == size && inflater.remaining == 0) { invalid }
        return output.copyOf(size)
    } catch (error: java.util.zip.DataFormatException) {
        throw IllegalArgumentException(invalid, error)
    } finally {
        inflater.end()
    }
}

internal class CloudApi(private val transport: Transport = Transport()) {
    fun versions(key: CloudKey): List<JSONObject> =
        JSONArray(call("list", key).bytes.toString(Charsets.UTF_8)).objects()

    fun enroll(key: CloudKey) {
        call("enroll", key, byteArrayOf())
    }

    fun upload(key: CloudKey, document: JSONObject): JSONObject =
        call("upload", key, key.seal(document)).document()

    fun download(key: CloudKey, version: JSONObject): JSONObject {
        val id = version.text("id")
        require(Regex("[a-f0-9]{64}").matches(id))
        val data = call("download", key, id = id).bytes
        require(data.size == version.whole("bytes") && digest(data).hex() == id) { "The snapshot didn’t match the chosen backup." }
        return key.open(data)
    }

    private fun call(action: String, key: CloudKey, body: ByteArray? = null, id: String? = null): Reply {
        val url = "https://backup.jtools.com.au/backup.php?action=$action" + (id?.let { "&id=$it" } ?: "")
        val headers = mutableMapOf("Authorization" to "Bearer ${key.bearer}")
        if (body != null) headers["Content-Type"] = "application/octet-stream"
        val reply = transport.call(url, if (body == null) "GET" else "POST", headers, body,
            limit = if (action == "download") cloudLimit else 32_768, timeout = 120_000)
        if (action == "upload" && reply.status == 429) {
            val retryAt = runCatching {
                val failure = reply.document()
                if (failure.text("error") == "backup_interval") Instant.parse(failure.text("retryAt")) else null
            }.getOrNull()
            if (retryAt != null) throw CloudBackupLimit(retryAt)
        }
        if (reply.status != 200) throw ServiceError(reply.status, "", when (reply.status) {
            401, 403 -> "The backup service could not authorize this recovery code."
            404 -> "The backup account or version could not be found."
            429 -> "The backup service is busy. Try again later."
            else -> "Cloud Backup is unavailable (HTTP ${reply.status})."
        })
        return reply
    }
}

internal fun JSONObject.asWebProfile(iso: Boolean): JSONObject {
    val profile = copy()
    fun convert(objectValue: JSONObject, field: String) {
        if (objectValue.isNull(field)) return
        if (iso) objectValue.put(field, objectValue.number(field)?.instant()?.day().toString() + "T00:00:00Z")
        else objectValue.put(field, Instant.parse(objectValue.text(field)).apple())
    }
    convert(profile, "dateOfBirth")
    profile.optJSONObject("companyHistory")?.let { history ->
        convert(history, "joinedOn")
        history.list("training").forEach { event ->
            convert(event, "startedOn")
            convert(event, "checkedToLineOn")
        }
    }
    return profile
}

internal fun linkedCareerPayload(profile: JSONObject): JSONObject? {
    val name = profile.text("fullName").trim()
    val history = profile.optJSONObject("companyHistory")
    val birth = profile.number("dateOfBirth")
    if (name.isBlank() || (history == null && birth == null)) return null
    return json("fullName" to name).apply {
        if (birth != null) put("dateOfBirth", birth)
        if (history != null) put("companyHistory", history)
    }.asWebProfile(iso = true)
}

internal fun applyLinkedCareer(book: JSONObject, snapshot: JSONObject): JSONObject {
    val career = snapshot.optJSONObject("career") ?: return book
    val name = career.text("fullName").trim()
    if (name.isBlank()) return book

    val incoming = career.asWebProfile(iso = false)
    val current = book.optJSONObject("profile") ?: JSONObject()
    val updated = current.copy()
    if (updated.text("fullName").isBlank()) updated.put("fullName", name)
    val savedHistory = current.optJSONObject("companyHistory")
    val previous = book.text("linkedCareerFingerprint")
    var fingerprint = previous
    incoming.optJSONObject("companyHistory")?.let { history ->
        val canApply = savedHistory == null || savedHistory.same(history) ||
            digest(savedHistory.canonical().toByteArray()).hex() == previous
        val savedBirth = current.number("dateOfBirth")
        if (canApply && (savedBirth == null || (history.number("joinedOn") ?: savedBirth) >= savedBirth)) {
            updated.put("companyHistory", history)
            fingerprint = digest(history.canonical().toByteArray()).hex()
        }
    }
    val birthday = incoming.number("dateOfBirth")
    if (updated.number("dateOfBirth") == null && birthday != null) {
        val joining = updated.optJSONObject("companyHistory")?.number("joinedOn")
        if (joining == null || birthday <= joining) updated.put("dateOfBirth", birthday)
    }
    return if (updated.same(current) && fingerprint == previous) book else book.copy().apply {
        put("profile", updated)
        if (fingerprint.isNotEmpty()) put("linkedCareerFingerprint", fingerprint)
    }
}
