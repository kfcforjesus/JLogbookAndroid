'use strict';

// Calculations shared by the roster, flight history and rolling-limit reports.
const ReportData = (() => {
  const dayMs = 86400000;
  const fallbackZone = 'Australia/Melbourne';
  const zoneFormats = new Map();
  const zoneDays = new Map();

  function civilDate(value, zone) {
    if (!zoneFormats.has(zone)) {
      zoneFormats.set(zone, new Intl.DateTimeFormat('en-CA', {timeZone: zone, year: 'numeric', month: '2-digit', day: '2-digit'}));
    }
    const parts = Object.fromEntries(zoneFormats.get(zone).formatToParts(value).map(part => [part.type, part.value]));
    return parts.year + '-' + parts.month + '-' + parts.day;
  }

  function moveDay(date, relative) {
    return new Date(Date.parse(date + 'T00:00:00Z') + relative * dayMs).toISOString().slice(0, 10);
  }

  function midnight(date, zone) {
    const key = zone + '/' + date;
    if (zoneDays.has(key)) return zoneDays.get(key);
    const nominal = Date.parse(date + 'T00:00:00Z');
    let left = nominal - dayMs;
    let right = nominal + dayMs;
    while (right - left > 1000) {
      const middle = Math.floor((left + right) / 2000) * 1000;
      if (civilDate(middle, zone) < date) left = middle;
      else right = middle;
    }
    zoneDays.set(key, right);
    return right;
  }

  function firstIndex(values, predicate) {
    let left = 0, right = values.length;
    while (left < right) {
      const mid = Math.floor((left + right) / 2);
      if (predicate(values[mid])) right = mid;
      else left = mid + 1;
    }
    return left;
  }

  function completedDuties(rawDuties) {
    const duties = rawDuties.map(item => ({start: Date.parse(item.start), end: Date.parse(item.end), day: FlightData.dateKey(item.day)}))
      .filter(item => Number.isFinite(item.start) && item.end > item.start)
      .sort((a, b) => a.end - b.end || a.start - b.start);
    return {duties, maxDuty: duties.reduce((best, item) => Math.max(best, item.end - item.start), 0)};
  }

  function rollingSource(entries, reports) {
    const timed = [];
    const logged = [];
    for (const entry of entries) {
      if (entry.kind !== 'flight' || !entry.date) continue;
      const start = Date.parse(entry.date);
      const end = Date.parse(entry.onBlock);
      if (!Number.isFinite(start)) continue;
      if (entry.hasBlockTimes && end > start) timed.push({start, end});
      else logged.push({day: FlightData.dateKey(entry.date), minutes: entry.minutes});
    }
    timed.sort((a, b) => a.end - b.end);
    logged.sort((a, b) => a.day.localeCompare(b.day));
    const timedSums = timed.reduce((sums, item) => { sums.push(sums.at(-1) + item.end - item.start); return sums; }, [0]);
    const loggedSums = logged.reduce((sums, item) => { sums.push(sums.at(-1) + item.minutes); return sums; }, [0]);
    const maxFlight = timed.reduce((best, item) => Math.max(best, item.end - item.start), 0);
    const days = (reports?.days || []).map(item => ({...item, day: FlightData.dateKey(item.date)})).sort((a, b) => a.day.localeCompare(b.day));
    return {timed, timedSums, logged, loggedSums, maxFlight, days, ...completedDuties(reports?.duties || [])};
  }

  function baseFor(source, day) {
    let index = firstIndex(source.days, item => item.day > day) - 1;
    while (index >= 0 && !source.days[index].base) index--;
    return source.days[index] || {base: '', zone: fallbackZone};
  }

  function minutesWithin(source, start, cutoff, date, zone, duty) {
    if (duty) {
      const coverage = source.days.slice(firstIndex(source.days, item => item.day >= civilDate(start, zone)),
        firstIndex(source.days, item => item.day > date)).length;
      if (!coverage) return {minutes: null, coverage};
      const latest = firstIndex(source.duties, item => item.end > cutoff);
      const earliest = firstIndex(source.duties, item => item.end > start);
      const candidates = source.duties.slice(earliest, latest).sort((a, b) => a.start - b.start);
      let edge = start;
      let total = 0;
      for (const item of candidates) {
        const clipped = Math.max(item.start, edge);
        if (item.end > clipped) {
          total += item.end - clipped;
          edge = item.end;
        }
      }
      return {minutes: Math.round(total / 60000), coverage};
    }
    const first = firstIndex(source.timed, item => item.end > start);
    const last = firstIndex(source.timed, item => item.end > cutoff);
    const fullStart = Math.min(last, firstIndex(source.timed, item => item.end >= start + source.maxFlight));
    let total = source.timedSums[last] - source.timedSums[fullStart];
    for (const entry of source.timed.slice(first, fullStart)) total += Math.max(0, entry.end - Math.max(start, entry.start));
    const firstDate = civilDate(start, zone);
    const firstLog = firstIndex(source.logged, item => item.day >= firstDate);
    const lastLog = firstIndex(source.logged, item => item.day > date);
    return {minutes: Math.round(total / 60000) + source.loggedSums[lastLog] - source.loggedSums[firstLog]};
  }

  const limitDefinitions = [
    {id: 'flight28', name: 'Flight time · 28 days', amount: 28, ceiling: 100, trendDays: 28},
    {id: 'duty168', name: 'Duty time · 168 hours', amount: 168, ceiling: 60, duty: true, trendDays: 28},
    {id: 'duty336', name: 'Duty time · 336 hours', amount: 336, ceiling: 100, duty: true, trendDays: 28},
    {id: 'flight365', name: 'Flight time · 365 days', amount: 365, ceiling: 1000, trendDays: 365},
  ];

  function measure(source, day, definition, now = Date.now()) {
    const {base, zone} = baseFor(source, day);
    const cutoff = Math.min(now, midnight(moveDay(day, 1), zone) - 1000);
    const start = definition.duty ? cutoff - definition.amount * 3600000 : midnight(moveDay(day, 1 - definition.amount), zone);
    return {start, cutoff, base, zone, ...minutesWithin(source, start, cutoff, day, zone, definition.duty)};
  }

  function dailyActivity(source, day, now = Date.now()) {
    const {zone} = baseFor(source, day);
    return Array.from({length: 7}, (_, index) => {
      const date = moveDay(day, index - 6);
      const start = midnight(date, zone);
      const cutoff = Math.min(now, midnight(moveDay(date, 1), zone) - 1000);
      const block = minutesWithin(source, start, cutoff, date, zone, false).minutes;
      const duty = minutesWithin(source, start, cutoff, date, zone, true).minutes;
      return {key: date, block, duty};
    });
  }

  function rosterSummary(reports, year) {
    const fromSelectedYear = date => !year || date.startsWith(year + '-');
    const days = (reports?.days || []).filter(day => fromSelectedYear(day.date));
    const {duties} = completedDuties(reports?.duties || []);
    const merged = [];
    for (const item of [...duties].sort((a, b) => a.start - b.start || a.end - b.end)) {
      const last = merged.at(-1);
      if (last && item.start <= last.end) last.end = Math.max(last.end, item.end);
      else merged.push({...item});
    }
    const result = {days, duty: [], standby: [], callout: [], positioning: [], nights: [], stays: []};
    for (const window of merged) {
      if (fromSelectedYear(window.day)) result.duty.push({...window, minutes: Math.round((window.end - window.start) / 60000)});
    }
    for (const day of days) {
      for (const item of day.activities) {
        if (['standby', 'callout', 'positioning'].includes(item.kind)) result[item.kind].push({...item, day: FlightData.dateKey(day.date), zone: day.zone});
      }
    }
    for (const stay of reports?.stays || []) {
      const dates = stay.dates.filter(fromSelectedYear);
      if (dates.length) {
        result.stays.push({...stay, dates, arrival: stay.dates[0], departure: moveDay(FlightData.dateKey(stay.dates.at(-1)), 1)});
        result.nights.push(...dates.map(date => ({day: FlightData.dateKey(date), minutes: 1})));
      }
    }
    return result;
  }

  function rosterPoints(summary, metric, yearly = false, average = false) {
    const period = date => yearly ? date.slice(0, 4) : date.slice(0, 7);
    const data = new Map(summary.days.map(item => [period(item.date), {amount: 0, count: 0}]));
    for (const item of summary[metric]) {
      if (!Number.isFinite(item.minutes)) continue;
      const key = period(item.day);
      const bin = data.get(key) || {amount: 0, count: 0};
      bin.amount += item.minutes;
      bin.count++;
      data.set(key, bin);
    }
    const keys = [...data.keys()].sort();
    if (!keys.length) return [];
    const result = [];
    for (let key = keys[0]; key <= keys.at(-1); ) {
      const bin = data.get(key);
      result.push({key, value: !bin ? null : average ? (bin.count ? Math.round(bin.amount / bin.count) : null) : bin.amount, count: bin?.count ?? 0});
      if (yearly) key = String(Number(key) + 1).padStart(4, '0');
      else {
        const next = new Date(key + '-01T00:00:00Z');
        next.setUTCMonth(next.getUTCMonth() + 1);
        key = next.toISOString().slice(0, 7);
      }
    }
    return result;
  }

  function carryForwards(balance, aircraft = '') {
    if (!balance) return [];
    const matches = item => !aircraft || FlightData.aircraftName(item.type).toLowerCase() === aircraft.toLowerCase();
    const aircraftEntries = balance.aircraft.filter(matches);
    const simulatorEntries = balance.simulators.filter(matches);
    return [
      ...aircraftEntries.map(item => {
        const allocation = Object.fromEntries(item.credits.map(record => [record.capacity,
          {minutes: record.dayMinutes + record.nightMinutes, nightMinutes: record.nightMinutes}]));
        return {
          kind: 'flight', aircraftType: FlightData.aircraftName(item.type), engineClass: item.engine, route: [],
          minutes: Object.values(allocation).reduce((total, record) => total + record.minutes, 0),
          nightMinutes: Object.values(allocation).reduce((total, record) => total + record.nightMinutes, 0),
          instrumentMinutes: item.instrumentMinutes, allocation, opening: true,
        };
      }),
      ...simulatorEntries.map(item => ({kind: 'simulator', aircraftType: FlightData.aircraftName(item.type), minutes: item.minutes,
        instrumentMinutes: item.instrumentMinutes ?? item.minutes, opening: true})),
    ];
  }

  function aircraftSeries(entries, year) {
    const data = new Map();
    const byType = new Map();
    for (const {date, aircraftType, minutes} of entries) {
      if (!date || !aircraftType || !minutes) continue;
      const type = FlightData.aircraftName(aircraftType.toUpperCase());
      const key = year ? date.slice(0, 7) : date.slice(0, 4);
      if (!data.has(key)) data.set(key, new Map());
      const period = data.get(key);
      period.set(type, (period.get(type) || 0) + minutes);
      byType.set(type, (byType.get(type) || 0) + minutes);
    }
    const types = [...byType].sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0])).map(([key]) => key);
    const activeYears = [...data.keys()].sort();
    const lastMonth = year === FlightData.utcToday().slice(0, 4) ? Number(FlightData.utcToday().slice(5, 7)) : 12;
    const periods = year ? Array.from({length: lastMonth}, (_, index) => year + '-' + String(index + 1).padStart(2, '0'))
      : activeYears.length ? Array.from({length: Math.min(130, Number(activeYears.at(-1)) - Number(activeYears[0]) + 1)}, (_, index) => String(Number(activeYears[0]) + index)) : [];
    return {types, points: periods.map(key => ({key, allocations: data.get(key) || new Map()}))};
  }

  return {dayMs, moveDay, civilDate, midnight, baseFor, rollingSource, measure, dailyActivity, limitDefinitions,
    rosterSummary, rosterPoints, carryForwards, aircraftSeries};
})();
