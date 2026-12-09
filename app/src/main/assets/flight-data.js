'use strict';

// Shared logbook calculations and spreadsheet interchange.
const FlightData = (() => {
  const capacities = {pic: 'PIC', copilot: 'Co-pilot', picus: 'PICUS', dual: 'Dual'};
  const units = new Intl.NumberFormat('en-AU');
  const decimal = new Intl.NumberFormat('en-AU', {minimumFractionDigits: 1, maximumFractionDigits: 1});
  const dates = new Intl.DateTimeFormat('en-AU', {day: 'numeric', month: 'short', year: 'numeric', timeZone: 'UTC'});
  const clocks = new Intl.DateTimeFormat('en-AU', {dateStyle: 'medium', timeStyle: 'short', timeZone: 'UTC', hourCycle: 'h23'});
  const months = new Intl.DateTimeFormat('en-AU', {month: 'short', timeZone: 'UTC'});
  const dayMillis = 86400000;
  const dateKey = value => value?.slice(0, 10) || '';
  const yearKey = value => value?.slice(0, 4) || '';
  const monthKey = value => value?.slice(0, 7) || '';
  const utcToday = () => new Date().toISOString().slice(0, 10);
  const duration = (minutes, format = 'clock') => !Number.isFinite(minutes) ? '—' : format === 'decimal'
    ? decimal.format(minutes / 60) : Math.floor(minutes / 60) + ':' + String(minutes % 60).padStart(2, '0');
  const showDate = (value, withTime = false) => value && Number.isFinite(Date.parse(value))
    ? (withTime ? clocks : dates).format(new Date(value)) : '—';
  const monthName = (month, year = '2000') => months.format(new Date(year + '-' + month + '-01T00:00:00Z'));
  const aircraftName = value => ['788', 'B788', '787-8', 'B787-8', 'BOEING 787-8'].includes(value?.trim().toUpperCase())
    ? 'Boeing 787-8' : value;
  const route = entry => entry.route?.length ? entry.route : [[entry.origin || '', entry.destination || '']];
  const routeName = entry => entry.kind === 'simulator' ? entry.activity || 'Simulator session'
    : route(entry).map(leg => leg.filter(Boolean).join(' → ')).filter(Boolean).join(' / ');
  const name = entry => entry.kind === 'simulator' ? 'Simulator session' : entry.number || 'Flight';
  const conditionName = entry => ({day: 'Day', night: 'Night', both: 'Day and night'})[entry.conditions] || '—';

  function sixMonthsStart(today = utcToday()) {
    const date = new Date(today + 'T00:00:00Z');
    const day = date.getUTCDate();
    date.setUTCDate(1);
    date.setUTCMonth(date.getUTCMonth() - 6);
    const end = new Date(date);
    end.setUTCMonth(end.getUTCMonth() + 1, 0);
    date.setUTCDate(Math.min(day, end.getUTCDate()));
    return date.toISOString().slice(0, 10);
  }

  function periodMatches(value, {period, year, month, from, to, today = utcToday()}) {
    const date = dateKey(value);
    if (period === 'all') return true;
    if (!date) return false;
    if (period === 'six') return date >= sixMonthsStart(today) && date <= today;
    if (period === 'custom') return (!from || date >= from) && (!to || date <= to);
    return period === 'year' ? yearKey(date) === year : monthKey(date) === year + '-' + month;
  }

  // Unmarked legacy shorthand is Australian. An explicit Other selection preserves the entered marks.
  function normalizedRegistration(value, literal = false) {
    const text = (value ?? '').trim().toUpperCase();
    if (literal) return text;
    if (/^[A-Z0-9]{3}$/.test(text)) return 'VH-' + text;
    return /^VH[A-Z0-9]{3}$/.test(text) ? 'VH-' + text.slice(2) : text;
  }

  function several(entries) {
    const result = {flightCount: 0, simulatorCount: 0, flightMinutes: 0, simulatorMinutes: 0, review: 0,
      day: 0, night: 0, unsplit: 0, sectors: 0, instrument: 0, groundInstrument: 0,
      instructor: 0, examiner: 0, simInstructor: 0, simExaminer: 0, crossCountry: 0, commandCrossCountry: 0,
      missingNight: 0, missingCrossCountry: 0, days: new Set(),
      places: new Set(), longest: 0, capacity: {}, simulatorCapacity: {}};
    for (const cap of Object.keys(capacities)) {
      result.capacity[cap] = {day: 0, night: 0, unsplit: 0, total: 0};
      result.simulatorCapacity[cap] = 0;
    }
    for (const entry of entries) {
      const value = entry.minutes || 0;
      result.review += Number(Boolean(entry.review));
      if (entry.kind === 'simulator') {
        if (!entry.opening) result.simulatorCount++;
        result.simulatorMinutes += value;
        result.groundInstrument += entry.instrumentMinutes || 0;
        result.simInstructor += entry.instructorMinutes || 0;
        result.simExaminer += entry.examinerMinutes || 0;
        for (const cap of Object.keys(capacities)) result.simulatorCapacity[cap] += entry.credits?.[cap] || 0;
        continue;
      }
      if (!entry.opening) result.flightCount++;
      result.flightMinutes += value;
      result.simulatorMinutes += entry.logTen?.simulatorMinutes || 0;
      result.instrument += entry.instrumentMinutes || 0;
      result.instructor += entry.instructorMinutes || 0;
      result.examiner += entry.examinerMinutes || 0;
      if (!entry.opening) result.longest = Math.max(result.longest, value);
      if (entry.date) result.days.add(dateKey(entry.date));
      for (const [from, to] of route(entry)) {
        if (from && to) result.sectors++;
        if (to) result.places.add(to);
      }
      if (Number.isFinite(entry.nightMinutes) && entry.nightMinutes >= 0 && entry.nightMinutes <= value) {
        result.night += entry.nightMinutes;
        result.day += value - entry.nightMinutes;
      } else result.unsplit += value;
      const allocations = Object.entries(entry.allocation || {});
      for (const [cap, detail] of allocations) {
        if (!result.capacity[cap] || !detail || !Number.isFinite(detail.minutes)) continue;
        const row = result.capacity[cap];
        const credit = detail.minutes;
        const night = entry.conditions === 'day' ? 0 : entry.conditions === 'night' ? credit : detail.nightMinutes;
        row.total += credit;
        result.crossCountry += detail.crossCountryMinutes || 0;
        if (cap === 'pic' || cap === 'picus') result.commandCrossCountry += detail.crossCountryMinutes || 0;
        if (Number.isFinite(night) && night >= 0 && night <= credit) {
          row.night += night;
          row.day += credit - night;
        } else row.unsplit += credit;
      }
      if (!entry.opening) {
        if (!allocations.length || allocations.some(([, credit]) => credit.crossCountryMinutes == null)) result.missingCrossCountry++;
        if (entry.nightMinutes == null || allocations.some(([, credit]) => credit.nightMinutes == null && entry.conditions !== 'day' && entry.conditions !== 'night')) result.missingNight++;
      }
    }
    return result;
  }

  function rolling(entries, through, days) {
    const date = Date.parse(through + 'T00:00:00Z');
    if (!Number.isFinite(date)) return null;
    const start = date - (days - 1) * dayMillis;
    const end = date + dayMillis;
    let total = 0;
    for (const entry of entries) {
      if (entry.kind !== 'flight') continue;
      const from = Date.parse(entry.date);
      if (!Number.isFinite(from)) continue;
      if (entry.hasBlockTimes) {
        const to = Date.parse(entry.onBlock);
        if (Number.isFinite(to) && to > from) {
          total += Math.max(0, Math.min(to, end) - Math.max(from, start)) / 60000;
          continue;
        }
      }
      if (from >= start && from < end) total += entry.minutes || 0;
    }
    return Math.round(total);
  }

  function trend(entries, year) {
    const data = new Map();
    if (year) for (let i = 1; i <= 12; i++) data.set(year + '-' + String(i).padStart(2, '0'), 0);
    for (const entry of entries) {
      const key = year ? monthKey(entry.date) : yearKey(entry.date);
      if (key) data.set(key, (data.get(key) || 0) + (entry.minutes || 0));
    }
    return [...data].sort(([a], [b]) => a.localeCompare(b)).map(([key, minutes]) => ({
      key, minutes, label: year ? monthName(key.slice(5), year) : key,
    }));
  }

  // Includes the gaps between recorded months so a scrollable chart preserves elapsed time.
  function monthlyTrend(entries) {
    const totals = new Map();
    for (const entry of entries) {
      const key = monthKey(entry.date);
      if (key) totals.set(key, (totals.get(key) || 0) + (entry.minutes || 0));
    }
    const keys = [...totals.keys()].sort();
    const points = [];
    for (let key = keys[0]; key && key <= keys.at(-1); ) {
      points.push({key, label: monthName(key.slice(5), key.slice(0, 4)) + ' ' + key.slice(0, 4), minutes: totals.get(key) || 0});
      const next = new Date(key + '-01T00:00:00Z');
      next.setUTCMonth(next.getUTCMonth() + 1);
      key = next.toISOString().slice(0, 7);
    }
    return points;
  }

  function airportsFrom(records) {
    const primary = new Map();
    for (const [code, item] of Object.entries(records)) if (item.iata) primary.set(item.iata, code);
    const code = value => (value || '').trim().toUpperCase();
    const preferred = value => records[code(value)]?.iata || code(value);
    const name = value => records[primary.get(code(value)) || code(value)]?.name || '';
    return {preferred, name, known: value => Boolean(records[code(value)] || primary.has(code(value))),
      matches: (value, query) => [value, primary.get(value), name(value)].some(text => text?.toLowerCase().includes(query.toLowerCase()))};
  }

  function portGroups(entries, airports) {
    const groups = new Map();
    for (const entry of entries) {
      if (entry.kind !== 'flight') continue;
      const ports = new Map();
      for (const [from, to] of route(entry)) {
        const start = airports.preferred(from), end = airports.preferred(to);
        if (start && !ports.has(start)) ports.set(start, 0);
        if (end) ports.set(end, (ports.get(end) || 0) + 1);
      }
      for (const [key, visits] of ports) {
        const group = groups.get(key) || {key, name: airports.name(key), visits: 0, minutes: 0, longest: 0, entries: new Set(), arrivals: new Map()};
        group.visits += visits;
        group.minutes += entry.minutes || 0;
        group.longest = Math.max(group.longest, entry.minutes || 0);
        group.entries.add(entry.id);
        const month = monthKey(entry.date);
        if (month && visits) group.arrivals.set(month, (group.arrivals.get(month) || 0) + visits);
        groups.set(key, group);
      }
    }
    return [...groups.values()].sort((a, b) => b.visits - a.visits || a.key.localeCompare(b.key));
  }

  const crewNameKey = name => name.trim().replace(/\s+/g, ' ').normalize('NFKC').toLocaleLowerCase('en-AU');

  function groupKeys(entry, group, crewRoles = {}) {
    switch (group) {
      case 'route': return entry.kind === 'flight' ? [routeName(entry)] : [];
      case 'registration': return entry.kind === 'flight' ? [entry.registration] : [];
      case 'pilot':
      case 'crew': {
        if (entry.kind !== 'flight') return [];
        const seats = new Map([entry.pic, entry.copilot].filter(Boolean).map(name => [crewNameKey(name), name]));
        const people = new Map([...(entry.crew || []).filter(Boolean).map(name => [crewNameKey(name), name]), ...seats]);
        return [...people].filter(([key]) => key !== 'self' &&
          (Object.hasOwn(crewRoles, key) ? crewRoles[key] : seats.has(key) ? 'pilot' : 'crew') === group).map(([, name]) => name);
      }
      case 'location': return entry.kind === 'simulator' ? [entry.location] : [];
      default: return [entry.aircraftType];
    }
  }

  function grouped(entries, group, crewRoles) {
    const result = new Map();
    for (const entry of entries) {
      for (const key of groupKeys(entry, group, crewRoles).filter(Boolean)) {
        const identity = ['crew', 'pilot'].includes(group) ? crewNameKey(key) : key;
        const item = result.get(identity) || {key, identity, minutes: 0, count: 0, months: new Map()};
        item.count++;
        item.minutes += entry.minutes || 0;
        const month = monthKey(entry.date);
        if (month) item.months.set(month, (item.months.get(month) || 0) + 1);
        result.set(identity, item);
      }
    }
    return [...result.values()].sort((a, b) => b.minutes - a.minutes || a.key.localeCompare(b.key));
  }

  function matchesGroup(entry, group) {
    const typeMatches = !group.aircraft || entry.aircraftType.toUpperCase() === group.aircraft.toUpperCase();
    return typeMatches && (!group.capacity || entry.credits?.[group.capacity] > 0) &&
      (!group.nightOnly || (entry.kind === 'simulator' ? ['night', 'both'].includes(entry.conditions) : entry.nightMinutes > 0)) &&
      (!group.approachesOnly || (entry.kind === 'flight' && (entry.approachConducted || entry.approaches?.length)));
  }

  function experience(group, entries) {
    const scoped = entries.filter(entry => matchesGroup(entry, group));
    const totals = several(scoped);
    const credits = group.capacity ? [totals.capacity[group.capacity]] : Object.values(totals.capacity);
    if (group.nightOnly) return {totals, minutes: credits.reduce((sum, value) => sum + value.night, 0), measure: 'Night pilot credit'};
    if (group.approachesOnly) return {totals, minutes: totals.instrument, measure: 'Instrument flight time'};
    if (group.capacity) return {totals, minutes: credits[0].total, measure: capacities[group.capacity] + ' time'};
    return {totals, minutes: totals.flightMinutes, measure: 'Flight time'};
  }

  const normalHeader = value => value.trim().toLowerCase().replace(/^flight_/, '').replace(/[^a-z0-9]/g, '');
  const columns = [
    'Kind', 'Date', 'Flight number', 'Departure', 'Arrival', 'Aircraft type', 'Registration',
    'Minutes', 'Night minutes', 'Instrument minutes', 'Capacity', 'Activity', 'Location', 'Conditions', 'Engines',
    'PIC name', 'Co-pilot name', 'Remarks', 'Off-block UTC', 'On-block UTC', 'Arrival date', 'Route sectors',
    'PIC minutes', 'PIC night minutes', 'PIC cross-country minutes',
    'Co-pilot minutes', 'Co-pilot night minutes', 'Co-pilot cross-country minutes',
    'PICUS minutes', 'PICUS night minutes', 'PICUS cross-country minutes',
    'Dual minutes', 'Dual night minutes', 'Dual cross-country minutes',
    'Instructor minutes', 'Examiner minutes', 'Approaches', 'Operating crew', 'Entry ID', 'Literal registration',
  ];
  const csvPrefixes = {pic: 'PIC', copilot: 'Co-pilot', picus: 'PICUS', dual: 'Dual'};

  function csvValue(value) {
    const text = String(value ?? '');
    const safe = /^\s*[=+\-@\t\r]/.test(text) ? "'" + text : text;
    return '"' + safe.replaceAll('"', '""') + '"';
  }

  function csvLines(rows) {
    return [columns, ...rows].map(row => row.map(csvValue).join(',')).join('\r\n') + '\r\n';
  }

  function exportRows(entries) {
    return entries.map(entry => [
      entry.kind, dateKey(entry.date), entry.number, entry.origin, entry.destination, entry.aircraftType, entry.registration,
      entry.minutes, entry.nightMinutes, entry.instrumentMinutes, '', entry.activity, entry.location, entry.conditions,
      entry.engineClass, entry.pic, entry.copilot, entry.remarks,
      entry.hasBlockTimes || entry.kind === 'simulator' && !entry.dateOnly ? entry.date?.slice(11, 16) : '',
      entry.onBlock?.slice(11, 16), dateKey(entry.onBlock),
      entry.route?.map(leg => leg.join('>')).join('; '),
      ...Object.keys(capacities).flatMap(cap => {
        const time = entry.allocation?.[cap];
        return [time?.minutes, time?.nightMinutes, time?.crossCountryMinutes];
      }),
      entry.instructorMinutes, entry.examinerMinutes, entry.approaches?.join('\n'), entry.crew?.join('\n'), entry.id,
      entry.literalRegistration ? '1' : '',
    ]);
  }

  function sampleRows() {
    return [
      ['flight', '2024-06-20', 'JQ701', 'MEL', 'SYD', 'A320', 'VH-ABC', 85, 0, 12, 'copilot', '', '', 'day', 'multi'],
      ['simulator', '2024-06-21', '', '', '', 'A320', '', 120, '', 65, 'pic', 'Recurrent training', 'MEL', 'day'],
    ];
  }

  function readGrid(source, separator) {
    const records = [];
    let values = [], value = '', quoted = false, row = 1, start = 1;
    const flush = () => {
      if ([...values, value].some(cell => cell.trim())) records.push({values: [...values, value], line: start});
      values = [];
      value = '';
    };
    for (let i = 0; i < source.length; i++) {
      const char = source[i];
      if (char === '"') {
        if (quoted && source[i + 1] === '"') { value += '"'; i++; }
        else if (quoted || !value) quoted = !quoted;
        else value += char;
      } else if (!quoted && char === separator) {
        values.push(value);
        value = '';
      } else if (char === '\n' || char === '\r') {
        if (char === '\r' && source[i + 1] === '\n') i++;
        if (quoted) value += '\n';
        else flush();
        row++;
        if (!quoted) start = row;
      } else value += char;
    }
    if (quoted) throw new Error('A quoted field is unfinished near row ' + start + '.');
    if (values.length || value) flush();
    return records;
  }

  function importGrid(source) {
    const clean = source.replace(/^\uFEFF/, '');
    const durationColumns = ['minutes', 'durationminutes', 'totaltime', 'flighttime', 'totalflighttime', 'duration', 'blocktime', 'total',
      'simulator', 'simulatedflight', 'simulatedflighttime', 'simulatortime', 'simulatorminutes', 'simtime', 'fullmotionsim', 'ftd', 'atd'];
    const separators = clean.split(/\r?\n/, 1)[0].includes('\t') ? ['\t', ',', ';'] : [',', '\t', ';'];
    for (const separator of separators) {
      const records = readGrid(clean, separator);
      const headerIndex = records.findIndex(({values}) => {
        const names = values.map(normalHeader);
        return names.some(name => ['date', 'flightdate'].includes(name)) && names.some(name => durationColumns.includes(name));
      });
      if (headerIndex >= 0) {
        const aircraft = new Map();
        const directory = records.findIndex(({values}, index) => index < headerIndex &&
          ['aircraftid', 'typecode'].every(name => values.map(normalHeader).includes(name)));
        if (directory >= 0) {
          const keys = records[directory].values.map(normalHeader);
          for (const {values} of records.slice(directory + 1, headerIndex)) {
            const info = Object.fromEntries(keys.map((key, index) => [key, values[index]?.trim() || '']));
            if (info.aircraftid && (info.typecode || info.model)) aircraft.set(info.aircraftid.toUpperCase(), info);
          }
        }
        return {headers: records[headerIndex].values.map(normalHeader), records: records.slice(headerIndex + 1),
          monthFirst: /foreflight/i.test(clean.slice(0, 60)), aircraft,
          logTen: /^\s*flight_flightdate$/i.test(records[headerIndex].values[0])};
      }
    }
    throw new Error('The file needs a Date column and a flight or simulator duration column. Use the JLogbook template for column names.');
  }

  function importDate(value, monthFirst) {
    let day = value.match(/^(\d{4})[-/](\d{1,2})[-/](\d{1,2})(?:$|[T\s])/);
    if (!day) {
      const local = value.match(/^(\d{1,2})[/-](\d{1,2})[/-](\d{2}|\d{4})(?:$|\s)/);
      if (local) {
        const american = Number(local[1]) <= 12 && (monthFirst || Number(local[2]) > 12);
        day = [value, local[3].length === 2 ? (Number(local[3]) >= 70 ? '19' : '20') + local[3] : local[3],
          american ? local[1] : local[2], american ? local[2] : local[1]];
      }
    }
    if (!day) throw new Error('Enter a date as YYYY-MM-DD.');
    const result = [day[1], day[2].padStart(2, '0'), day[3].padStart(2, '0')].join('-');
    const instant = Date.parse(result + 'T00:00:00Z');
    if (!Number.isFinite(instant) || new Date(instant).toISOString().slice(0, 10) !== result || result > utcToday() || result < '1900-01-01') {
      throw new Error('Enter a valid, completed date.');
    }
    return result;
  }

  function importMinutes(value, explicitMinutes = false) {
    if (!value) return null;
    let minutes;
    if (/^\d{1,4}:[0-5]\d(?::[0-5]\d)?$/.test(value)) {
      const [h, m, s = 0] = value.split(':').map(Number);
      minutes = Math.round(h * 60 + m + s / 60);
    } else if (/^\d+(?:[.,]\d+)?$/.test(value)) {
      const number = Number(value.replace(',', '.'));
      minutes = Math.round(number * (explicitMinutes ? 1 : 60));
    }
    if (!Number.isInteger(minutes) || minutes < 0 || minutes > 1440) {
      throw new Error('Enter time as minutes, decimal hours or H:MM, using the matching column.');
    }
    return minutes;
  }

  function importClock(value) {
    const match = value.match(/^(\d{1,2}):([0-5]\d)(?::[0-5]\d)?$/);
    if (!match || Number(match[1]) > 23) throw new Error('Use HH:MM for UTC block times.');
    return match[1].padStart(2, '0') + ':' + match[2];
  }

  const combinedLines = value => value.split(/[\n;]+/).map(item => item.trim()).filter(Boolean);

  // Preserves LogTen flight, simulator and credit fields in the same units as the native importer.
  function decodeLogTen(headers, record, options = {}) {
    const columns = new Map(headers.map((key, index) => [key, (record.values[index] || '').trim()]));
    const get = key => {
      const value = columns.get(key) || '';
      return value === '—' || value === '-' ? '' : /^'\s*[=+\-@\t\r]/.test(value) ? value.slice(1) : value;
    };
    const min = key => importMinutes(get(key));
    const count = key => /^\d+$/.test(get(key)) ? Number(get(key)) : null;
    const type = get('type');
    if (type && type !== '0' && type !== '3') throw new Error('Non-flying entry.');
    const date = importDate(get('flightdate'), options.dateOrder === 'Month first');
    const registration = get('aircraftaircraftid');
    const literalRegistration = get('jlogregistrationliteral') === '1';
    const origin = get('from').toUpperCase();
    const destination = get('to').toUpperCase();
    const number = get('flightnumber').toUpperCase();
    const out = get('actualdeparturetime');
    const arrival = get('actualarrivaltime');
    const block = min('totaltime');
    const simulatorMinutes = min('simulator');
    const actual = min('actualinstrument');
    const simulated = min('simulatedinstrument');
    const groundInstrument = min('instrumentgroundtime') ?? simulated;
    const allocation = {};
    for (const [role, prefix] of Object.entries({pic: 'pic', copilot: 'sic', picus: 'p1us', dual: 'dualreceived'})) {
      const minutes = min(prefix);
      const nightMinutes = min(prefix + 'night');
      if (minutes) allocation[role] = {minutes, nightMinutes};
    }
    const instructor = min('dualgiven');
    const examiner = min('examiner');
    const trainingOnly = !block && !simulatorMinutes && groundInstrument && !(out && arrival) && !actual &&
      !Object.keys(allocation).length && !instructor && !examiner && (min('ground') || get('instrumentgroundtime') ||
      !(origin || destination || get('route') || out || arrival || registration || number ||
        get('aircrafttypeselectedcategory') || get('aircrafttypeselectedaircraftclass')));
    const sim = type === '3' || (!block && simulatorMinutes > 0) || trainingOnly;
    const kind = sim ? 'simulator' : 'flight';
    const instant = (time, day) => {
      if (options.clockZone === 'Unknown zone' && !/[Zz]$|[+-]\d{2}:?\d{2}$/.test(time)) return NaN;
      if (/^\d{1,2}:[0-5]\d(?::[0-5]\d)?$/.test(time)) {
        const [h, m, s = 0] = time.split(':').map(Number);
        return h < 24 ? Date.parse(day + 'T00:00:00Z') + (3600 * h + 60 * m + s) * 1000 : NaN;
      }
      return /^\d{4}-\d{2}-\d{2}[T ]\d\d:\d\d/.test(time)
        ? Date.parse(/[Zz]$|[+-]\d{2}:?\d{2}$/.test(time) ? time : time.replace(' ', 'T') + 'Z') : NaN;
    };
    const start = instant(out, date);
    let end = instant(arrival, date);
    if (end <= start && /^\d{1,2}:/.test(arrival)) end += dayMillis;
    const observed = Math.round((end - start) / 60000);
    const timed = sim ? Number.isFinite(start) && start <= Date.now() :
      observed > 0 && observed < 1440 && end <= Date.now() && (!block || block === observed) &&
      Math.round(end / 60000) - Math.round(start / 60000) === observed;
    const instrumentMinutes = sim ? min('jlogsimulatorinstrument') ?? groundInstrument :
      actual == null && simulated == null ? null : (actual || 0) + (simulated || 0);
    const instructorMinutes = sim ? min('sfi') || instructor : instructor;
    const minutes = sim ? (trainingOnly ? groundInstrument : simulatorMinutes || block ||
      Math.max(instrumentMinutes || 0, instructorMinutes || 0, ...Object.values(allocation).map(credit => credit.minutes))) :
      block || (timed ? observed : 0);
    if (!minutes || minutes >= 1440) throw new Error('A positive flight or simulator duration under 24 hours is required.');
    const day = min('day');
    const nightMinutes = min('night') ?? (day === null ? 0 : minutes - day);
    if (nightMinutes < 0 || nightMinutes > minutes || day !== null && day + nightMinutes !== minutes) {
      throw new Error('Day and night time must add up to the logged duration.');
    }
    const crossCountryMinutes = min('crosscountry');
    const fullBlock = Object.values(allocation).filter(credit => credit.minutes === minutes);
    if (fullBlock.length === 1) {
      fullBlock[0].nightMinutes ??= nightMinutes;
      fullBlock[0].crossCountryMinutes = crossCountryMinutes;
    }
    const engine = normalHeader(get('aircrafttypeselectedaircraftclass'));
    const approaches = Array.from({length: 10}, (_, index) => get('selectedapproach' + (index + 1))).filter(Boolean);
    const legs = get('route').split(' / ').map(leg => leg.split('→').map(airport => airport.trim().toUpperCase()));
    const route = legs.every(leg => leg.length === 2 && leg.every(airport => /^[A-Z0-9]{2,8}$/.test(airport)))
      ? legs : [[origin, destination]];
    const iso = instant => new Date(Math.round(instant / 60000) * 60000).toISOString();
    const pilotFlying = get('pilotflyingcapacity').toLowerCase();
    return {kind, source: 'logten', format: 'detailed', sourceKey: get('key'), id: '',
      date: timed ? iso(start).slice(0, 10) : date, minutes, nightMinutes,
      conditions: nightMinutes === minutes ? 'night' : nightMinutes ? 'both' : 'day',
      aircraftType: get('aircrafttypetype') || get('aircrafttypemodel'), registration: normalizedRegistration(registration, literalRegistration),
      literalRegistration, number, route, allocation, instructorMinutes, examinerMinutes: sim ? null : examiner, instrumentMinutes,
      engineClass: engine.startsWith('singleengine') ? 'single' : engine.startsWith('multiengine') ? 'multi' : '',
      timing: timed ? 'times' : 'duration', offTime: timed ? iso(start).slice(11, 16) : '',
      onTime: timed && !sim ? iso(end).slice(11, 16) : '', arrivalDate: timed && !sim ? iso(end).slice(0, 10) : '',
      activity: get('activity') || get('remarks'), location: get('simulatorlocation'),
      pic: get('selectedcrewpic'), copilot: get('selectedcrewsic'),
      remarks: [get('remarks'), get('route') && 'Route · ' + get('route'), get('customnote1') && 'LogTen note · ' + get('customnote1')]
        .filter(Boolean).join('\n'),
      approaches, approachConducted: approaches.length > 0,
      crew: ['','2','3','4'].map(suffix => get('selectedcrewrelief' + suffix)).filter(Boolean),
      logTen: {actualInstrumentMinutes: actual, simulatedInstrumentMinutes: simulated, simulatorMinutes, ifrMinutes: min('ifr'),
        dayTakeoffs: count('daytakeoffs'), nightTakeoffs: count('nighttakeoffs'), dayLandings: count('daylandings'),
        nightLandings: count('nightlandings'), student: get('selectedcrewstudent'), reportedOut: !timed && out || null,
        reportedIn: !timed && arrival || null, pilotFlying: ['1','yes','true'].includes(pilotFlying) ? true :
          ['0','no','false'].includes(pilotFlying) ? false : null}};
  }

  function decodeRow(headers, record, monthFirst, aircraft) {
    const values = new Map(headers.map((header, index) => [header, (record.values[index] || '').trim()]));
    const get = (...aliases) => {
      const value = aliases.map(alias => values.get(normalHeader(alias))).find(Boolean) || '';
      return /^'\s*[=+\-@\t\r]/.test(value) ? value.slice(1) : value;
    };
    const explicitKind = get('Kind', 'Entry type').toLowerCase();
    const registration = get('Registration', 'Aircraft registration', 'Rego', 'Tail number', 'Aircraft Aircraft ID', 'Selected aircraft ID', 'Aircraft ID', 'Tail').toUpperCase();
    const device = aircraft.get(registration);
    const equipment = (get('Equipment type') || device?.equipmenttype || '').toUpperCase();
    const simMinutes = importMinutes(get('Simulator minutes'), true) ??
      importMinutes(get('Simulator time', 'Sim time', 'Simulator', 'Simulated flight time', 'Simulated flight', 'Full Motion Sim', 'FTD', 'ATD'));
    const origin = get('Departure', 'From', 'Origin', 'Departure Airport').toUpperCase();
    const destination = get('Arrival', 'To', 'Destination', 'Arrival Airport').toUpperCase();
    const kind = ['simulator', 'sim'].includes(explicitKind) || (!explicitKind &&
      (['FFS', 'FTD', 'AATD', 'BATD', 'SIMULATOR'].includes(equipment) || (simMinutes > 0 && (!origin || !destination)))) ? 'simulator' : 'flight';
    if (explicitKind && !['flight', 'simulator', 'sim'].includes(explicitKind)) throw new Error('Kind must be flight or simulator.');
    const date = importDate(get('Date', 'Flight date'), monthFirst);
    const minutes = importMinutes(get('Minutes', 'Duration minutes'), true) ?? (kind === 'simulator' ? simMinutes : null) ??
      importMinutes(get('Total Time', 'Total Flight Time', 'Block Time', 'Flight Time', 'Duration', 'Total'));
    if (!minutes) throw new Error('A positive flight or simulator duration is required.');
    const nightMinutes = importMinutes(get('Night minutes'), true) ?? importMinutes(get('Night', 'Night time'));
    const conditions = get('Conditions').toLowerCase() || (nightMinutes === minutes ? 'night' : nightMinutes ? 'both' : 'day');
    const type = (get('Aircraft type', 'Aircraft Model', 'Type Code', 'Aircraft make and model', 'Selected aircraft type', 'Aircraft Type Type', 'Model') ||
      device?.typecode || device?.model || '').toUpperCase();
    if (!type) throw new Error('Aircraft type is required. Add the type from your aircraft table if it is in a separate section.');
    const chosen = get('Capacity').toLowerCase().replace(/[^a-z]/g, '');
    const aliases = {pic: 'pic', pilotincommand: 'pic', copilot: 'copilot', sic: 'copilot', picus: 'picus', dual: 'dual', dualreceived: 'dual'};
    const allocation = {};
    for (const [cap, prefix] of Object.entries(csvPrefixes)) {
      const amount = importMinutes(get(prefix + ' minutes'), true) ??
        importMinutes(get(...({pic: ['PIC'], copilot: ['SIC', 'Co-pilot'], picus: ['PICUS', 'ICUS'], dual: ['Dual received', 'Dual']}[cap])));
      if (amount) allocation[cap] = {minutes: amount,
        nightMinutes: importMinutes(get(prefix + ' night minutes'), true),
        crossCountryMinutes: importMinutes(get(prefix + ' cross-country minutes'), true)};
    }
    const instructor = importMinutes(get('Instructor minutes'), true) ?? importMinutes(get('Dual Given', 'Instructor'));
    const examiner = importMinutes(get('Examiner minutes'), true);
    if (!Object.keys(allocation).length && !instructor && !examiner) {
      if (!chosen || !aliases[chosen]) throw new Error('Supply a Capacity or credited minutes for this entry.');
      allocation[aliases[chosen]] = {minutes, nightMinutes: nightMinutes ?? null,
        crossCountryMinutes: importMinutes(get('Cross Country', 'Cross-country time'))};
    }
    const start = get('Off-block UTC');
    const end = get('On-block UTC');
    if (kind === 'flight' && Boolean(start) !== Boolean(end)) throw new Error('Provide both off-block and on-block UTC times.');
    const canTime = kind === 'simulator' ? Boolean(start) : Boolean(start && end);
    const timed = canTime && kind === 'flight';
    const arrivalDate = timed ? (get('Arrival date') ? importDate(get('Arrival date'), monthFirst) :
      importClock(end) <= importClock(start) ? new Date(Date.parse(date) + dayMillis).toISOString().slice(0, 10) : date) : '';
    if (timed && Math.round((Date.parse(arrivalDate + 'T' + importClock(end) + ':00Z') -
        Date.parse(date + 'T' + importClock(start) + ':00Z')) / 60000) !== minutes) {
      throw new Error('Duration does not match the UTC block times.');
    }
    const engine = normalHeader(get('Engines', 'Engine class', 'Category class', 'Aircraft type category class') || device?.categoryclass || '');
    const engineClass = ['single', 'singleengine', 'singleengineland', 'singleenginesea', 'asel', 'ases', '1'].includes(engine) ? 'single'
      : ['multi', 'multiengine', 'multiengineland', 'multienginesea', 'amel', 'ames', '2'].includes(engine) ? 'multi' : '';
    return {
      kind, date, minutes, aircraftType: type, nightMinutes, conditions, allocation, instructorMinutes: instructor,
      examinerMinutes: examiner, instrumentMinutes: importMinutes(get('Instrument minutes'), true) ??
        importMinutes(get('Instrument time', 'Actual Instrument', 'Simulated Instrument', 'Instrument Ground')),
      number: get('Flight number', 'Flight No').toUpperCase(),
      route: get('Route sectors') ? get('Route sectors').split(';').map(leg => leg.split('>').map(airport => airport.trim().toUpperCase())) : [[origin, destination]],
      registration, engineClass, literalRegistration: get('Literal registration') === '1',
      activity: get('Activity', 'Training activity', 'Comments') || (kind === 'simulator' ? 'Simulator training' : ''),
      location: get('Location', 'Simulator location', 'Sim location'),
      pic: get('PIC name', 'Pilot in command'), copilot: get('Co-pilot name', 'SIC name'), remarks: get('Remarks', 'Comments'),
      approaches: combinedLines(get('Approaches')), approachConducted: Boolean(get('Approaches')),
      crew: combinedLines(get('Operating crew')), timing: canTime ? 'times' : 'duration', offTime: canTime ? importClock(start) : '',
      onTime: timed ? importClock(end) : '', arrivalDate, format: 'detailed', id: get('Entry ID'),
    };
  }

  const fingerprint = (entry, type = aircraftName(entry.aircraftType)) => {
    const kind = entry.kind;
    const date = dateKey(entry.date);
    const clock = entry.timing === 'times' ? entry.offTime :
      entry.hasBlockTimes || kind === 'simulator' && entry.dateOnly === false ? entry.date?.slice(11, 16) : '';
    const fields = kind === 'flight' ? [entry.number, route(entry).map(leg => leg.join('>')).join(';'), entry.registration]
      : [entry.activity, entry.location];
    return JSON.stringify([kind, date, clock, type, entry.minutes, ...fields].map(value => String(value ?? '').trim().toUpperCase()));
  };

  async function importRows(source, existing, options = {}) {
    const {headers, records, monthFirst, aircraft, logTen} = importGrid(source);
    if (!records.length || records.length > 10000) throw new Error('Choose a file with 1 to 10,000 entry rows.');
    const fingerprints = new Set(existing.map(entry => fingerprint(entry)));
    const ids = new Set(existing.map(entry => entry.id.toLowerCase()));
    const rows = [];
    for (const record of records) {
      try {
        const ordered = options.dateOrder === 'Month first' ? true : options.dateOrder === 'Day first' ? false : monthFirst;
        const entry = logTen ? decodeLogTen(headers, record, options) : decodeRow(headers, record, ordered, aircraft);
        const key = fingerprint(entry);
        if (logTen && entry.sourceKey) {
          const prefix = entry.kind === 'flight' ? 'logbook-import/' : 'simulator-import/';
          const storedID = new RegExp('^' + prefix + '[0-9a-f]{64}$|^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$', 'i');
          if (storedID.test(entry.sourceKey)) entry.id = entry.sourceKey;
          else {
            const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode('LogTen\u001f' + entry.sourceKey));
            entry.id = prefix + Array.from(new Uint8Array(digest), byte => byte.toString(16).padStart(2, '0')).join('');
          }
        } else if (!/^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(entry.id)) {
          const identity = fingerprint(entry, entry.aircraftType);
          const hash = new Uint8Array(await crypto.subtle.digest('SHA-256', new TextEncoder().encode('jlog-web-import:' + identity)));
          hash[6] = (hash[6] & 15) | 80;
          hash[8] = (hash[8] & 63) | 128;
          const hex = Array.from(hash.slice(0, 16), byte => byte.toString(16).padStart(2, '0')).join('');
          entry.id = hex.replace(/^(........)(....)(....)(....)(............)$/, '$1-$2-$3-$4-$5');
        }
        const duplicate = ids.has(entry.id.toLowerCase()) || (!entry.sourceKey && fingerprints.has(key));
        delete entry.sourceKey;
        rows.push({line: record.line, entry: {...entry, aircraftType: aircraftName(entry.aircraftType)}, duplicate});
        ids.add(entry.id.toLowerCase());
        fingerprints.add(key);
      } catch (error) {
        rows.push({line: record.line, error: error.message});
      }
    }
    return rows;
  }

  return {capacities, units, duration, dateKey, yearKey, monthKey, utcToday, showDate, monthName, aircraftName,
    route, routeName, name, conditionName, several, rolling, trend, monthlyTrend, sixMonthsStart, periodMatches, normalizedRegistration,
    airportsFrom, portGroups, grouped, groupKeys, crewNameKey, matchesGroup, experience,
    csvLines, exportRows, sampleRows, importRows};
})();
