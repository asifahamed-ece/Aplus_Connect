#!/usr/bin/env node
/**
 * Pairing must hold against someone on the same network who is not the user.
 *
 *  1. a code is accepted only while pairing is open, and dies after five wrong
 *     guesses in total, however many connections they arrive on;
 *  2. a hello with a malformed field is refused, never thrown on - main.js
 *     exits on an uncaught exception, so a throw is a remote kill switch;
 *  3. a stranger cannot make the desktop buffer an unbounded frame;
 *  4. nothing after a refusal is read from that socket, and it is closed.
 *
 * Phones that are already paired must not notice any of it.
 *
 * Real TLS sockets on free ports, temporary stores. Every check runs even when
 * an earlier one fails:  node scripts/check-pairing-security.js
 */
'use strict';

const assert = require('assert');
const { EventEmitter } = require('events');
const fs = require('fs');
const os = require('os');
const path = require('path');
const tls = require('tls');

const protocol = require('../services/companion-protocol');
const { handleHello } = require('../services/companion-handshake');
const CompanionService = require('../services/companion');
const MirrorService = require('../services/mirror');

const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'aplus-pairing-'));
const SECRET = Buffer.from('a-secret-only-the-phone-holds');
const { HELLO, HELLO_ACK, HELLO_ERROR, CLIPBOARD_SET } = protocol.TYPES;
const { BAD_CODE, AUTH_FAILED } = protocol.REASONS;

const wait = (ms) => new Promise((r) => setTimeout(r, ms));
let serial = 0;
const running = [];

function service() {
  serial += 1;
  return new CompanionService({
    port: 0,
    pcName: 'Test PC',
    settingsFile: path.join(dir, `settings-${serial}.json`),
    pairedDevicesFile: path.join(dir, `paired-${serial}.json`),
  });
}

async function listening(paired = false) {
  const c = service();
  running.push(c);
  if (paired) c.pairedDevices['dev-1'] = stored();
  const up = new Promise((r) => c.once('listening', r));
  c.start(0);
  await up;
  return c;
}

const stored = () => ({
  deviceId: 'dev-1', deviceName: 'Phone', pairedAt: 1, secret: SECRET.toString('base64'),
});

/** What the user does. Falls back to the always-on code of the old service. */
const open = (c) => (c.openPairing ? c.openPairing() : c.pairingCode);
const wrong = (code, n = 1) => String(100000 + ((Number(code) - 100000 + n) % 900000));

function hello(payload) {
  return protocol.encode({
    version: protocol.PROTOCOL_VERSION, type: HELLO, id: 'h', ts: 1, payload,
  });
}
const newPhone = (code, deviceId = 'new-phone') => hello({
  deviceId, deviceName: 'Phone', code, nonce: 'n', secret: SECRET.toString('base64'),
});
const pairedPhone = (extra = {}) => hello({
  deviceId: 'dev-1', deviceName: 'Phone', nonce: 'n',
  proof: protocol.computeProof(SECRET, 'dev-1', 'n'), ...extra,
});

/** Connects, writes `bytes`, and collects replies until close or `ms`. */
function talk(port, bytes, { ms = 1500, stopOnReply = false, ...options } = {}) {
  return new Promise((resolve) => {
    const replies = [];
    let buffer = Buffer.alloc(0);
    let done = false;
    const socket = tls.connect({ port, host: '127.0.0.1', rejectUnauthorized: false, ...options });
    const finish = (closed) => {
      if (done) return;
      done = true;
      clearTimeout(timer);
      resolve({ replies, closed, socket });
    };
    const timer = setTimeout(() => finish(false), ms);
    socket.on('secureConnect', () => socket.write(bytes));
    socket.on('error', () => {});
    socket.on('close', () => finish(true));
    socket.on('data', (chunk) => {
      buffer = Buffer.concat([buffer, chunk]);
      while (buffer.length >= 4 && buffer.length >= 4 + buffer.readInt32BE(0)) {
        const end = 4 + buffer.readInt32BE(0);
        replies.push(protocol.decode(buffer.subarray(0, end)));
        buffer = buffer.subarray(end);
        if (stopOnReply) finish(false);
      }
    });
  });
}

async function say(c, bytes) {
  const { replies, socket } = await talk(c.port, bytes, { stopOnReply: true });
  socket.destroy();
  return replies[0];
}

const refusedWith = (reply, reason, why) => {
  assert.ok(reply, `${why}: no answer`);
  assert.strictEqual(reply.type, HELLO_ERROR, `${why}: got ${reply.type}`);
  assert.strictEqual(reply.payload.reason, reason, why);
};

const checks = {
  async 'a code is refused while pairing is closed'() {
    const c = await listening();
    refusedWith(await say(c, newPhone(c.pairingCode || '123456')), BAD_CODE, 'closed pairing');
    assert.strictEqual(c.getInfo().code, null, 'a closed desktop still published a code');
    assert.strictEqual(c.pairingInfo().code, '', 'a closed desktop still offered a code');
  },

  async 'the code on screen pairs a phone, once'() {
    const c = await listening();
    const code = open(c);
    assert.strictEqual((await say(c, newPhone(code))).type, HELLO_ACK, 'the right code was refused');
    refusedWith(await say(c, newPhone(code, 'second')), BAD_CODE, 'a used code');
  },

  async 'five wrong guesses on five connections cancel the code'() {
    const c = await listening();
    const states = [];
    c.on('pairing-state', (s) => states.push(s));
    const code = open(c);
    for (let i = 1; i <= 5; i += 1) {
      refusedWith(await say(c, newPhone(wrong(code, i), `p${i}`)), BAD_CODE, `guess ${i}`);
    }
    refusedWith(await say(c, newPhone(code)), BAD_CODE, 'the right code after five wrong ones');
    assert.deepStrictEqual(states.pop(), { state: 'locked', reason: 'too-many-attempts' });

    // Nothing but the user may bring a code back.
    c.updateStatus();
    c.ensureValidPairingCode(true);
    c.pairingInfo();
    assert.strictEqual(c.getInfo().code, null, 'a cancelled code was silently replaced');
    assert.strictEqual(c.getInfo().pairing, 'locked');

    const fresh = c.openPairing();
    assert.strictEqual((await say(c, newPhone(fresh))).type, HELLO_ACK, 'a new code did not pair');
  },

  async 'four wrong guesses leave the code usable'() {
    const c = await listening();
    const code = open(c);
    for (let i = 1; i <= 4; i += 1) await say(c, newPhone(wrong(code, i)));
    assert.strictEqual((await say(c, newPhone(code))).type, HELLO_ACK);
  },

  async 'wrong guesses count through a rotation and through re-pairing'() {
    const c = await listening(true);
    const code = open(c);
    for (let i = 1; i <= 3; i += 1) await say(c, newPhone(wrong(code, i)));
    c.ensureValidPairingCode(true);
    const rotated = c.pairingCode;
    // A known device id with no proof is the other door to the same code.
    for (let i = 1; i <= 2; i += 1) {
      refusedWith(await say(c, newPhone(wrong(rotated, i), 'dev-1')), AUTH_FAILED, 'a re-pairing guess');
    }
    refusedWith(await say(c, newPhone(rotated)), BAD_CODE, 'the rotated code after five guesses');
  },

  async 'a paired phone reconnects whatever the pairing state, at no cost'() {
    const c = await listening(true);
    const back = async (why) => assert.strictEqual(
      (await say(c, pairedPhone({ code: '000000' }))).type, HELLO_ACK, why);
    await back('refused while closed');
    const code = open(c);
    for (let i = 0; i < 7; i += 1) await back('refused while open');
    assert.ok(c.isPairingCodeValid(code), 'a stale code with a valid proof used up attempts');
    for (let i = 1; i <= 5; i += 1) await say(c, newPhone(wrong(code, i)));
    assert.ok(!c.isPairingCodeValid(code));
    await back('refused while locked');
  },

  // Released phones hold a secret the desktop may have forgotten, and redial
  // every few seconds with proof, an old code and no secret. That can never
  // pair, so it is not a guess - and the right code must not look different.
  async 'a hello that cannot pair is not a guess, and gives nothing away'() {
    const c = await listening();
    const code = open(c);
    for (const tried of ['000000', '000000', '000000', '000000', '000000', '000000', code]) {
      refusedWith(await say(c, pairedPhone({ code: tried })), BAD_CODE, 'a hello with no secret');
    }
    assert.ok(c.isPairingCodeValid(code), 'a redialling phone cancelled the code');
  },

  'closing or stopping kills the code and its predecessor'() {
    for (const end of ['closePairing', 'stop']) {
      const c = service();
      const first = open(c);
      c.ensureValidPairingCode(true);
      const second = c.pairingCode;
      assert.ok(c.isPairingCodeValid(first) && c.isPairingCodeValid(second), 'grace window lost');
      assert.strictEqual(typeof c[end], 'function', `no ${end}()`);
      c[end]();
      assert.ok(!c.isPairingCodeValid(first), `${end}: the previous code outlived pairing`);
      assert.ok(!c.isPairingCodeValid(second), `${end}: the code outlived pairing`);
    }
  },

  'codes do not come from Math.random'() {
    const real = Math.random;
    Math.random = () => 0;
    try {
      const c = service();
      const codes = new Set();
      for (let i = 0; i < 5; i += 1) {
        codes.add(open(c));
        c.ensureValidPairingCode(true);
        codes.add(c.pairingCode);
      }
      for (const code of codes) assert.match(code, /^\d{6}$/);
      assert.ok(codes.size > 2, 'the codes follow Math.random');
    } finally {
      Math.random = real;
    }
  },

  'pairing ends when its window goes away'() {
    const { endPairingWithWindow } = require('../services/pairing-window');
    const leave = [
      (w) => w.emit('hide'),
      (w) => w.emit('minimize'),
      (w) => w.emit('closed'),
      (w) => w.webContents.emit('render-process-gone'),
      (w) => w.webContents.emit('did-start-navigation', { isMainFrame: true, isSameDocument: false }),
    ];
    for (const go of leave) {
      const c = service();
      const win = new EventEmitter();
      win.webContents = new EventEmitter();
      endPairingWithWindow(win, c);
      const code = c.openPairing();
      win.webContents.emit('did-start-navigation', { isMainFrame: true, isSameDocument: true });
      assert.ok(c.isPairingCodeValid(code), 'an in-page jump ended pairing');
      go(win);
      assert.ok(!c.isPairingCodeValid(code), `still open after ${go}`);
    }
  },

  'a malformed proof is a wrong proof'() {
    const good = protocol.computeProof(SECRET, 'dev-1', 'n');
    assert.strictEqual(protocol.verifyProof(SECRET, 'dev-1', 'n', good), true);
    for (const proof of ['é'.repeat(64), '€' + 'a'.repeat(63), 'a'.repeat(63), '', 7, null, {}, [good]]) {
      assert.strictEqual(protocol.verifyProof(SECRET, 'dev-1', 'n', proof), false);
    }
  },

  'no field of a hello can make the handshake throw'() {
    // JSON can carry an object that has no string form at all.
    const nasty = [7, true, [], ['dev-1'], {}, { toString: 1, valueOf: 1 }, 'é'.repeat(64)];
    const base = {
      deviceId: 'dev-1', deviceName: 'Phone', nonce: 'n', code: '000000',
      secret: 'cw==', proof: 'a'.repeat(64),
    };
    const payloads = ['text', 7, [], true];
    for (const field of Object.keys(base)) {
      for (const value of nasty) payloads.push({ ...base, [field]: value });
    }
    for (const deviceId of ['__proto__', 'constructor', 'toString']) payloads.push({ ...base, deviceId });

    for (const codeOk of [false, true]) {
      for (const payload of payloads) {
        const host = {
          pairedDevices: { 'dev-1': stored() },
          isPairingCodeValid: () => codeOk,
          savePairedDevices: () => true,
          logLine() {},
        };
        const socket = { write() {}, end() {}, destroy() {} };
        const wire = protocol.decode(hello(payload));
        assert.doesNotThrow(() => handleHello(host, socket, wire), JSON.stringify(payload));
        for (const [id, device] of Object.entries(host.pairedDevices)) {
          assert.strictEqual(typeof device.secret, 'string', id);
          assert.strictEqual(typeof device.deviceName, 'string', id);
        }
        assert.strictEqual(Object.getPrototypeOf(host.pairedDevices), Object.prototype);
        if (!codeOk) assert.ok(!socket.handshakeDone, `trusted ${JSON.stringify(payload)}`);
      }
    }
  },

  async 'a non-ASCII proof over the wire is refused, not fatal'() {
    const c = await listening(true);
    // In production this is main.js's uncaughtException, which exits.
    let thrown = null;
    const catcher = (err) => { thrown = err; };
    process.once('uncaughtException', catcher);
    const reply = await say(c, pairedPhone({ proof: 'é'.repeat(64) }));
    process.removeListener('uncaughtException', catcher);
    assert.ifError(thrown);
    refusedWith(reply, AUTH_FAILED, 'a non-ASCII proof');
  },

  async 'a stranger cannot announce a huge frame'() {
    const c = await listening();
    const header = (n) => { const b = Buffer.alloc(4); b.writeInt32BE(n); return b; };
    for (const n of [0x7fffffff, protocol.MAX_FRAME_BYTES + 1, protocol.MAX_FRAME_BYTES, 0, -1]) {
      const { closed } = await talk(c.port, header(n), { ms: 700 });
      assert.ok(closed, `a header announcing ${n} bytes was waited on`);
    }
  },

  async 'a paired phone still sends full-size frames'() {
    const c = await listening(true);
    const text = 'x'.repeat(200 * 1024);
    const got = new Promise((r) => c.once('clipboard', r));
    const clip = protocol.encode({ version: protocol.PROTOCOL_VERSION, type: CLIPBOARD_SET, id: 'c', ts: 1, payload: { text, hash: 'h' } });
    // In one write: the larger limit must apply from the hello onwards.
    const { socket } = await talk(c.port, Buffer.concat([pairedPhone(), clip]), { stopOnReply: true });
    const clipboard = await Promise.race([got, wait(1500)]);
    socket.destroy();
    assert.strictEqual(clipboard && clipboard.text.length, text.length);
  },

  async 'one connection gets one answer, then nothing'() {
    const c = await listening(true);
    const code = open(c);
    const batch = [1, 2, 3].map((i) => newPhone(wrong(code, i)));
    const { replies, closed } = await talk(c.port, Buffer.concat([...batch, newPhone(code), pairedPhone()]));
    assert.deepStrictEqual(replies.map((r) => r.type), [HELLO_ERROR], 'later hellos were answered');
    assert.ok(closed, 'the socket stayed open');
    assert.ok(!c.pairedDevices['new-phone'], 'a later hello on a refused socket paired');
    assert.ok(c.isPairingCodeValid(code), 'more than one guess was read from one connection');
  },

  async 'the video socket stops at a refusal too'() {
    const mirror = new MirrorService({ port: 0, pairedDevices: { 'dev-1': stored() } });
    let trusted = 0;
    mirror.on('client-paired', () => { trusted += 1; });
    running.push(mirror);
    await mirror.start(0);
    const { replies, closed } = await talk(
      mirror.port, Buffer.concat([pairedPhone({ proof: 'bad' }), pairedPhone()]));
    assert.deepStrictEqual(replies.map((r) => r.type), [HELLO_ERROR]);
    assert.strictEqual(trusted, 0, 'a hello after the refusal was trusted');
    assert.ok(closed, 'the socket stayed open');
    const { replies: ok, socket } = await talk(mirror.port, pairedPhone(), { stopOnReply: true });
    socket.destroy();
    assert.strictEqual(ok[0].type, HELLO_ACK, 'the paired phone lost its video socket');
  },

  async 'a refused peer that never hangs up is cut off'() {
    const c = await listening();
    const { replies, socket } = await talk(c.port, newPhone('000000'), { ms: 3500, allowHalfOpen: true });
    const left = c.clients.size;
    socket.destroy();
    assert.strictEqual(replies.length, 1, 'the refusal did not arrive');
    assert.strictEqual(left, 0, 'the desktop still holds the refused socket');
  },
};

async function run() {
  console.log('pairing security:');
  let failed = 0;
  for (const [name, check] of Object.entries(checks)) {
    try {
      await check();
      console.log(`  ok    ${name}`);
    } catch (err) {
      failed += 1;
      console.log(`  FAIL  ${name}\n        ${String(err.message).split('\n')[0]}`);
    }
    while (running.length) running.pop().stop();
  }
  fs.rmSync(dir, { recursive: true, force: true });
  console.log(failed ? `pairing security: ${failed} failed` : 'pairing security: ok');
  process.exit(failed ? 1 : 0);
}

run();
