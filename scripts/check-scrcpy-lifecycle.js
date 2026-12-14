#!/usr/bin/env node
/**
 * Regression checks for scrcpy findings 11 and 12.
 *
 * 11. A stale child 'close' (from a previous session) must not clear the new
 *     session's process/isRunning state or emit a spurious 'stopped'.
 * 12. stop() must return a promise/event the quit path can await, and the
 *     SIGKILL escalation must target the captured process even after
 *     this.process is nulled.
 *
 * Uses a fake scrcpy binary so it runs with no phone attached.
 *
 *   node scripts/check-scrcpy-lifecycle.js
 */
'use strict';

const assert = require('assert');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { spawn } = require('child_process');

function fakeScrcpyScript(behavior) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'aplus-scrcpy-'));
  const bin = path.join(dir, 'scrcpy-fake');
  // behavior: 'sleep' ignores nothing (exits on SIGTERM by default);
  //         'ignore-term' traps SIGTERM and only dies on SIGKILL.
  const body = behavior === 'ignore-term'
    ? "#!/bin/sh\ntrap '' TERM\nwhile true; do sleep 1; done\n"
    : "#!/bin/sh\nsleep 30\n";
  fs.writeFileSync(bin, body, { mode: 0o755 });
  return bin;
}

async function testStaleCloseDoesNotClobberNewSession() {
  const ScrcpyService = require('../services/scrcpy');
  // Session 1 ignores SIGTERM, so its 'close' is still pending when session 2
  // starts — exactly the race finding 11 describes.
  const svc = new ScrcpyService(fakeScrcpyScript('ignore-term'), 'true');
  let stoppedCount = 0;
  svc.on('stopped', () => { stoppedCount += 1; });

  const r1 = svc.start('dev-1');
  assert.strictEqual(r1.success, true);
  const firstProc = svc.process;
  assert.ok(firstProc, 'first process spawned');

  // Fire stop() without awaiting, then immediately start session 2.
  const stopPromise = svc.stop();
  assert.ok(stopPromise && typeof stopPromise.then === 'function', 'stop() must be awaitable');

  const r2 = svc.start('dev-2');
  assert.strictEqual(r2.success, true, 'restart must succeed');
  const secondProc = svc.process;
  assert.ok(secondProc && secondProc !== firstProc, 'second process spawned');
  assert.strictEqual(svc.isRunning, true);

  const stoppedBefore = stoppedCount;
  // The old child only dies at the 2.5s SIGKILL escalation; wait past it so
  // its stale 'close' definitely fires while session 2 is current.
  await new Promise((r) => setTimeout(r, 3200));

  assert.strictEqual(svc.process, secondProc, 'stale close must not null the new process');
  assert.strictEqual(svc.isRunning, true, 'stale close must not mark service not-running');
  assert.strictEqual(svc.deviceId, 'dev-2', 'stale close must not clear the new deviceId');
  assert.strictEqual(stoppedCount, stoppedBefore, 'stale close must not emit spurious stopped');

  await stopPromise;
  // Clean up: kill the second session's child for real.
  try { secondProc.kill('SIGKILL'); } catch {}
  console.log('  ok  stale close does not clobber the new session');
}

async function testStopAwaitsAndEscalates() {
  const ScrcpyService = require('../services/scrcpy');
  const svc = new ScrcpyService(fakeScrcpyScript('ignore-term'), 'true');
  const r = svc.start('dev-1');
  assert.strictEqual(r.success, true);
  const proc = svc.process;

  let exited = false;
  proc.on('close', () => { exited = true; });

  const result = svc.stop();
  // stop() offers an awaitable surface for the quit path (finding 12).
  assert.ok(result && typeof result.then === 'function', 'stop() must return a promise');
  await result;
  // After the awaited stop resolves, the child must actually be gone
  // (SIGTERM ignored -> SIGKILL escalation fired within a bounded time).
  assert.strictEqual(exited, true, 'SIGKILL escalation must kill a SIGTERM-ignoring child');
  assert.strictEqual(svc.process, null);
  console.log('  ok  stop() is awaitable and SIGKILL escalation lands');
}

async function run() {
  console.log('scrcpy lifecycle (findings 11, 12):');
  await testStaleCloseDoesNotClobberNewSession();
  await testStopAwaitsAndEscalates();
  console.log('scrcpy lifecycle: ok');
}

run().catch((e) => { console.error(e); process.exit(1); });
