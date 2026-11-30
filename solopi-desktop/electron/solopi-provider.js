const fs = require('node:fs/promises');
const path = require('node:path');
const { createHash, randomUUID } = require('node:crypto');
const { PACKAGE, createHarnessTransport } = require('./solopi-harness-transport');
const { ensureSoloPiPermissions } = require('./solopi-permissions');
const { executeNativeReplay } = require('./solopi-native-replay');

const APK = 'SoloPiHarness.apk';
const STATES = new Set(['idle', 'starting', 'recording', 'stopping', 'stopped', 'failed']);
const ACTIVE = new Set(['starting', 'recording', 'stopping']);
const HARNESS_READS = new Set(['health', 'capabilities', 'status', 'adb-connect-status',
  'case', 'case-import-status', 'case-delete-status']);
const shellQuote = value => `'${String(value).replaceAll("'", "'\\''")}'`;

function validateStatus(result) {
  if (result?.success !== true) {
    throw Object.assign(Error(result?.error || '手机录制组件未就绪'), {
      receipt: result, code: result?.errorCode || 'SOLOPI_NOT_READY',
    });
  }
  if (result.kind !== 'recording' || !STATES.has(result.state)
      || result.active !== ACTIVE.has(result.state) || result.recording !== (result.state === 'recording')
      || (result.state !== 'idle' && ![result.sessionId, result.caseName, result.targetPackage]
        .every(value => typeof value === 'string' && value.length > 0))) {
    throw Error('手机录制状态协议不匹配');
  }
  return result;
}

function requireSuccess(result) {
  if (result?.success !== true) throw Object.assign(Error(result?.error || 'SoloPiHarness 操作失败'), { receipt: result });
  return result;
}

function createSoloPiProvider({
  runAdb, runAdbBuffer, resourcesDirectory, now = Date.now,
  pause = ms => new Promise(resolve => setTimeout(resolve, ms)),
}) {
  const controllers = new Map();
  const finishes = new Set();
  let closing = false;

  async function command(serial, args, signal, timeout = 15000) {
    return String(await runAdb(['-s', serial, ...args], timeout, signal)).trim();
  }

  const shell = (serial, args, signal) => command(serial, ['shell', args.map(shellQuote).join(' ')], signal);

  async function prepare(serial, signal) {
    if (await command(serial, ['get-state'], signal) !== 'device') throw Error('所选手机不在线');
    let installed;
    try {
      installed = await shell(serial, ['pm', 'path', PACKAGE], signal);
    } catch (error) {
      // pm path exits 1 without a message for an absent package.
      if (error.exitCode !== 1 || String(error.stdout || '').trim() || String(error.stderr || '').trim() || signal.aborted) throw error;
      installed = '';
    }
    const root = resourcesDirectory();
    let manifest;
    try { manifest = JSON.parse(await fs.readFile(path.join(root, 'manifest.json'), 'utf8')); }
    catch { throw Object.assign(Error('Desktop 内置 SoloPiHarness 不完整'), { code: 'SOLOPI_BUNDLE_MISSING' }); }
    if (manifest.packageName !== PACKAGE || manifest.file !== APK
        || !Number.isSafeInteger(manifest.versionCode) || manifest.versionCode < 2
        || !/^[a-f0-9]{64}$/.test(manifest.sha256)) throw Error('内置 SoloPiHarness 清单无效');
    if (installed.startsWith('package:')) {
      const info = await shell(serial, ['dumpsys', 'package', PACKAGE], signal);
      const versionCode = Number(info.match(/\bversionCode=(\d+)/)?.[1] || 0);
      if (versionCode >= manifest.versionCode) return;
    }
    const apk = path.join(root, APK);
    if (createHash('sha256').update(await fs.readFile(apk)).digest('hex') !== manifest.sha256) {
      throw Error('内置 SoloPiHarness 校验失败，安装已停止');
    }
    try {
      const result = await command(serial, ['install', '-r', apk], signal, 120000);
      if (!/^Success$/m.test(result)) throw Error('设备未确认安装成功');
    } catch (error) {
      if (/INSTALL_FAILED_UPDATE_INCOMPATIBLE/.test(`${error.message}\n${error.stderr || ''}`)) {
        throw Object.assign(Error('现有 SoloPiHarness 的签名与内置正式版不同，请在设备上保留数据并处理安装冲突'), {
          code: 'SOLOPI_SIGNATURE_CONFLICT',
        });
      }
      throw error;
    }
  }

  async function execute(entry, operation, args = []) {
    if (closing) throw Error('录制组件正在关闭');
    if (!/^[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}$/.test(entry.serial || '')) throw Error('手机序列号无效');
    const controller = new AbortController();
    controllers.set(controller, entry.id);
    const { signal } = controller;
    let finish;
    const finished = new Promise(resolve => { finish = resolve; });
    finishes.add(finished);
    let dispatched = false;
    try {
      const transport = createHarnessTransport({
        command: (words, requestSignal, timeout) => command(entry.serial, words, requestSignal, timeout),
        commandBuffer: (words, requestSignal, timeout) => runAdbBuffer(['-s', entry.serial, ...words], timeout, requestSignal),
      });
      const starting = operation === 'record-start' || operation === 'replay-case';
      if (starting) {
        await prepare(entry.serial, signal);
        if (!(await shell(entry.serial, ['pm', 'path', entry.targetPackage], signal)).startsWith('package:')) {
          throw Error('所选手机未安装本次目标应用');
        }
      }
      await transport.requireIdentity(signal);
      async function read(action, params, requestSignal = signal) {
        const readOnly = (action === 'record' && params.recordMode === 'status')
          || (action === 'harness' && HARNESS_READS.has(params.type));
        if (!readOnly) return transport.workflow(action, params, requestSignal);
        let lastError;
        for (let attempt = 0; attempt < 3; attempt++) {
          try { return await transport.workflow(action, params, requestSignal); }
          catch (error) {
            // Reissue only a disconnected read. A mutation may have reached the app.
            if (requestSignal.aborted || error.code !== 'SOLOPI_ADB_TRANSPORT') throw error;
            lastError = error;
          }
          if (attempt < 2) await pause(250);
        }
        throw Object.assign(Error('无法读取 SoloPiHarness 状态，已保留录制记录'), {
          code: 'SOLOPI_SERVICE_UNAVAILABLE', cause: lastError,
        });
      }
      const status = async () => validateStatus(await read('record', { recordMode: 'status' }));
      if (operation === 'record-status') return status();
      const matches = value => value.sessionId === entry.sessionId
        && value.caseName === entry.providerName && value.targetPackage === entry.targetPackage;

      if (operation === 'record-start') {
        const before = await status();
        if (before.active) throw Error('手机已有录制会话或未保存草稿');
        await ensureSoloPiPermissions({ read, signal, mode: 'record', skipPrecheck: entry.skipPermissionPrecheck === true });
        const sessionId = randomUUID();
        try {
          dispatched = true;
          const result = validateStatus(await transport.workflow('record', {
            recordMode: 'normal', targetApp: entry.targetPackage, caseName: entry.providerName, sessionId,
          }, signal));
          if (result.sessionId !== sessionId || result.state !== 'recording'
              || result.caseName !== entry.providerName || result.targetPackage !== entry.targetPackage) {
            throw Error('SoloPiHarness 录制启动回执不匹配');
          }
          if (entry.preparationShell) {
            await command(entry.serial, ['shell', entry.preparationShell], signal, 30000);
            const verified = await status();
            if (verified.sessionId !== sessionId || verified.state !== 'recording'
                || verified.caseName !== entry.providerName || verified.targetPackage !== entry.targetPackage) {
              throw Error('前置命令后录制会话已变化');
            }
          }
          return result;
        } catch (error) {
          error.receipt = { ...error.receipt, sessionId, phase: 'record-start' };
          throw error;
        }
      }
      if (operation === 'record-stop') {
        const sessionId = args[args.indexOf('--session-id') + 1];
        const before = await status();
        if (!sessionId || before.sessionId !== sessionId
            || before.caseName !== entry.providerName || before.targetPackage !== entry.targetPackage) {
          throw Error('录制会话归属已变化');
        }
        if (before.state === 'stopped') return before;
        const result = validateStatus(await transport.workflow('record', { recordMode: 'stop', sessionId }, signal, { timeout: 30000 }));
        if (result.sessionId !== sessionId || result.state !== 'stopped'
            || result.caseName !== entry.providerName || result.targetPackage !== entry.targetPackage
            || typeof result.caseId !== 'string' || !result.caseId) throw Error('手机未确认停止并保存此用例');
        return result;
      }
      if (operation === 'record-release') {
        const before = await status();
        if (!matches(before)) return { success: true, released: false, reason: 'session-changed' };
        if (before.active) throw Error('录制尚未停止');
        // SoloPiHarness is also the user's personal agent. Releasing a finished
        // recorder is local bookkeeping and must not terminate the Android app.
        return { success: true, released: true };
      }
      if (operation === 'case-get') {
        const result = requireSuccess(await read('harness', {
          type: 'case', caseName: entry.providerName, ...(entry.caseId ? { caseId: entry.caseId } : {}),
        }));
        const { case: saved } = result;
        if (!saved || !Array.isArray(saved.steps) || !saved.steps.length
            || (entry.caseId && saved.id !== entry.caseId)) throw Error('手机未返回完整的录制用例');
        return result;
      }
      if (operation === 'replay-case') {
        if ((await status()).active) throw Error('手机已有录制会话或未保存草稿');
        await ensureSoloPiPermissions({ read, mode: 'replay', signal });
        return await executeNativeReplay({
          entry, read, signal, now, pause,
          invoke: async (action, params, requestSignal = signal) => {
            const result = await transport.workflow(action, params, requestSignal, { wait: action !== 'replay' });
            return result.accepted ? result : requireSuccess(result);
          },
          stageCase: transport.stageCase,
          shell: (words, requestSignal = signal) => shell(entry.serial, words, requestSignal),
        });
      }
      throw Error('不支持的内置录制操作');
    } catch (error) {
      if (operation === 'record-start' && !dispatched) error.notDispatched = true;
      throw error;
    } finally {
      controllers.delete(controller);
      finishes.delete(finished);
      finish();
    }
  }

  return {
    execute,
    packageName: PACKAGE,
    cancelPending(entryId) {
      for (const [controller, id] of controllers) {
        if (entryId === undefined || id === entryId) controller.abort();
      }
    },
    async close() {
      closing = true;
      for (const controller of controllers.keys()) controller.abort();
      let timer;
      await Promise.race([
        Promise.allSettled([...finishes]), new Promise(resolve => { timer = setTimeout(resolve, 2500); }),
      ]);
      clearTimeout(timer);
    },
  };
}

module.exports = { createSoloPiProvider, validateStatus, PACKAGE, APK };
