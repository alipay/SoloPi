import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import {createHash} from 'node:crypto';
import {createRequire} from 'node:module';
const require = createRequire(import.meta.url);
const { createSoloPiProvider, validateStatus, PACKAGE, APK } = require('../electron/solopi-provider');
const { createSoloPiRecording } = require('../electron/solopi-recording');
const { createWorkflowExecutionGate } = require('../electron/workflow-execution-gate');

function fixture(t, options = {}) {
 const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'solopi-harness-provider-'));
 t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
 const apk = Buffer.from('synthetic apk');
 fs.writeFileSync(path.join(dir, APK), apk);
 fs.writeFileSync(path.join(dir, 'manifest.json'), JSON.stringify({
  packageName: PACKAGE, file: APK, versionCode: 2,
  sha256: options.badHash ? '0'.repeat(64) : createHash('sha256').update(apk).digest('hex'),
 }));
 let installed = options.installed || false;
 let current = { status: 'idle', data: {} };
 let readFailures = options.readFailures || 0;
 const calls = [], queries = [], pending = new Map();
 const entry = { id: 'recording', serial: 'fixture-phone', targetPackage: 'org.example.target', providerName: 'desktop-fixture' };
 const reply = (requestId, fields) => {
  const payload = Buffer.from(JSON.stringify({ protocolVersion: '1.0', requestId, ok: true, ...fields })).toString('base64');
  return `Broadcast completed: result=-1, data="${JSON.stringify({ protocolVersion: '1.0', transportEncoding: 'base64', payload })}"`;
 };
 const provider = createSoloPiProvider({ resourcesDirectory: () => dir, pause: async () => {}, runAdb: async (args, _, signal) => {
  calls.push(args);
  assert.deepEqual(args.slice(0, 2), ['-s', entry.serial]);
  if (args[2] === 'get-state') return 'device';
  if (args[2] === 'install') { installed = true; return 'Success'; }
  assert.equal(args[2], 'shell');
  if (args[3]?.includes("'pm' 'path'")) return args[3].includes(PACKAGE) && !installed ? '' : 'package:/fixture/app.apk';
  if (args[3]?.includes("'dumpsys' 'package'")) return `versionCode=${options.version ?? 2}`;
  if (entry.preparationShell && args[3] === entry.preparationShell) {
   if (options.preparationError) throw Error('preparation failed');
   if (options.foreignAfterPrep) current.data.sessionId = 'foreign';
   return '';
  }
  assert.deepEqual(args.slice(3, 5), ['am', 'broadcast']);
  assert.equal(args[args.indexOf('-n') + 1], `${PACKAGE}/.cli.CliReceiver`);
  const command = JSON.parse(Buffer.from(args.at(-1), 'base64').toString());
  const { requestId } = command;
  if (command.op === 'health') return reply(requestId, { status: 'alive', data: { package: options.package || PACKAGE, versionCode: 2 } });
  if (command.op === 'cli_status') {
   const sent = pending.get(command.queryRequestId);
   const query_request_id = options.wrongPoll ? 'wrong-request' : command.queryRequestId;
   return reply(requestId, { status: sent.success ? 'completed' : 'failed', ok: sent.success,
    tool: 'execute_solopi_scheme', query_request_id,
    ...(sent.success ? { result: sent } : { error_details: sent }) });
  }
  assert.equal(command.name, 'execute_solopi_scheme');
  const uri = new URL(command.arguments.uri);
  const action = uri.pathname.slice(1), params = Object.fromEntries(uri.searchParams);
  queries.push({ action, params });
  let result = { action, status: 'completed', success: true, data: {} };
  if (action === 'record') {
   if (params.recordMode === 'status' && readFailures-- > 0) throw Error('device disconnected');
   if (params.recordMode === 'normal') {
    current = { status: 'recording', data: { sessionId: params.sessionId, caseName: params.caseName, targetApp: params.targetApp } };
    if (options.disconnectedAfterStart) throw Error('device disconnected after recording began');
   }
   if (params.recordMode === 'stop') {
    assert.equal(params.sessionId, current.data.sessionId);
    current = { status: 'stopped', data: { ...current.data, caseId: 'case-fixture' } };
   }
   result = { ...result, ...current };
  }
  if (params.type === 'health') result.data = { appInitialized: true, permissions: { adb: true, accessibility: options.accessibility !== false } };
  if (params.type === 'status') result.data = { state: 'idle', active: false, terminal: false };
  if (params.type === 'capabilities' && options.holdReplayPreflight) await options.holdReplayPreflight(signal);
  if (params.type === 'case') result.data = { case: { id: 'case-fixture', caseName: current.data.caseName, targetAppPackage: current.data.targetApp,
   steps: [{ id: 'step-1', toolName: 'phone_press_back', arguments: {} }] } };
  pending.set(requestId, result);
  return reply(requestId, { status: 'pending', tool: 'execute_solopi_scheme' });
 } });
 return { provider, entry, calls, queries, dir, setStatus: value => { current = value; } };
}

function assertScoped(calls) {
 assert.ok(calls.every(args => args[0] === '-s' && args[1] === 'fixture-phone'));
 assert.ok(calls.every(args => !['forward', 'tcpip', 'uninstall'].includes(args[2]) && !args.join(' ').includes('force-stop')));
}

test('installs the pinned APK, records and converts an owned session without a control port', async t => {
 const f = fixture(t);
 const recording = createSoloPiRecording({ directory: () => path.join(f.dir, 'desktop'), gate: createWorkflowExecutionGate(), provider: f.provider });
 const session = await recording.start({ serial: f.entry.serial, targetPackage: f.entry.targetPackage, name: 'Fixture' });
 const result = await recording.stop(session.id);
 assert.equal(result.session.finished, true);
 assert.equal(result.testCase.name, 'Fixture');
 assert.equal(result.operationCount, 1);
 assert.equal(JSON.parse(result.testCase.steps[1].inputs.nativeCase).steps[0].toolName, 'phone_press_back');
 assert.deepEqual(f.calls.filter(args => args[2] === 'install').map(args => path.basename(args[4])), [APK]);
 assertScoped(f.calls);
 await recording.stopAll();
});

test('keeps a current installation and refuses a mismatched package or tampered bundled APK', async t => {
 const installed = fixture(t, { installed: true, version: 9 });
 await installed.provider.execute(installed.entry, 'record-start');
 assert.equal(installed.calls.some(args => args[2] === 'install'), false);
 const wrong = fixture(t, { installed: true, package: 'org.other.control' });
 await assert.rejects(wrong.provider.execute(wrong.entry, 'record-start'), /2.0.0/);
 assert.deepEqual(wrong.queries, []);
 const changed = fixture(t, { badHash: true });
 await assert.rejects(changed.provider.execute(changed.entry, 'record-start'), /校验失败/);
 assert.equal(changed.calls.some(args => args[2] === 'install'), false);
});

test('rejects mismatched asynchronous receipts and inconsistent recording flags', async t => {
 const f = fixture(t, { installed: true, wrongPoll: true });
 await assert.rejects(f.provider.execute(f.entry, 'record-start'), /异步回执不匹配/);
 assert.equal(f.queries.some(query => query.params.recordMode === 'normal'), false);
 assert.throws(() => validateStatus({ success: true, kind: 'recording', state: 'recording', active: false }), /协议/);
});

test('keeps foreign recordings and drafts owned by the phone', async t => {
 const f = fixture(t, { installed: true });
 f.setStatus({ status: 'draft', data: { sessionId: 'foreign', caseName: 'other', targetApp: 'org.other.app' } });
 await assert.rejects(f.provider.execute(f.entry, 'record-start'), /未保存草稿/);
 await assert.rejects(f.provider.execute(f.entry, 'record-stop', ['--session-id', 'owned']), /归属/);
 assert.equal(f.queries.some(query => ['normal', 'stop'].includes(query.params.recordMode)), false);
});

test('a disconnected start dispatches once and preserves the session for recovery', async t => {
 const f = fixture(t, { installed: true, disconnectedAfterStart: true });
 await assert.rejects(f.provider.execute(f.entry, 'record-start'), error => {
  assert.equal(error.code, 'SOLOPI_ADB_TRANSPORT');
  assert.equal(error.receipt.phase, 'record-start');
  f.entry.sessionId = error.receipt.sessionId;
  return true;
 });
 const starts = f.queries.filter(query => query.params.recordMode === 'normal');
 assert.equal(starts.length, 1);
 assert.equal(f.entry.sessionId, starts[0].params.sessionId);
 assert.equal((await f.provider.execute(f.entry, 'record-status')).sessionId, f.entry.sessionId);
 assert.equal((await f.provider.execute(f.entry, 'record-stop', ['--session-id', f.entry.sessionId])).state, 'stopped');
});

test('the provider keeps replay cancellation registered through its asynchronous preflight', { timeout: 3000 }, async t => {
 let entered;
 const preflight = new Promise(resolve => { entered = resolve; });
 const f = fixture(t, { installed: true, holdReplayPreflight: signal => new Promise((resolve, reject) => {
  signal.addEventListener('abort', () => reject(signal.reason), { once: true });
  entered();
 }) });
 f.entry.nativeCase = { name: 'Replay fixture', targetPackage: f.entry.targetPackage,
  steps: [{ id: 'step-1', toolName: 'phone_press_back', arguments: {} }] };
 const execution = f.provider.execute(f.entry, 'replay-case');
 const rejected = assert.rejects(execution, { name: 'AbortError' });
 await preflight;
 f.provider.cancelPending(f.entry.id);
 await rejected;
 assert.equal(f.queries.some(query => query.action === 'replay'), false);
});

test('stop retries disconnected reads once recovered, preserves case ID, and leaves the Personal Agent running', async t => {
 const f = fixture(t, { installed: true, readFailures: 2 });
 f.entry.sessionId = 'owned';
 f.setStatus({ status: 'recording', data: { sessionId: 'owned', caseName: f.entry.providerName, targetApp: f.entry.targetPackage } });
 const receipt = await f.provider.execute(f.entry, 'record-stop', ['--session-id', f.entry.sessionId]);
 assert.equal(receipt.state, 'stopped');
 f.entry.caseId = receipt.caseId;
 assert.equal((await f.provider.execute(f.entry, 'case-get')).case.id, 'case-fixture');
 assert.equal((await f.provider.execute(f.entry, 'record-release')).released, true);
 assert.equal(f.queries.filter(query => query.params.recordMode === 'stop').length, 1);
 assert.equal(f.queries.find(query => query.params.type === 'case').params.caseId, 'case-fixture');
 assertScoped(f.calls);
});

test('persistent read loss preserves the owned recording for later recovery', async t => {
 const f = fixture(t, { installed: true, readFailures: 3 });
 await assert.rejects(f.provider.execute(f.entry, 'record-stop', ['--session-id', 'owned']), { code: 'SOLOPI_SERVICE_UNAVAILABLE' });
 assert.equal(f.queries.filter(query => query.params.recordMode === 'stop').length, 0);
});

test('prepared-page recording checks the acknowledged identity after the existing preparation command', async t => {
 for (const options of [{}, { preparationError: true }, { foreignAfterPrep: true }]) {
  const f = fixture(t, { installed: true, ...options });
  f.entry.preparationShell = 'true';
  if (options.preparationError || options.foreignAfterPrep) {
   await assert.rejects(f.provider.execute(f.entry, 'record-start'), error => Boolean(error.receipt?.sessionId));
  } else {
   assert.equal((await f.provider.execute(f.entry, 'record-start')).state, 'recording');
  }
  assert.equal(f.calls.filter(args => args[3] === 'true').length, 1);
  assert.equal(f.queries.filter(query => query.params.recordMode === 'normal').length, 1);
 }
});

test('missing accessibility stops before recording or preparation unless the user selected the explicit override', async t => {
 const f = fixture(t, { installed: true, accessibility: false });
 f.entry.preparationShell = 'true';
 await assert.rejects(f.provider.execute(f.entry, 'record-start'), error => {
  assert.equal(error.notDispatched, true);
  assert.deepEqual(error.permissionCheck.missing.map(item => item.key), ['accessibility']);
  return true;
 });
 assert.equal(f.queries.some(query => query.params.recordMode === 'normal'), false);
 assert.equal(f.calls.some(args => args[3] === 'true'), false);
 f.entry.skipPermissionPrecheck = true;
 assert.equal((await f.provider.execute(f.entry, 'record-start')).state, 'recording');
});

test('record dialog uses changing header device selection and exposes no external CLI configuration',async()=>{
 const ts=require('typescript'),vm=require('node:vm'),effects=[];let tree;const calls=[];
 const exports={},react={useRef:()=>({current:0}),useState:v=>[v,()=>{}],useEffect:fn=>effects.push(fn)};
 const api={ipcRenderer:{invoke:async(channel,value)=>{calls.push({channel,value});return{success:true,sessions:[],id:'owned'};}}};
 const modules = {
   react,
   '../language': { useLanguage: () => ({ t: chinese => chinese }) },
   'react/jsx-runtime': { jsx: (type,props) => ({type,props}), jsxs: (type,props) => ({type,props}) },
   'lucide-react': {},
   './RecordingTargetFields': { default: () => null },
 };
 vm.runInNewContext(ts.transpileModule(fs.readFileSync(new URL('../src/components/SoloPiImport.tsx',import.meta.url),'utf8'),{compilerOptions:{jsx:ts.JsxEmit.ReactJSX,module:ts.ModuleKind.CommonJS,target:ts.ScriptTarget.ES2020}}).outputText,{exports,require:name=>modules[name]});
 const render=(serial,pkg)=>exports.default({api,mode:'record',phoneSerial:serial,phonePackage:pkg,onImport(){},onClose(){}});
 function find(node,predicate){if(!node)return null;if(Array.isArray(node)){for(const child of node){const hit=find(child,predicate);if(hit)return hit;}return null;}if(typeof node!=='object')return null;return predicate(node)?node:find(node.props?.children,predicate);}
 tree=render('','org.example.app');assert.equal(find(tree,n=>n.type==='button'&&JSON.stringify(n.props.children).includes('开始录制')).props.disabled,true);
 tree=render('phone-new','org.example.new');const serialized=JSON.stringify(tree);assert.equal(serialized.includes('SoloPi CLI 配置'),false);assert.equal(serialized.includes('Python'),false);
 find(tree,n=>n.type==='button'&&JSON.stringify(n.props.children).includes('开始录制')).props.onClick();await new Promise(setImmediate);
 const start=calls.find(c=>c.channel==='solopi:record-start');assert.equal(start.value.serial,'phone-new');assert.equal(start.value.targetPackage,'org.example.new');assert.equal(calls.some(c=>c.channel==='solopi:configure'),false);
});

test('Mac, Linux and source export ship the pinned SoloPiHarness APK', async t => {
 const { verifySoloPiRuntime } = await import('../scripts/verify-solopi-runtime.mjs');
 const { linuxBuildConfig } = await import('../scripts/linux-build-config.mjs');
 const { isPublicSourceFile, checkPublicFile } = await import('../scripts/export-public-source.mjs');
 const root = path.resolve(import.meta.dirname, '..'), resources = path.join(root, 'resources/solopi-recording');
 const bundle = `resources/solopi-recording/${APK}`;
 assert.equal(verifySoloPiRuntime(resources).version, '2.0.0');
 for (const config of [require('../package.json').build, linuxBuildConfig(root)]) {
  assert.ok(config.extraResources.some(entry => entry.from === 'resources/solopi-recording' && entry.to === 'solopi-recording'));
 }
 assert.equal(isPublicSourceFile(bundle), true);
 assert.equal(isPublicSourceFile('resources/solopi-recording/SoloPi.apk'), false);
 checkPublicFile(bundle, fs.readFileSync(path.join(root, bundle)));
 assert.throws(() => checkPublicFile(bundle, Buffer.from('tampered')), /checksum/);
 const directory = fs.mkdtempSync(path.join(os.tmpdir(), 'solopi-package-'));
 t.after(() => fs.rmSync(directory, { recursive: true, force: true }));
 fs.cpSync(resources, directory, { recursive: true });
 fs.appendFileSync(path.join(directory, APK), 'corruption');
 assert.throws(() => verifySoloPiRuntime(directory), /checksum/);
});

test('recording uses the same Desktop runAdb boundary and settings resolver without its own binary fallback',async()=>{
 const vm=require('node:vm');
 const main=fs.readFileSync(new URL('../electron/main.js',import.meta.url),'utf8');
 assert.match(main,/createSoloPiProvider\(\{\s*runAdb: \(\.\.\.args\) => runAdb\(\.\.\.args\)/);
 const providerSource=fs.readFileSync(new URL('../electron/solopi-provider.js',import.meta.url),'utf8');
 assert.doesNotMatch(providerSource,/runManagedCommand|getAdbPath|process\.env|child_process/);
 const resolver=main.slice(main.indexOf('function getAdbPath()'),main.indexOf('\nfunction getFfmpegPath()'));
 const shared=main.slice(main.indexOf('async function runAdb('),main.indexOf('\nasync function runAdbBuffer('));
 let configured='/settings/custom adb',local='/local/adb';const calls=[];
 const context={resolveMediaRuntime:()=>({adb:'/bundled/adb'}),process:{env:{},resourcesPath:'/resources'},app:{isPackaged:true},readEnvironmentConfig:()=>({adbPath:configured}),findExecutableOnPath:()=>local,path,os,fs,
 runCommand:async(command,args,timeout,signal)=>{calls.push({command,args,timeout,signal});return{stdout:'device'};}};
 vm.createContext(context);vm.runInContext(resolver+'\n'+shared,context);
 const signal=new AbortController().signal;
 assert.equal(await context.runAdb(['-s','phone','get-state'],15000,signal),'device');assert.equal(calls[0].command,configured);assert.equal(calls[0].signal,signal);
 configured='';await context.runAdb(['devices'],5000);assert.equal(calls[1].command,local);
 configured='/settings/missing-adb';const original=Object.assign(Error('device unauthorized'),{stderr:'adb: device unauthorized',exitCode:1});context.runCommand=async command=>{assert.equal(command,configured);throw original;};
 await assert.rejects(context.runAdb(['devices']),error=>error===original);
});

test('recording preserves shared ADB diagnostics and never treats device errors as a missing app',async()=>{
 const error=Object.assign(Error('ADB device unauthorized'),{exitCode:1,stderr:'adb: device unauthorized',stdout:''});const calls=[];
 const provider=createSoloPiProvider({resourcesDirectory:()=>'/unused',runAdb:async args=>{calls.push(args);if(args[2]==='get-state')return'device';throw error;}});
 await assert.rejects(provider.execute({serial:'phone'},'record-start'),value=>value===error&&value.notDispatched===true);
 assert.equal(calls.length,2);
});
