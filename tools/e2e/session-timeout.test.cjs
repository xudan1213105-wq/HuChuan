'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const {join} = require('node:path');
const vm = require('node:vm');

const web = join(__dirname, '../../src/Web');
const script = new vm.Script(readFileSync(join(web, 'app.js'), 'utf8'), {filename:'app.js'});
const html = readFileSync(join(web, 'index.html'), 'utf8');
const settle = () => new Promise(resolve => setImmediate(resolve));

// Run the real page handlers with an isolated DOM, clock and server per test.
async function openPage({connected = false, qr = false, reply = 204} = {}) {
  const ui = {};
  for (const [tag, id] of html.matchAll(/<[^>]*\bid="([^"]+)"[^>]*>/g)) {
    ui[id] = {hidden:/\bhidden\b/.test(tag), disabled:false, value:'', textContent:'', replaceChildren() {}};
  }
  const timers = new Map(), alerts = [], posts = [];
  let now = 0, nextId = 0;
  async function advance(ms) {
    const end = now + ms;
    while (timers.size) {
      const [id, timer] = [...timers].sort((a, b) => a[1].at - b[1].at)[0];
      if (timer.at > end) break;
      timers.delete(id);
      now = timer.at;
      timer.fn();
      await settle();
    }
    now = end;
    await settle();
  }
  function fetch(path, options = {}) {
    if (path.startsWith('/api/files')) {
      return connected ? Response.json({computer:'PC', files:[], version:'1'}) : new Response(null, {status:401});
    }
    if (path.startsWith('/api/text')) return new Response(null, {status:204});
    assert.ok(['/api/pair', '/api/leave'].includes(path), path);
    const {method, signal} = options;
    posts.push({path, method, signal});
    if (reply === 'pending') {
      return new Promise((resolve, reject) => {
        signal?.addEventListener('abort', () => reject(signal.reason), {once:true});
      });
    }
    if (reply === 204 || reply === 200) connected = path === '/api/pair';
    // A 200 with a body that never ends must be handled from status alone.
    return new Response(reply === 200 ? new ReadableStream() : null, {status:reply});
  }
  script.runInNewContext({
    document:{getElementById:id => ui[id], addEventListener() {}},
    location:{hash:qr ? '#' + 'a'.repeat(48) : ''}, history:{replaceState() {}},
    fetch, AbortController, alert:message => alerts.push(message),
    setInterval() {}, // Keep recurring background polling out of the one-shot timer checks.
    setTimeout(fn, ms) {
      timers.set(++nextId, {at:now + ms, fn});
      return nextId;
    },
    clearTimeout:id => timers.delete(id)
  });
  await settle();
  async function submit(action, status) {
    reply = status;
    if (action === 'pair') {
      assert.equal(ui.connect.disabled, false);
      ui.pin.value = '123456';
      ui.form.onsubmit({preventDefault() {}});
    } else {
      assert.equal(ui.leave.hidden || ui.leave.disabled, false);
      void ui.leave.onclick();
    }
    await settle();
    assert.equal(posts.at(-1)?.path, '/api/' + action);
    assert.equal(posts.at(-1).method, 'POST');
  }
  function expectConnected(expected) {
    assert.equal(ui.transfer.hidden, !expected);
    assert.equal(ui.pairing.hidden, expected);
    assert.equal(ui.leave.hidden, !expected);
    assert.equal(ui.connect.disabled, false);
    assert.equal(timers.size, 0, 'A one-shot timer was left running');
  }
  return {ui, posts, alerts, advance, submit, expectConnected};
}

for (const status of [204, 200]) {
  test(`pair and leave finish on HTTP ${status} headers and clear timers`, async () => {
    const page = await openPage();
    await page.submit('pair', status);
    page.expectConnected(true);
    await page.submit('leave', status);
    page.expectConnected(false);
    assert.equal(page.ui.error.textContent, '');
    assert.deepEqual(page.alerts, []);
  });
}

test('pair reports HTTP errors and permits a fresh attempt', async () => {
  const page = await openPage();
  for (const [status, message] of [[401, /配对码/], [409, /已有设备/], [429, /次数过多/]]) {
    await page.submit('pair', status);
    page.expectConnected(false);
    assert.match(page.ui.error.textContent, message);
  }
  await page.submit('pair', 204);
  page.expectConnected(true);
});

test('failed leave retains the session, then 401 returns to pairing', async () => {
  const page = await openPage({connected:true});
  await page.submit('leave', 503);
  page.expectConnected(true);
  assert.match(page.alerts[0], /断开/);
  await page.submit('leave', 401);
  page.expectConnected(false);
  assert.equal(page.alerts.length, 1);
});

for (const qr of [false, true]) {
  test(`${qr ? 'QR' : 'PIN'} pairing aborts at 15 seconds and permits manual retry`, async () => {
    const page = await openPage({qr, reply:'pending'});
    if (!qr) await page.submit('pair', 'pending');
    assert.equal(page.posts[0]?.path, '/api/pair');
    await page.advance(14999);
    assert.equal(page.ui.connect.disabled, true);
    assert.equal(page.ui.error.textContent, '');
    await page.advance(1);
    page.expectConnected(false);
    assert.match(page.ui.error.textContent, /失败|超时|未确认/);
    assert.equal(page.posts[0].signal?.aborted, true);
    await page.submit('pair', 204);
    page.expectConnected(true);
    assert.equal(page.posts.length, 2);
  });
}

test('leave aborts at 15 seconds, reports failure and permits retry', async () => {
  const page = await openPage({connected:true});
  await page.submit('leave', 'pending');
  await page.advance(14999);
  assert.equal(page.ui.transfer.hidden, false);
  assert.deepEqual(page.alerts, []);
  await page.advance(1);
  assert.match(page.alerts[0], /断开|超时/);
  page.expectConnected(true);
  assert.equal(page.posts[0].signal?.aborted, true);
  await page.submit('leave', 204);
  page.expectConnected(false);
  assert.equal(page.posts.length, 2);
  assert.equal(page.alerts.length, 1);
});
