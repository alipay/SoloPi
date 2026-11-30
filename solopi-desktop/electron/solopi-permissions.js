const { randomUUID } = require('node:crypto');
const { setTimeout: sleep } = require('node:timers/promises');

const DETAILS = {
  adb: ['本机 ADB', '在 SoloPiHarness 设置中连接本机调试，并确认 Android 的调试授权'],
  float: ['悬浮窗', '在 Android 设置中允许 SoloPiHarness 显示悬浮窗'],
  accessibility: ['无障碍服务', '在 Android 无障碍设置中启用 SoloPiHarness 服务'],
};

function permissionError(missing) {
  const items = missing.map(key => ({
    key, label: DETAILS[key]?.[0] || key, action: DETAILS[key]?.[1] || '检查手机端权限后重试',
  }));
  return Object.assign(Error(`SoloPiHarness 权限未就绪：${items.map(item => item.label).join('、')}`), {
    code: 'SOLOPI_PERMISSIONS_REQUIRED', permissionCheck: { root: false, missing: items, attempts: [] },
  });
}

async function ensureSoloPiPermissions({ read, mode, signal, skipPrecheck = false }) {
  signal.throwIfAborted();
  if (mode === 'record' && skipPrecheck) return;
  const required = mode === 'replay' ? ['accessibility', 'adb'] : ['accessibility'];
  const health = await read('harness', { type: 'health' });
  if (health?.success !== true || health.appInitialized !== true
      || required.some(key => typeof health.permissions?.[key] !== 'boolean')) {
    throw permissionError(['无法确认设备状态']);
  }
  const missing = required.filter(key => health.permissions[key] !== true);
  if (missing.length === 0) return;
  if (missing.length !== 1 || missing[0] !== 'adb') throw permissionError(missing);

  // Use the APK's configured local ADB connection. Leave adbd and Android grants
  // under the user's control, including on devices with root access.
  const requestId = randomUUID();
  const accepted = await read('harness', { type: 'adb-connect', requestId });
  if (!accepted.success || accepted.requestId !== requestId) throw permissionError(['adb']);
  const deadline = Date.now() + 15000;
  let receipt = accepted;
  while (receipt.state === 'connecting' && Date.now() < deadline) {
    await sleep(250, undefined, { signal });
    receipt = await read('harness', { type: 'adb-connect-status', requestId });
    if (!receipt.success || receipt.requestId !== requestId) throw permissionError(['adb']);
  }
  if (receipt.state !== 'connected' || receipt.connected !== true || receipt.terminal !== true) throw permissionError(['adb']);
  const confirmed = await read('harness', { type: 'health' });
  if (!confirmed.success || confirmed.permissions?.adb !== true
      || confirmed.permissions?.accessibility !== true) throw permissionError(['adb']);
}

module.exports = { ensureSoloPiPermissions };
