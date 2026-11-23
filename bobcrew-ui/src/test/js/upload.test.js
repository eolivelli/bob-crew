// Checks the upload progress, cancel and failure handling:  node bobcrew-ui/src/test/js/upload.test.js
// Needs Node 18 or newer. Maven runs it in the test phase (exec-maven-plugin in bobcrew-ui/pom.xml); -DskipTests skips it.
const fs = require('fs'), vm = require('vm'), path = require('path'), assert = require('assert');
const ctx = vm.createContext({});
vm.runInContext(fs.readFileSync(path.join(__dirname, '../../main/resources/static/upload.js'), 'utf8'), ctx);

// ---- uploadProgressText ----

const GiB = 1024 ** 3, MiB = 1024 ** 2;

// at the start: no rate yet
assert.strictEqual(ctx.uploadProgressText({ name: 'big.iso', index: 1, count: 1, loaded: 0, total: 3 * GiB, elapsedMs: 0 }),
  'big.iso: 0 B of 3.0 GiB (0%)');

// on the way: rate and time left; several files say which one
assert.strictEqual(ctx.uploadProgressText({
  name: 'big.iso', index: 2, count: 3, loaded: 1.2 * GiB, total: 3 * GiB, elapsedMs: 1.2 * GiB / (25 * MiB) * 1000,
}), 'big.iso (2 of 3): 1.2 GiB of 3.0 GiB (40%), 25.0 MiB/s, about 1 min left');

// hours
assert.strictEqual(ctx.uploadProgressText({
  name: 'f', index: 1, count: 1, loaded: 1 * MiB, total: 7201 * MiB, elapsedMs: 1000,
}), 'f: 1.0 MiB of 7.0 GiB (0%), 1.0 MiB/s, about 2 h 0 min left');

// all sent: the server still writes it
assert.strictEqual(ctx.uploadProgressText({ name: 'f', index: 1, count: 1, loaded: 5, total: 5, elapsedMs: 9, sent: true }),
  'f: sent, the server is writing it into the workspace…');

// an empty file does not divide by zero
assert.strictEqual(ctx.uploadProgressText({ name: 'e', index: 1, count: 1, loaded: 0, total: 0, elapsedMs: 5000 }),
  'e: 0 B of 0 B (0%)');

// ---- uploadFailure ----

assert.strictEqual(ctx.uploadFailure({ status: 201, statusText: 'Created', responseText: '{}' }), null);
assert.deepStrictEqual({ ...ctx.uploadFailure({ status: 413, statusText: '', responseText: '{"error":"The file is larger than the server accepts (200 MB)"}' }) },
  { message: 'The file is larger than the server accepts (200 MB)', login: null });
assert.deepStrictEqual({ ...ctx.uploadFailure({ status: 502, statusText: 'Bad Gateway', responseText: '<html>' }) },
  { message: '502 Bad Gateway', login: null });
assert.deepStrictEqual({ ...ctx.uploadFailure({ status: 401, statusText: '', responseText: '{"error":"Log in to continue","login":"/login"}' }) },
  { message: 'Log in to continue', login: '/login' });

// ---- sendUpload, with a stand-in for XMLHttpRequest ----

class FakeXhr {
  constructor() {
    this.listeners = {};
    this.upload = { listeners: {}, addEventListener: (t, f) => { this.upload.listeners[t] = f; } };
    this.headers = {};
    FakeXhr.last = this;
  }
  addEventListener(t, f) { this.listeners[t] = f; }
  open(method, url) { this.method = method; this.url = url; }
  setRequestHeader(name, value) { this.headers[name] = value; }
  send(body) { this.body = body; }
  abort() { this.listeners.abort(); }
}

(async () => {
  const file = { size: 100 };
  const progress = [];
  let sent = false;
  const request = ctx.sendUpload('/api/sessions/s/files?path=a', file,
    (loaded, total) => progress.push([loaded, total]), () => { sent = true; }, FakeXhr);
  const xhr = FakeXhr.last;
  assert.strictEqual(xhr.method, 'PUT');
  assert.strictEqual(xhr.url, '/api/sessions/s/files?path=a');
  assert.strictEqual(xhr.headers['X-BobCrew'], '1'); // LocalOnlyFilter refuses changes without it
  assert.strictEqual(xhr.body, file);
  xhr.upload.listeners.progress({ loaded: 40, total: 100, lengthComputable: true });
  xhr.upload.listeners.progress({ loaded: 60, total: 0, lengthComputable: false });
  xhr.upload.listeners.load();
  assert.deepStrictEqual(progress, [[40, 100], [60, 100]]);
  assert.strictEqual(sent, true);
  xhr.status = 201; xhr.statusText = 'Created'; xhr.responseText = '{"path":"/opt/workspace/a","size":100}';
  xhr.listeners.load();
  const result = await request.done;
  assert.strictEqual(result.status, 201);
  assert.strictEqual(result.aborted, undefined);

  // cancelled
  const cancelled = ctx.sendUpload('/x', file, null, null, FakeXhr);
  cancelled.abort();
  assert.strictEqual((await cancelled.done).aborted, true);

  // the connection failed
  const failed = ctx.sendUpload('/x', file, null, null, FakeXhr);
  FakeXhr.last.listeners.error();
  await assert.rejects(failed.done, /connection to the UI failed/);

  console.log('upload.test.js: all passed');
})().catch((e) => { console.error(e); process.exit(1); });
