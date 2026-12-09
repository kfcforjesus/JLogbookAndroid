'use strict';

// Builds tab-delimited LogTen records and compact Australian aeroplane print pages.
const LogbookExport = (() => {
  const {dateKey, duration, route} = FlightData;
  const seat = {pic: 'pic', copilot: 'sic', picus: 'p1us', dual: 'dualReceived'};
  const approaches = Array.from({length: 10}, (_, index) => 'flight_selectedApproach' + (index + 1));
  const columns = ['flight_flightDate', 'flight_type', 'flight_flightNumber', 'aircraft_aircraftID', 'aircraftType_type',
    'aircraftType_selectedAircraftClass', 'flight_from', 'flight_to', 'flight_route', 'flight_actualDepartureTime',
    'flight_actualArrivalTime', 'flight_totalTime', 'flight_day', 'flight_night', 'flight_dualGiven', 'flight_examiner',
    'flight_actualInstrument', 'flight_simulatedInstrument', 'flight_simulator', 'flight_sfi', 'flight_crossCountry', 'flight_ifr',
    'flight_selectedCrewPIC', 'flight_selectedCrewSIC', 'flight_selectedCrewRelief', 'flight_selectedCrewRelief2',
    'flight_selectedCrewRelief3', 'flight_selectedCrewRelief4', 'flight_selectedCrewStudent', 'flight_pilotFlyingCapacity',
    'flight_dayTakeoffs', 'flight_nightTakeoffs', 'flight_dayLandings', 'flight_nightLandings', 'flight_remarks',
    'flight_simulatorLocation', 'flight_key', 'jlog_registrationLiteral', 'jlog_simulatorInstrument',
    ...Object.values(seat).flatMap(key => ['flight_' + key, 'flight_' + key + 'Night']), ...approaches];
  const decimal = minutes => Number.isFinite(minutes) ? (minutes / 60).toFixed(6) : '';
  const quote = value => {
    const text = String(value ?? '');
    const safe = /^\s*[=+@-]/.test(text) ? "'" + text : text;
    return /[\t\r\n"]/.test(safe) ? '"' + safe.replaceAll('"', '""') + '"' : safe;
  };

  function logTen(entries) {
    const rows = [...entries].sort((a, b) => a.date.localeCompare(b.date)).map(entry => {
      const flight = entry.kind === 'flight';
      const source = entry.logTen || {};
      const times = entry.allocation || {};
      const crew = [...new Set(entry.crew || [])];
      const row = {flight_flightDate: dateKey(entry.date), flight_type: flight ? '0' : '3',
        aircraftType_type: entry.aircraftType, flight_key: entry.id,
        flight_actualDepartureTime: (flight ? entry.hasBlockTimes : !entry.dateOnly) ? entry.date : '',
        flight_remarks: flight ? [entry.remarks, crew.slice(4).join(', ')].filter(Boolean).join('\n') : entry.activity};
      if (flight) {
        const split = (source.actualInstrumentMinutes || 0) + (source.simulatedInstrumentMinutes || 0) === entry.instrumentMinutes;
        const capacity = Object.values(times).filter(credit => credit.minutes > 0);
        Object.assign(row, {flight_flightNumber: entry.number, aircraft_aircraftID: entry.registration,
          aircraftType_selectedAircraftClass: {single: 'Single-Engine Land', multi: 'Multi-Engine Land'}[entry.engineClass],
          flight_from: entry.origin, flight_to: entry.destination,
          flight_route: entry.route?.length > 1 ? entry.route.map(segment => segment.join('→')).join(' / ') : '',
          flight_actualArrivalTime: entry.onBlock, flight_totalTime: decimal(entry.minutes), flight_night: decimal(entry.nightMinutes),
          flight_day: Number.isFinite(entry.nightMinutes) ? decimal(entry.minutes - entry.nightMinutes) : '',
          flight_dualGiven: decimal(entry.instructorMinutes), flight_examiner: decimal(entry.examinerMinutes),
          flight_actualInstrument: decimal(split ? source.actualInstrumentMinutes : entry.instrumentMinutes),
          flight_simulatedInstrument: decimal(split ? source.simulatedInstrumentMinutes : null),
          flight_simulator: decimal(source.simulatorMinutes), flight_ifr: decimal(source.ifrMinutes),
          flight_crossCountry: decimal(capacity.length === 1 ? capacity[0].crossCountryMinutes : null),
          flight_selectedCrewPIC: entry.pic, flight_selectedCrewSIC: entry.copilot,
          flight_selectedCrewStudent: source.student, flight_dayTakeoffs: source.dayTakeoffs, flight_nightTakeoffs: source.nightTakeoffs,
          flight_dayLandings: source.dayLandings, flight_nightLandings: source.nightLandings,
          flight_pilotFlyingCapacity: source.pilotFlying == null ? '' : Number(source.pilotFlying),
          jlog_registrationLiteral: entry.literalRegistration ? '1' : ''});
        crew.slice(0, 4).forEach((name, index) => row['flight_selectedCrewRelief' + (index ? index + 1 : '')] = name);
        entry.approaches?.slice(0, 10).forEach((value, index) => row[approaches[index]] = value);
      } else {
        Object.assign(row, {flight_simulator: decimal(entry.minutes), flight_sfi: decimal(entry.instructorMinutes),
          flight_simulatedInstrument: decimal(entry.instrumentMinutes), jlog_simulatorInstrument: decimal(entry.instrumentMinutes),
          flight_simulatorLocation: entry.location});
      }
      for (const [kind, key] of Object.entries(seat)) {
        row['flight_' + key] = decimal(times[kind]?.minutes);
        row['flight_' + key + 'Night'] = decimal(times[kind]?.nightMinutes);
      }
      return columns.map(key => quote(row[key])).join('\t');
    });
    return [columns.join('\t'), ...rows].join('\n') + '\n';
  }

  const groups = [['Flight details · UTC', 7], ['Block', 1], ['Single-engine', 6], ['Multi-engine', 8], ['Credit', 1],
    ['Instrument', 2], ['Specialist', 2], ['Take-offs', 2], ['Landings', 2], ['Simulator', 1]];
  const labels = ['Date', 'Aircraft', 'Registration', 'From', 'To', 'PIC / crew', 'Details', 'Total',
    ...['ICUS', 'Dual', 'PIC', 'ICUS', 'Dual', 'PIC', 'Co-pilot'].flatMap(role => [role + ' D', role + ' N']),
    'Unsplit', 'Flight', 'Sim', 'Instructor', 'XC', 'Day', 'Night', 'Day', 'Night', 'Hours'];
  const credits = {single: {picus: 1, dual: 3, pic: 5}, multi: {picus: 7, dual: 9, pic: 11, copilot: 13}};
  const zero = () => Array(25).fill(0);
  const format = (value, index) => !value ? '' : index >= 20 && index <= 23 ? String(value) : duration(value, 'decimal');

  function printRow(entry) {
    const values = zero();
    values[18] = entry.instructorMinutes || 0;
    if (entry.kind === 'simulator') {
      values[17] = entry.instrumentMinutes || 0;
      values[24] = entry.minutes || 0;
      return {values, text: [dateKey(entry.date), entry.aircraftType, 'SIM', '', '', '', entry.activity || 'Simulator session']};
    }
    values[0] = entry.minutes || 0;
    const notes = [entry.number, entry.opening ? 'Opening balance' : ''].filter(Boolean);
    for (const [role, credit] of Object.entries(entry.allocation || {})) {
      const index = credits[entry.engineClass]?.[role];
      const minutes = credit.minutes || 0;
      if (!minutes) continue;
      const night = entry.conditions === 'day' ? 0 : entry.conditions === 'night' ? minutes :
        credit.nightMinutes ?? (minutes === entry.minutes ? entry.nightMinutes : null);
      values[19] += credit.crossCountryMinutes || 0;
      if (index && Number.isFinite(night) && night <= minutes && night >= 0) {
        values[index] += minutes - night;
        values[index + 1] += night;
      } else {
        values[15] += minutes;
        notes.push(FlightData.capacities[role] + ' ' + duration(minutes, 'decimal'));
      }
    }
    const source = entry.logTen || {};
    values[16] = entry.instrumentMinutes || 0;
    [values[20], values[21], values[22], values[23], values[24]] = [source.dayTakeoffs, source.nightTakeoffs,
      source.dayLandings, source.nightLandings, source.simulatorMinutes].map(value => Number(value) || 0);
    const legs = route(entry);
    if (legs.length > 1) notes.push(FlightData.routeName(entry));
    return {values, text: [dateKey(entry.date), entry.aircraftType, entry.registration, entry.origin, entry.destination,
      [...new Set([entry.pic, entry.copilot, ...(entry.crew || [])].filter(Boolean))].join(', '), notes.join(' · ')]};
  }

  function printPages(entries, rowsPerPage = 26) {
    const rows = entries.map(printRow);
    const pages = [];
    let running = zero();
    for (let offset = 0; offset < rows.length; offset += rowsPerPage) {
      const slice = rows.slice(offset, offset + rowsPerPage);
      const page = zero();
      for (const {values} of slice) for (let i = 0; i < page.length; i++) page[i] += values[i];
      const carried = running;
      running = carried.map((value, i) => value + page[i]);
      pages.push({rows: slice.map(row => [...row.text, ...row.values.map(format)]), totals: [page, carried, running].map(values => values.map(format))});
    }
    return pages;
  }

  return {logTen, printPages, groups, labels};
})();
