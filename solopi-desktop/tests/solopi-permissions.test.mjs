import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
const require = createRequire(import.meta.url);
const { ensureSoloPiPermissions } = require('../electron/solopi-permissions');

function fixture({ accessibility = true, adb = true, repair = true, wrongReceipt = false, initialized = true } = {}) {
 const calls = [], controller = new AbortController();
 return {
  calls, controller,
  run: (mode, skipPrecheck = false) => ensureSoloPiPermissions({ mode, skipPrecheck, signal: controller.signal, read: async (action, params) => {
   assert.equal(action, 'harness');
   calls.push(params.type);
   if (params.type === 'health') return { success: true, appInitialized: initialized, permissions: { accessibility, adb } };
   adb = repair;
   return { success: true, requestId: wrongReceipt ? 'other' : params.requestId, state: 'connected', connected: true, terminal: true };
  } }),
 };
}

test('recording requires accessibility while replay requires local ADB as well', async () => {
 const recording = fixture({ adb: false });
 await recording.run('record');
 assert.deepEqual(recording.calls, ['health']);
 const replay = fixture({ adb: false });
 await replay.run('replay');
 assert.deepEqual(replay.calls, ['health', 'adb-connect', 'health']);
});

test('only a matching local ADB receipt and fresh health can make replay ready', async () => {
 for (const options of [{ adb: false, repair: false }, { adb: false, wrongReceipt: true }]) {
  const f = fixture(options);
  await assert.rejects(f.run('replay'), error => error.permissionCheck.missing[0].key === 'adb');
 }
});

test('reports missing permission without opening a connection or changing Android settings', async () => {
 const f = fixture({ accessibility: false, adb: false });
 await assert.rejects(f.run('replay'), error => {
  assert.equal(error.code, 'SOLOPI_PERMISSIONS_REQUIRED');
  assert.deepEqual(error.permissionCheck.missing.map(item => item.key), ['accessibility', 'adb']);
  return true;
 });
 assert.deepEqual(f.calls, ['health']);
});

test('invalid health and cancellation prevent permission mutations', async () => {
 const f = fixture({ initialized: false });
 await assert.rejects(f.run('record'), { code: 'SOLOPI_PERMISSIONS_REQUIRED' });
 const cancelled = fixture();
 cancelled.controller.abort();
 await assert.rejects(cancelled.run('record'));
 assert.deepEqual(cancelled.calls, []);
});

test('the explicit recording override only skips its host precheck', async () => {
 const f = fixture({ accessibility: false });
 await f.run('record', true);
 assert.deepEqual(f.calls, []);
 await assert.rejects(f.run('replay', true), { code: 'SOLOPI_PERMISSIONS_REQUIRED' });
});
