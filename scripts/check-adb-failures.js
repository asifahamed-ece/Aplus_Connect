#!/usr/bin/env node
/**
 * Regression checks for adb failure semantics (code-review findings 1, 4, 5).
 *
 * 1. Polling: sustained getDevices() failures must eventually emit
 *    device-disconnected, or a dead adb server leaves the UI showing a
 *    phantom phone forever.
 * 4. getDeviceInfo(): when every probe rejects (phone vanished mid-call),
 *    it must throw rather than fabricate a device at 100% battery.
 * 5. IPC: adb:getDevices / adb:getDeviceInfo must reject on adb failure,
 *    not resolve [] / null which the renderer cannot tell from "no phone".
 *
 * Uses a fake `adb` binary on PATH (or an injected exec stub) so it runs
 * with no phone attached.
 *
 *   node scripts/check-adb-failures.js
 */
'use strict';

const assert = require('assert');
const fs = require('fs');
const os = require('os');
const path = require('path');

const AdbService = require('../services/adb');

function makeService(execImpl) {
  const svc = new AdbService();
  svc.exec = execImpl;
  return svc;
}

async function testGetDeviceInfoThrowsWhenAllProbesReject() {
  const svc = makeService(async () => { throw new Error('device offline'); });
  await assert.rejects(
    () => svc.getDeviceInfo('fake-serial'),
    /device unreachable/,
    'getDeviceInfo must throw when all probes reject, not fabricate a device'
  );
  console.log('  ok  getDeviceInfo throws when all probes reject');
}

async function testGetDeviceInfoThrowsWhenModelAndBatteryReject() {
  const svc = makeService(async (args) => {
    // model probe and battery probe fail; everything else also empty
    throw new Error('device offline');
  });
  await assert.rejects(() => svc.getDeviceInfo('fake-serial'));
  console.log('  ok  getDeviceInfo throws when model and battery probes reject');
}

async function testGetDeviceInfoOkWhenBatteryProbeSucceeds() {
  const svc = makeService(async (args) => {
    const cmd = args.join(' ');
    if (cmd.includes('dumpsys battery')) return 'level: 42\nstatus: 2\ntemperature: 300';
    if (cmd.includes('ro.oplus.market.name')) return '';
    if (cmd.includes('ro.product.model')) return 'Pixel 9';
    return 'x';
  });
  const info = await svc.getDeviceInfo('fake-serial');
  assert.strictEqual(info.battery.level, 42);
  assert.strictEqual(info.model, 'Pixel 9');
  console.log('  ok  getDeviceInfo returns real values when probes succeed');
}

async function testPollingDisconnectsAfterSustainedErrors() {
  const svc = makeService(async () => { throw new Error('adb: daemon died'); });
  svc.connectedDevice = { id: 'fake-serial', model: 'OPPO Device', battery: { level: 100 } };

  let disconnected = null;
  svc.on('device-disconnected', (dev) => { disconnected = dev; });

  svc.startPolling(10);
  // 3 missed polls at 10ms + slack; threshold=3 so allow generous time
  await new Promise((r) => setTimeout(r, 500));
  svc.stopPolling();

  assert.ok(disconnected, 'device-disconnected must fire after sustained getDevices failures');
  assert.strictEqual(disconnected.id, 'fake-serial');
  assert.strictEqual(svc.connectedDevice, null);
  console.log('  ok  polling emits device-disconnected after sustained adb failures');
}

async function testPollingDoesNotDisconnectOnTransientError() {
  // One getDevices() throw, then healthy ticks: must NOT disconnect, and a
  // telemetry event must follow (counter reset by the successful tick).
  let listCalls = 0;
  const svc = new AdbService();
  svc.exec = async (args) => {
    const cmd = args.join(' ');
    if (cmd.includes('devices')) {
      listCalls += 1;
      if (listCalls === 1) throw new Error('transient adb blip');
      return 'List of devices attached\nfake-serial\tdevice model:Pixel product:x device:y';
    }
    if (cmd.includes('dumpsys battery')) return 'level: 42\nstatus: 2\ntemperature: 300';
    if (cmd.includes('ro.oplus.market.name')) return '';
    if (cmd.includes('ro.product.model')) return 'Pixel 9';
    return 'x';
  };
  svc.connectedDevice = { id: 'fake-serial', model: 'OPPO Device' };
  let disconnected = null;
  let telemetry = 0;
  svc.on('device-disconnected', (dev) => { disconnected = dev; });
  svc.on('telemetry-updated', () => { telemetry += 1; });
  svc.on('device-connected', () => { telemetry += 1; });

  svc.startPolling(10);
  await new Promise((r) => setTimeout(r, 150));
  svc.stopPolling();

  assert.strictEqual(disconnected, null, 'a single transient error must not disconnect');
  assert.ok(telemetry >= 1, 'a telemetry/connected event must follow the recovery');
  console.log('  ok  polling survives a transient getDevices error and recovers');
}

async function testPollingDisconnectsOnSustainedInfoFailures() {
  // Device stays listed but every shell probe fails (rebooting phone, wedged
  // transport): ticks must accumulate toward the disconnect threshold.
  const svc = new AdbService();
  svc.exec = async (args) => {
    const cmd = args.join(' ');
    if (cmd.includes('devices')) {
      return 'List of devices attached\nfake-serial\tdevice model:Pixel product:x device:y';
    }
    throw new Error('device offline');
  };
  svc.connectedDevice = { id: 'fake-serial', model: 'OPPO Device' };
  let disconnected = null;
  svc.on('device-disconnected', (dev) => { disconnected = dev; });

  svc.startPolling(10);
  await new Promise((r) => setTimeout(r, 500));
  svc.stopPolling();

  assert.ok(disconnected, 'sustained getDeviceInfo failures must disconnect');
  assert.strictEqual(svc.connectedDevice, null);
  console.log('  ok  polling disconnects on sustained getDeviceInfo failures');
}

async function testIpcHandlersRejectOnAdbFailure() {
  // Read main.js and assert the handlers do not swallow to []/null.
  const main = fs.readFileSync(path.join(__dirname, '..', 'main.js'), 'utf8');

  // Handler must be a bare pass-through (rejection propagates to renderer).
  assert.ok(
    main.includes("ipcMain.handle('adb:getDevices', async () => adb.getDevices())"),
    'adb:getDevices must pass through rejection, not resolve [] on failure'
  );
  assert.ok(
    main.includes("ipcMain.handle('adb:getDeviceInfo', async (_, id) => adb.getDeviceInfo(id))"),
    'adb:getDeviceInfo must pass through rejection, not resolve null on failure'
  );

  // The companion-disconnect restart path must not silently swallow either.
  assert.ok(
    !/\.catch\(\(\) => \{\}\)/.test(main),
    'main.js must not contain a bare .catch(() => {}) swallow around adb restart'
  );
  console.log('  ok  IPC handlers propagate adb failures');
}

async function run() {
  console.log('adb failure semantics:');
  const origErr = console.error;
  console.error = () => {}; // quiet expected logs during intentional failures
  try {
    await testGetDeviceInfoThrowsWhenAllProbesReject();
    await testGetDeviceInfoThrowsWhenModelAndBatteryReject();
    await testGetDeviceInfoOkWhenBatteryProbeSucceeds();
    await testPollingDisconnectsAfterSustainedErrors();
    await testPollingDoesNotDisconnectOnTransientError();
    await testPollingDisconnectsOnSustainedInfoFailures();
    await testIpcHandlersRejectOnAdbFailure();
  } finally {
    console.error = origErr;
  }
  console.log('adb failure semantics: ok');
}

run().catch((e) => { console.error(e); process.exit(1); });
