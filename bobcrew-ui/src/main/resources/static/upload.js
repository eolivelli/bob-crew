'use strict';

// File uploads with progress and cancel. fetch() reports nothing while a request body goes out, and a file
// of several gigabytes takes minutes, so uploads go through XMLHttpRequest, whose upload events say how much
// has been sent and which can be aborted. Aborting mid-body is safe: the UI streams the body on to the
// server, which spools it whole before writing anything into the container, so a cut-off body leaves no file.

/**
 * Sends `file` with PUT to `url`. `onProgress(loaded, total)` is called as the body goes out, and `onSent()`
 * once all of it has (the server then still writes it into the workspace). Returns `{ done, abort }`: `done`
 * resolves to `{ status, statusText, responseText }` whatever the status, and to `{ aborted: true }` after
 * `abort()`; it rejects only when the request could not be made at all.
 */
function sendUpload(url, file, onProgress, onSent, Xhr) {
  const xhr = new (Xhr || XMLHttpRequest)();
  const done = new Promise((resolve, reject) => {
    xhr.upload.addEventListener('progress', (e) => {
      if (onProgress) onProgress(e.loaded, e.lengthComputable ? e.total : file.size);
    });
    xhr.upload.addEventListener('load', () => { if (onSent) onSent(); });
    xhr.addEventListener('load', () => resolve({
      status: xhr.status, statusText: xhr.statusText, responseText: xhr.responseText,
    }));
    xhr.addEventListener('abort', () => resolve({ aborted: true }));
    xhr.addEventListener('error', () => reject(new Error('the connection to the UI failed')));
  });
  xhr.open('PUT', url);
  xhr.setRequestHeader('X-BobCrew', '1');
  xhr.setRequestHeader('Content-Type', 'application/octet-stream');
  xhr.send(file);
  return { done, abort: () => xhr.abort() };
}

/**
 * What a finished upload request means: null for a success, else `{ message, login }`, the message being the
 * server's own when it sent one (as `checked` in app.js reads it), and `login` set when the user must log in.
 */
function uploadFailure(result) {
  if (result.status >= 200 && result.status < 300) return null;
  let message = `${result.status} ${result.statusText || ''}`.trim();
  let login = null;
  try {
    const detail = JSON.parse(result.responseText);
    if (detail && (detail.error || detail.message)) message = detail.error || detail.message;
    if (result.status === 401 && detail && detail.login) login = detail.login;
  } catch (e) { /* not JSON */ }
  return { message, login };
}

function uploadSizeText(bytes) {
  const units = ['B', 'KiB', 'MiB', 'GiB', 'TiB'];
  let value = bytes;
  let unit = 0;
  while (value >= 1024 && unit < units.length - 1) {
    value /= 1024;
    unit++;
  }
  return `${value.toFixed(unit === 0 ? 0 : 1)} ${units[unit]}`;
}

function uploadDurationText(seconds) {
  if (seconds < 60) return `${Math.max(1, Math.round(seconds))} s`;
  if (seconds < 3600) return `${Math.round(seconds / 60)} min`;
  const hours = Math.floor(seconds / 3600);
  return `${hours} h ${Math.round((seconds - hours * 3600) / 60)} min`;
}

/**
 * The line shown while a file goes out, from `{ name, index, count, loaded, total, elapsedMs, sent }`
 * (`index` from 1). The rate and time left appear once there is a second of data to estimate them from.
 */
function uploadProgressText(p) {
  const which = p.count > 1 ? `${p.name} (${p.index} of ${p.count})` : p.name;
  if (p.sent) return `${which}: sent, the server is writing it into the workspace…`;
  const percent = p.total > 0 ? Math.floor((p.loaded / p.total) * 100) : 0;
  let text = `${which}: ${uploadSizeText(p.loaded)} of ${uploadSizeText(p.total)} (${percent}%)`;
  if (p.elapsedMs >= 1000 && p.loaded > 0) {
    const rate = p.loaded / (p.elapsedMs / 1000);
    text += `, ${uploadSizeText(rate)}/s`;
    if (p.total > p.loaded) text += `, about ${uploadDurationText((p.total - p.loaded) / rate)} left`;
  }
  return text;
}
