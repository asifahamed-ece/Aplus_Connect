#!/usr/bin/env node
/**
 * Regression checks for companion findings 2, 3, 7, 8.
 *
 * 2. pairingInfo()/getInfo() must refresh a stale pairing code via
 *    ensureValidPairingCode() instead of handing out the expired startup code.
 * 3. The grace window must be PAIRING_CODE_GRACE_MS (2 min) from rotation,
 *    not the outgoing code's original expiry.
 * 7. handleFileDone must not throw when previewCache.commit() fails; the
 *    fallback Downloads path must survive and still emit file-transfer-done.
 * 8. Persistence failures must roll back: setEnabled(false) with unwritable
 *    settings restores `enabled` and does not emit enabled-changed;
 *    unpairDevice() with unwritable store restores the device.
 *
 *   node scripts/check-companion-regressions.js
 */
'use strict';

const assert = require('assert');
const fs = require('fs');
const os = require('os');
const path = require('path');

const CompanionService = require('../services/companion');

function tmpSettingsFile(tag) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), `aplus-${tag}-`));
  return { dir, file: path.join(dir, 'settings.json'), devicesFile: path.join(dir, 'paired.json') };
}

async function testPairingInfoRefreshesStaleCode() {
  const c = new CompanionService({ pcId: 't', pcName: 'T', settingsFile: tmpSettingsFile('pair').file, pairedDevicesFile: tmpSettingsFile('pair2').devicesFile });
  const old = c.openPairing();
  c.pairingCodeExpiresAt = Date.now() - 1000; // expired
  const info = c.pairingInfo();
  assert.notStrictEqual(info.code, old, 'pairingInfo must rotate an expired code');
  assert.ok(c.pairingCodeExpiresAt > Date.now(), 'rotated code must be fresh');
  console.log('  ok  pairingInfo rotates expired code');
}

async function testGetInfoRefreshesStaleCode() {
  const c = new CompanionService({ pcId: 't', pcName: 'T', settingsFile: tmpSettingsFile('gi').file, pairedDevicesFile: tmpSettingsFile('gi2').devicesFile });
  const old = c.openPairing();
  c.pairingCodeExpiresAt = Date.now() - 1000;
  const info = c.getInfo();
  assert.notStrictEqual(info.code, old, 'getInfo must rotate an expired code');
  console.log('  ok  getInfo rotates expired code');
}

async function testGraceWindowIsTwoMinutes() {
  const c = new CompanionService({ pcId: 't', pcName: 'T', settingsFile: tmpSettingsFile('gr').file, pairedDevicesFile: tmpSettingsFile('gr2').devicesFile });
  const oldCode = c.openPairing();
  c.pairingCodeExpiresAt = Date.now() + 10000; // 10s left, inside refresh threshold
  const before = Date.now();
  c.ensureValidPairingCode(false);
  const graceEnd = c.previousPairingCodeExpiresAt;
  assert.strictEqual(c.previousPairingCode, oldCode);
  // Grace must be ~2 minutes from rotation, NOT the +10s original expiry.
  assert.ok(graceEnd - before >= 110000, `grace window too short: ${graceEnd - before}ms (expected ~120000)`);
  assert.ok(graceEnd - before <= 130000, `grace window too long: ${graceEnd - before}ms`);
  // Old code still valid right after rotation; new code valid too.
  assert.strictEqual(c.isPairingCodeValid(oldCode), true);
  assert.strictEqual(c.isPairingCodeValid(c.pairingCode), true);
  console.log('  ok  grace window is ~2 minutes from rotation');
}

async function testSetEnabledRollsBackOnSaveFailure() {
  const { file, devicesFile } = tmpSettingsFile('kill');
  const c = new CompanionService({ pcId: 't', pcName: 'T', settingsFile: file, pairedDevicesFile: devicesFile });
  // Make the settings path unwritable: point at a directory instead of a file.
  c.settingsFile = os.tmpdir();
  const wasEnabled = c.enabled;
  let emitted = false;
  c.on('enabled-changed', () => { emitted = true; });
  const result = c.setEnabled(!wasEnabled);
  assert.strictEqual(c.enabled, wasEnabled, 'enabled must roll back when saveSettings fails');
  assert.strictEqual(emitted, false, 'enabled-changed must not emit on rollback');
  assert.strictEqual(result && result.persisted, false, 'result should report persisted:false');
  console.log('  ok  setEnabled rolls back on persistence failure');
}

async function testUnpairRollsBackOnSaveFailure() {
  const { file, devicesFile } = tmpSettingsFile('unpair');
  const c = new CompanionService({ pcId: 't', pcName: 'T', settingsFile: file, pairedDevicesFile: devicesFile });
  c.pairedDevices['dev-1'] = { deviceId: 'dev-1', deviceName: 'Phone', secret: 's3cret' };
  c.pairedDevicesFile = os.tmpdir(); // unwritable target
  let emitted = false;
  c.on('device-unpaired', () => { emitted = true; });
  const result = c.unpairDevice('dev-1');
  assert.ok(c.pairedDevices['dev-1'], 'device must be restored when save fails');
  assert.strictEqual(emitted, false, 'device-unpaired must not emit on rollback');
  assert.strictEqual(result, false, 'unpairDevice should return false on rollback');
  console.log('  ok  unpairDevice rolls back on persistence failure');
}

async function testHandleFileDoneSurvivesCommitFailure() {
  const { file, devicesFile } = tmpSettingsFile('prev');
  const c = new CompanionService({ pcId: 't', pcName: 'T', settingsFile: file, pairedDevicesFile: devicesFile });
  // Force commit to throw, as an unwritable preview cache would.
  c.previewCache = {
    commit() { throw new Error('EROFS: read-only file system'); },
    pathFor() { throw new Error('EROFS: read-only file system'); },
  };
  const fallback = path.join(os.tmpdir(), 'aplus-fallback-test.txt');
  fs.writeFileSync(fallback, 'hello');

  const { Writable } = require('stream');
  const socket = {
    deviceName: 'Test Phone',
    activeTransfers: new Map(),
  };
  const transfer = {
    name: 'aplus-fallback-test.txt',
    size: 5,
    received: 5,
    phonePath: '/sdcard/test.txt',
    targetPath: fallback,
    forViewing: true,
    contentHash: null,
    stream: new Writable({ write(chunk, enc, cb) { cb(); } }),
  };
  // commit path requires a contentHash digest; give a fake one
  transfer.contentHash = { digest: () => 'a'.repeat(64) };
  socket.activeTransfers.set('t1', transfer);

  let done = null;
  c.on('file-transfer-done', (d) => { done = d; });

  // Must not throw (a throw here would become uncaughtException in prod).
  c.handleFileDone(socket, { id: 't1' });
  await new Promise((r) => setTimeout(r, 50));
  assert.ok(done, 'file-transfer-done must still emit when preview commit fails');
  assert.strictEqual(done.path, fallback, 'fallback targetPath must be preserved');
  console.log('  ok  handleFileDone survives previewCache.commit failure');
}

async function testPairingRollsBackWhenSaveFails() {
  // Batch 2 review HIGH-2: remember() must roll back + refuse when the
  // secret cannot be persisted, instead of trusting a RAM-only pairing.
  const { handleHello } = require('../services/companion-handshake');
  const { Writable } = require('stream');
  const secretB64 = Buffer.from('s3cret-bytes-0123456789').toString('base64');
  let endCalled = false;
  let written = '';
  const socket = new Writable({
    write(chunk, enc, cb) { written += chunk.toString(); cb(); },
  });
  socket.end = () => { endCalled = true; };
  socket.clientIp = '203.0.113.7';

  const host = {
    pairedDevices: {},
    pcId: 'test-pc',
    fingerprint: 'AA:BB',
    isPairingCodeValid: () => true,
    savePairedDevices: () => false, // unwritable store
    onPaired: () => { throw new Error('onPaired must not fire on rollback'); },
    logLine: () => {},
  };
  const message = {
    payload: { deviceId: 'dev-new', deviceName: 'Phone', code: '123456', secret: secretB64 },
  };
  const trusted = handleHello(host, socket, message, { allowPairing: true });
  assert.strictEqual(trusted, false, 'pairing must be refused when the secret cannot persist');
  assert.strictEqual(host.pairedDevices['dev-new'], undefined, 'in-memory secret must roll back');
  assert.strictEqual(endCalled, true, 'socket must be ended on refusal');
  console.log('  ok  pairing rolls back and refuses when save fails (HIGH-2)');
}

async function run() {
  console.log('companion regressions (findings 2,3,7,8):');
  await testPairingInfoRefreshesStaleCode();
  await testGetInfoRefreshesStaleCode();
  await testGraceWindowIsTwoMinutes();
  await testSetEnabledRollsBackOnSaveFailure();
  await testUnpairRollsBackOnSaveFailure();
  await testHandleFileDoneSurvivesCommitFailure();
  await testPairingRollsBackWhenSaveFails();
  console.log('companion regressions: ok');
}

run().catch((e) => { console.error(e); process.exit(1); });
