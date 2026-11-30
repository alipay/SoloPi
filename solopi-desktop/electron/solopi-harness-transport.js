const { createHash, randomUUID } = require('node:crypto');
const { setTimeout: sleep } = require('node:timers/promises');

const PACKAGE = 'com.alipay.pi';
const WORKFLOW_TOOL = 'execute_solopi_scheme';
const MAX_ARTIFACT_BYTES = 8 * 1024 * 1024;
const WORKFLOWS = new Set(['harness', 'record', 'replay']);
const REPLY = /^Broadcast completed: result=-?\d+, data="(\{[^\\\r\n]+\})"(?:, extras:.*)?$/m;
const STAGE_ID = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/;

function parseReply(output, requestId) {
  try {
    const line = String(output).match(REPLY)?.[1];
    if (!line || line.length > MAX_ARTIFACT_BYTES) throw Error();
    const wire = JSON.parse(line);
    if (wire.protocolVersion !== '1.0' || wire.transportEncoding !== 'base64'
        || typeof wire.payload !== 'string') throw Error();
    const bytes = Buffer.from(wire.payload, 'base64');
    if (bytes.toString('base64') !== wire.payload) throw Error();
    const data = JSON.parse(bytes.toString('utf8'));
    // Code security: responses must belong to this broadcast before we use any device state.
    if (data.protocolVersion !== '1.0' || data.requestId !== requestId
        || typeof data.ok !== 'boolean' || !['alive', 'pending', 'completed', 'failed'].includes(data.status)) throw Error();
    return data;
  } catch {
    throw Error('SoloPiHarness ADB 回执格式或请求标识不匹配');
  }
}

function createHarnessTransport({ command, commandBuffer }) {
  async function broadcast(payload, signal, timeout) {
    signal?.throwIfAborted();
    const requestId = `desktop-${randomUUID()}`;
    const data = Buffer.from(JSON.stringify({ ...payload, protocolVersion: '1.0', requestId }));
    if (data.length > 256 * 1024) throw Error('SoloPiHarness ADB 请求超出大小限制');
    // Code security: use argv with a fixed component. JSON only travels as Base64.
    const args = ['--user', '0', '-n', `${PACKAGE}/.cli.CliReceiver`, '-a', `${PACKAGE}.CLI`,
      '--es', 'command_b64', data.toString('base64')];
    let output;
    try {
      output = await command(['shell', 'am', 'broadcast', '--receiver-foreground',
        '--receiver-include-background', '--allow-background-activity-starts', ...args], signal, timeout);
    } catch (error) {
      signal?.throwIfAborted();
      // Older Activity Manager versions reject these flags before dispatch.
      if (!/Unknown option/i.test(`${error.stdout || ''}\n${error.stderr || ''}`)) {
        throw Object.assign(Error('SoloPiHarness ADB 调用中断，操作结果待核对'), { code: 'SOLOPI_ADB_TRANSPORT' });
      }
      try { output = await command(['shell', 'am', 'broadcast', ...args], signal, timeout); }
      catch {
        signal?.throwIfAborted();
        throw Object.assign(Error('SoloPiHarness ADB 调用中断，操作结果待核对'), { code: 'SOLOPI_ADB_TRANSPORT' });
      }
    }
    return parseReply(output, requestId);
  }

  async function operation(payload, signal, { wait = true, timeout = 15000 } = {}) {
    const deadline = Date.now() + timeout;
    let response = await broadcast(payload, signal, timeout);
    const operationId = response.requestId;
    if (response.status === 'pending' && (!response.ok
        || (response.operation || response.tool) !== (payload.name || payload.op))) {
      throw Error('SoloPiHarness 待处理回执不匹配');
    }
    while (wait && response.status === 'pending') {
      const remaining = deadline - Date.now();
      if (remaining <= 0) throw Error('等待 SoloPiHarness 操作回执超时');
      response = await broadcast({ op: 'cli_status', queryRequestId: operationId }, signal, remaining);
      if (response.query_request_id !== operationId) throw Error('SoloPiHarness 异步回执不匹配');
      if (response.tool !== (payload.name || payload.op)) throw Error('SoloPiHarness 操作回执不匹配');
      if (response.status === 'pending') await sleep(100, undefined, { signal });
    }
    return response;
  }

  async function workflow(action, params, signal, options) {
    if (!WORKFLOWS.has(action)) throw Error('SoloPiHarness 工作流不受支持');
    const uri = `solopi://startaction/${action}?${new URLSearchParams(params)}`;
    if (Buffer.byteLength(uri) > 64 * 1024) throw Error('SoloPiHarness 工作流参数超出大小限制');
    const response = await operation({ op: 'tool_call', name: WORKFLOW_TOOL, arguments: { uri } }, signal, options);
    if (options?.wait === false && response.ok && response.status === 'pending' && response.tool === WORKFLOW_TOOL) {
      return { accepted: true };
    }
    let value = response.ok ? response.result : response.error_details;
    if (value?.externalized === true) {
      const id = response.query_request_id || response.requestId;
      const artifact = value.artifact;
      // Code security: only the named artifact of this command can be opened.
      const relativePath = `harness_exports/artifacts/${id}.json`;
      if (!/^desktop-[0-9a-f-]{36}$/.test(id) || artifact?.relative_path !== relativePath
          || !Number.isSafeInteger(artifact.byte_size) || artifact.byte_size < 1 || artifact.byte_size > MAX_ARTIFACT_BYTES
          || typeof artifact.sha256 !== 'string' || !/^[a-f0-9]{64}$/.test(artifact.sha256)) {
        throw Error('SoloPiHarness 证据元数据无效');
      }
      const bytes = await commandBuffer(['exec-out', 'content', 'read', '--uri', `content://${PACKAGE}.evidence/${relativePath}`], signal, 30000);
      if (!Buffer.isBuffer(bytes) || bytes.length !== artifact.byte_size
          || createHash('sha256').update(bytes).digest('hex') !== artifact.sha256) throw Error('SoloPiHarness 证据校验失败');
      value = JSON.parse(bytes.toString('utf8'));
    }
    if (value?.action !== action || value.success !== response.ok || typeof value.status !== 'string'
        || !value.data || typeof value.data !== 'object' || Array.isArray(value.data)) {
      throw Error('SoloPiHarness 工作流回执无效');
    }
    const data = { status: value.status, ...value.data, success: response.ok };
    if (!response.ok) {
      return { ...data, errorCode: value.errorCode || 'SOLOPI_WORKFLOW_FAILED', error: value.message || '手机工作流失败' };
    }
    if (action === 'record') {
      const state = value.status === 'draft' ? 'stopping' : value.status;
      return { ...data, state, kind: 'recording', targetPackage: data.targetApp,
        active: state === 'recording' || state === 'stopping', recording: state === 'recording' };
    }
    return data;
  }

  async function requireIdentity(signal) {
    const health = await operation({ op: 'health' }, signal);
    if (!health.ok || health.status !== 'alive' || health.data?.package !== PACKAGE
        || !Number.isSafeInteger(health.data.versionCode) || health.data.versionCode < 2) {
      throw Error('请在所选手机安装 SoloPiHarness 2.0.0 或兼容版本');
    }
  }

  async function stageCase(document, signal) {
    const bytes = Buffer.from(JSON.stringify(document));
    if (!bytes.length || bytes.length > 2 * 1024 * 1024) throw Error('回放用例超过 2 MiB');
    const sha256 = createHash('sha256').update(bytes).digest('hex');
    const stage = async (action, fields, operationSignal) => {
      const response = await operation({ op: 'stage_harness_import', action, ...fields }, operationSignal);
      if (!response.ok || !response.result || typeof response.result !== 'object') throw Error('手机用例暂存失败');
      return response.result;
    };
    const upload = await stage('begin', { uploadId: randomUUID(), sizeBytes: bytes.length, sha256 }, signal);
    const { stageId } = upload;
    if (typeof stageId !== 'string' || !STAGE_ID.test(stageId)) throw Error('手机用例暂存标识无效');
    try {
      if (upload.offset !== 0 || upload.sizeBytes !== bytes.length) throw Error('手机用例暂存回执不匹配');
      const chunkSize = 48 * 1024;
      for (let offset = 0; offset < bytes.length; offset += chunkSize) {
        const data = bytes.subarray(offset, offset + chunkSize);
        const receipt = await stage('append', { stageId, offset, data: data.toString('base64') }, signal);
        if (receipt.stageId !== stageId || receipt.offset !== offset + data.length) throw Error('手机用例分片回执不匹配');
      }
      const receipt = await stage('commit', { stageId }, signal);
      // Code security: the only removable path is the exact file for this upload.
      const expected = `/storage/emulated/0/Android/data/${PACKAGE}/files/harness-import/staged-${stageId}.json`;
      if (receipt.stageId !== stageId || receipt.path !== expected
          || receipt.sha256 !== sha256 || receipt.sizeBytes !== bytes.length) throw Error('手机用例暂存文件不匹配');
      return expected;
    } catch (error) {
      await stage('abort', { stageId }, AbortSignal.timeout(2500)).catch(() => {});
      throw error;
    }
  }

  return { workflow, requireIdentity, stageCase };
}

module.exports = { PACKAGE, createHarnessTransport };
