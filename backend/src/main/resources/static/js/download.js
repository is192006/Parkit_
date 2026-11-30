/**
 * Client-side file downloads (receipts, calendar entries, CSV exports): the file is
 * built in the browser and saved through a temporary object URL.
 */

/** Saves text as a file. */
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

/** One CSV field (RFC 4180): quoted when it holds a comma, quote or line break. */
function csvField(value) {
  if (value === null || value === undefined) return '';
  let s = String(value);
  // Neutralise spreadsheet formulas (CSV injection) in text that starts with = + - @.
  if (/^[=+\-@\t\r]/.test(s) && !/^-?\d+(\.\d+)?$/.test(s)) s = `'${s}`;
  return /[",\r\n]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s;
}

/**
 * Builds CSV text from rows.
 * @param {Array<[string, (row: any) => any]>} columns  header + value getter
 * @param {any[]} rows
 */
export function toCsv(columns, rows) {
  const lines = [columns.map(([h]) => csvField(h)).join(',')];
  for (const row of rows) lines.push(columns.map(([, get]) => csvField(get(row))).join(','));
  return `${lines.join('\r\n')}\r\n`;
}

/** Saves rows as a .csv file. The BOM makes Excel read ₹ and other UTF-8 text correctly. */
export function downloadCsv(filename, columns, rows) {
  downloadText(filename, `﻿${toCsv(columns, rows)}`, 'text/csv;charset=utf-8');
}
