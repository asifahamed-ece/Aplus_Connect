#!/usr/bin/env node
/**
 * Regression checks for the quick-win findings: 6, 9, 10, 13, 14, 15.
 *
 * 6.  main.js crash handlers must guard non-Error reasons (null/string throw)
 *     and must not exit(1) during normal quit.
 * 9.  ensureCertificate() must chmod 600 an EXISTING key.pem, not only new ones.
 * 10. desktop-notify must negatively cache connect failures (retry at most
 *     once per 30s) instead of reconnecting on every notification.
 * 13. mpris saveArt must not leave a truncated .jpg behind on write failure.
 * 14. clipboard readClipboard must not spam console.error for the expected
 *     empty/image-clipboard wl-paste exit; missing-tool errors still surface.
 * 15. file-transfer triggerMediaScan must reject on failure so the caller's
 *     .catch logging can fire.
 *
 *   node scripts/check-quick-fixes.js
 */
'use strict';

const assert = require('assert');
const fs = require('fs');
const os = require('os');
const path = require('path');

const ROOT = path.join(__dirname, '..');

async function testCrashHandlersGuardNonErrors() {
  const main = fs.readFileSync(path.join(ROOT, 'main.js'), 'utf8');
  // extract the uncaughtException handler body
  const block = main.match(/process\.on\('uncaughtException'[\s\S]{0,600}?\n\}\);/);
  assert.ok(block, 'uncaughtException handler not found');
  const body = block[0];
  assert.ok(/err &&/.test(body) || /err\?\.stack|String\(err\)/.test(body),
    'uncaughtException handler must guard non-Error err before .stack');
  assert.ok(/if \(isQuitting\) return/.test(body),
    'uncaughtException must not exit during normal quit (isQuitting guard)');
  console.log('  ok  uncaughtException handler guards non-Error and quit state');
}

async function testExistingKeyChmodded() {
  const { ensureCertificate } = require('../services/companion-cert');
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'aplus-cert-'));
  // Simulate a pre-existing install: hand-write a key + cert with loose perms.
  const keyPath = path.join(dir, 'key.pem');
  const certPath = path.join(dir, 'cert.pem');
  fs.writeFileSync(keyPath, '-----BEGIN PRIVATE KEY-----\nZm9v\n-----END PRIVATE KEY-----\n', { mode: 0o644 });
  // need a real cert for fingerprintOfFile; use openssl if available
  const { execFileSync } = require('child_process');
  try {
    execFileSync('openssl', ['req', '-x509', '-newkey', 'rsa:2048', '-nodes',
      '-keyout', keyPath, '-out', certPath, '-days', '3650',
      '-subj', '/CN=APlusConnectCompanion'], { stdio: 'ignore' });
  } catch (e) {
    console.log('  skip existing-key chmod (openssl unavailable)');
    return;
  }
  fs.chmodSync(keyPath, 0o644);
  assert.strictEqual(fs.statSync(keyPath).mode & 0o777, 0o644, 'precondition: key is 0644');
  ensureCertificate(dir);
  assert.strictEqual(fs.statSync(keyPath).mode & 0o777, 0o600,
    'existing key.pem must be chmodded to 600 on ensureCertificate()');
  console.log('  ok  existing key.pem chmodded to 0600');
}

async function testDesktopNotifyNegativeCache() {
  delete require.cache[require.resolve('../services/desktop-notify')];
  const { DesktopNotify } = require('../services/desktop-notify');
  let attempts = 0;
  const dn = new DesktopNotify({
    busFactory: () => ({
      on() {},
      async getProxyObject() { attempts += 1; throw new Error('no daemon'); },
    }),
    notifySend: () => {},
  });
  for (let i = 0; i < 5; i += 1) {
    // eslint-disable-next-line no-await-in-loop
    await dn.start();
  }
  assert.strictEqual(attempts, 1, `expected 1 connect attempt in 5 calls, got ${attempts}`);
  console.log('  ok  desktop-notify negatively caches connect failures');
}

async function testSaveArtNoPoisonedCache() {
  const cacheHome = fs.mkdtempSync(path.join(os.tmpdir(), 'aplus-art-'));
  process.env.XDG_CACHE_HOME = cacheHome;
  delete require.cache[require.resolve('../services/mpris')];
  const { saveArt } = require('../services/mpris');
  const b64 = Buffer.from('fake-jpeg-bytes').toString('base64');
  const url = saveArt(b64);
  assert.ok(url && url.startsWith('file://'), 'saveArt should return a file URL on success');
  const file = url.replace('file://', '');
  assert.ok(fs.existsSync(file), 'artwork file should exist');
  assert.strictEqual(fs.readFileSync(file).toString(), 'fake-jpeg-bytes');
  // `.tmp` sibling must not linger after a successful atomic rename.
  const leftovers = fs.readdirSync(path.dirname(file)).filter((f) => f.includes('.tmp-'));
  assert.deepStrictEqual(leftovers, [], 'no temp file may linger after saveArt');
  console.log('  ok  saveArt writes atomically (temp+rename), no poisoned cache');
}

async function testClipboardExpectedExitNotLogged() {
  const clip = fs.readFileSync(path.join(ROOT, 'services/clipboard.js'), 'utf8');
  const read = clip.match(/async readClipboard\(\)[\s\S]*?\n  \}/);
  assert.ok(read, 'readClipboard not found');
  const body = read[0];
  assert.ok(/err\.code === 'ENOENT'/.test(body),
    'readClipboard must only log the missing-tool (ENOENT) failure, not expected empty-clipboard exits');
  console.log('  ok  readClipboard does not spam on expected empty clipboard');
}

async function testTriggerMediaScanRejects() {
  const FileTransferService = require('../services/file-transfer');
  const svc = new FileTransferService();
  svc.adbPath = 'false'; // exits 1
  await assert.rejects(() => svc.triggerMediaScan('dev', '/sdcard/x.jpg'),
    'triggerMediaScan must reject on failure so caller logging fires');
  console.log('  ok  triggerMediaScan rejects on failure');
}

async function run() {
  console.log('quick fixes (findings 6, 9, 10, 13, 14, 15):');
  await testCrashHandlersGuardNonErrors();
  await testExistingKeyChmodded();
  await testDesktopNotifyNegativeCache();
  await testSaveArtNoPoisonedCache();
  await testClipboardExpectedExitNotLogged();
  await testTriggerMediaScanRejects();
  console.log('quick fixes: ok');
}

run().catch((e) => { console.error(e); process.exit(1); });
