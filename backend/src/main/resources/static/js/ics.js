/**
 * "Add to calendar": builds an iCalendar (RFC 5545) file for a booking and hands it
 * to the browser as a download. Times are UTC instants from the API, so every
 * calendar app shows them in its own zone correctly. Built entirely in the browser.
 */

/** 20261121T023000Z for an ISO instant. */
function icsTime(value) {
  return new Date(value).toISOString().replace(/[-:]/g, '').replace(/\.\d{3}/, '');
}

/** Escapes TEXT values (RFC 5545 §3.3.11). */
function icsText(value) {
  return String(value ?? '').replace(/\\/g, '\\\\').replace(/;/g, '\\;').replace(/,/g, '\\,').replace(/\r?\n/g, '\\n');
}

/** Folds lines longer than 75 octets (approximated by characters) with CRLF + space. */
function fold(line) {
  const out = [];
  let rest = line;
  while (rest.length > 74) {
    out.push(rest.slice(0, 74));
    rest = ` ${rest.slice(74)}`;
  }
  out.push(rest);
  return out.join('\r\n');
}

/**
 * @param {{reference: string, startTime: string, endTime: string, slotNumber?: string,
 *          registrationNumber?: string}} booking
 * @param {{facilityName?: string, detailsUrl?: string}} [opts]
 * @returns {string} the .ics file content
 */
export function bookingIcs(booking, { facilityName = 'ParkIt', detailsUrl } = {}) {
  const description = [
    `Booking reference: ${booking.reference}`,
    booking.slotNumber ? `Slot: ${booking.slotNumber}` : null,
    booking.registrationNumber ? `Vehicle: ${booking.registrationNumber}` : null,
    'Arrive within 15 minutes of the start time and show your QR code at the entrance.',
    detailsUrl ? `Details: ${detailsUrl}` : null,
  ].filter(Boolean).join('\n');

  const lines = [
    'BEGIN:VCALENDAR',
    'VERSION:2.0',
    'PRODID:-//ParkIt//Booking//EN',
    'CALSCALE:GREGORIAN',
    'METHOD:PUBLISH',
    'BEGIN:VEVENT',
    `UID:${booking.reference}@parkit`,
    `DTSTAMP:${icsTime(new Date().toISOString())}`,
    `DTSTART:${icsTime(booking.startTime)}`,
    `DTEND:${icsTime(booking.endTime)}`,
    `SUMMARY:${icsText(`Parking at ${facilityName}${booking.slotNumber ? ` · slot ${booking.slotNumber}` : ''}`)}`,
    `DESCRIPTION:${icsText(description)}`,
    `LOCATION:${icsText(facilityName)}`,
    detailsUrl ? `URL:${detailsUrl}` : null,
    'BEGIN:VALARM',
    'TRIGGER:-PT30M',
    'ACTION:DISPLAY',
    `DESCRIPTION:${icsText(`Parking starts in 30 minutes (${booking.reference})`)}`,
    'END:VALARM',
    'END:VEVENT',
    'END:VCALENDAR',
  ].filter(Boolean);
  return `${lines.map(fold).join('\r\n')}\r\n`;
}

/** Saves text as a file through a temporary object URL. */
export function downloadText(filename, text, type = 'text/plain;charset=utf-8') {
  const url = URL.createObjectURL(new Blob([text], { type }));
  const a = document.createElement('a');
  a.href = url;
  a.download = filename;
  document.body.append(a);
  a.click();
  a.remove();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

export function downloadBookingIcs(booking, opts) {
  downloadText(`parkit-${booking.reference}.ics`, bookingIcs(booking, opts), 'text/calendar;charset=utf-8');
}
