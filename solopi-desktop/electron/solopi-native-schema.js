// Official SoloPi v1.0.2 / 3b8c146ab80b0325aece65b8ef417136c251869c.
const ACTION_CODES = Object.freeze({
  "click": "CLICK",
  "longClick": "LONG_CLICK",
  "input": "INPUT",
  "multiClick": "MULTI_CLICK",
  "clickIfExists": "CLICK_IF_EXISTS",
  "clickQuick": "CLICK_QUICK",
  "clickAndInput": "CLICK_AND_INPUT",
  "inputSearch": "INPUT_SEARCH",
  "scrollToBottom": "SCROLL_TO_BOTTOM",
  "scrollToTop": "SCROLL_TO_TOP",
  "scrollToRight": "SCROLL_TO_RIGHT",
  "scrollToLeft": "SCROLL_TO_LEFT",
  "gesture": "GESTURE",
  "assert": "ASSERT",
  "sleepUntil": "SLEEP_UNTIL",
  "back": "BACK",
  "reload": "RELOAD",
  "handleAlert": "HANDLE_ALERT",
  "jumpToPage": "JUMP_TO_PAGE",
  "changeMode": "CHANGE_MODE",
  "generateQrCode": "GENERATE_QR_CODE",
  "generateBarCode": "GENERATE_BAR_CODE",
  "globalScrollToBottom": "GLOBAL_SCROLL_TO_BOTTOM",
  "globalScrollToTop": "GLOBAL_SCROLL_TO_TOP",
  "globalScrollToRight": "GLOBAL_SCROLL_TO_RIGHT",
  "globalScrollToLeft": "GLOBAL_SCROLL_TO_LEFT",
  "keyboardInput": "KEYBOARD_INPUT",
  "inputGlobal": "INPUT_GLOBAL",
  "globalPinchOut": "GLOBAL_PINCH_OUT",
  "globalPinchIn": "GLOBAL_PINCH_IN",
  "globalGesture": "GLOBAL_GESTURE",
  "goToIndex": "GOTO_INDEX",
  "clearData": "CLEAR_DATA",
  "assertToast": "ASSERT_TOAST",
  "killProcess": "KILL_PROCESS",
  "sleep": "SLEEP",
  "screenshot": "SCREENSHOT",
  "home": "HOME",
  "notification": "NOTIFICATION",
  "recentTask": "RECENT_TASK",
  "deviceInfo": "DEVICE_INFO",
  "executeShell": "EXECUTE_SHELL",
  "letNode": "LET_NODE",
  "let": "LET",
  "load": "LOAD_PARAM",
  "checkNode": "CHECK_NODE",
  "check": "CHECK"
});
const NODE_ACTIONS = new Set(["ASSERT", "CHECK_NODE", "CLICK", "CLICK_AND_INPUT", "CLICK_IF_EXISTS", "CLICK_QUICK", "GESTURE", "INPUT", "INPUT_SEARCH", "LET_NODE", "LONG_CLICK", "MULTI_CLICK", "SCROLL_TO_BOTTOM", "SCROLL_TO_LEFT", "SCROLL_TO_RIGHT", "SCROLL_TO_TOP", "SLEEP_UNTIL"]);
const REQUIRED_PARAMS = {
  "INPUT": [
    "text"
  ],
  "CLICK_AND_INPUT": [
    "text"
  ],
  "INPUT_SEARCH": [
    "text"
  ],
  "LONG_CLICK": [
    "text"
  ],
  "MULTI_CLICK": [
    "text"
  ],
  "SLEEP_UNTIL": [
    "text"
  ],
  "SCROLL_TO_BOTTOM": [
    "text"
  ],
  "SCROLL_TO_TOP": [
    "text"
  ],
  "SCROLL_TO_RIGHT": [
    "text"
  ],
  "SCROLL_TO_LEFT": [
    "text"
  ],
  "SLEEP": [
    "text"
  ],
  "SCREENSHOT": [
    "text"
  ],
  "JUMP_TO_PAGE": [
    "scheme"
  ],
  "GENERATE_QR_CODE": [
    "scheme"
  ],
  "GENERATE_BAR_CODE": [
    "scheme"
  ],
  "KEYBOARD_INPUT": [
    "text"
  ],
  "INPUT_GLOBAL": [
    "text"
  ],
  "EXECUTE_SHELL": [
    "text"
  ],
  "ASSERT": [
    "assertInputContent",
    "assertMode"
  ],
  "ASSERT_TOAST": [
    "assertInputContent",
    "assertMode"
  ],
  "GESTURE": [
    "gestureFilter",
    "gesturePath"
  ],
  "GLOBAL_GESTURE": [
    "gestureFilter",
    "gesturePath"
  ],
  "LET_NODE": [
    "allocKey",
    "allocType",
    "allocValue"
  ],
  "LET": [
    "allocKey",
    "allocType",
    "allocValue"
  ],
  "LOAD_PARAM": [
    "appUrl"
  ],
  "CHANGE_MODE": [
    "descriptorMode"
  ],
  "CHECK_NODE": [
    "check"
  ],
  "CHECK": [
    "check"
  ]
};
const INPUT_ACTIONS=new Set(['INPUT','CLICK_AND_INPUT','INPUT_SEARCH','KEYBOARD_INPUT','INPUT_GLOBAL']);
const HARNESS_INPUT_TOOLS = new Set(['phone_input_text', 'phone_input_text_at']);
const HARNESS_RECORD_TOOLS = new Set([
  'phone_open_app', 'phone_click', 'phone_click_element', 'phone_click_if_exists',
  'phone_long_click', 'phone_focus_element', 'phone_multi_click', ...HARNESS_INPUT_TOOLS,
  'phone_scroll', 'phone_swipe', 'phone_gesture', 'phone_pinch', 'phone_recorded_multi_touch',
  'phone_press_back', 'phone_press_home', 'phone_press_recents', 'phone_wait',
  'phone_wait_for_element', 'phone_reveal_and_wait_for_element',
  'phone_wait_for_image', 'phone_click_image', 'phone_assert_image', 'phone_assert_toast',
  'phone_get_element_text', 'phone_hide_keyboard', 'phone_hide_keyboard_if_visible', 'phone_screenshot',
]);
const ALLOWED=new Set(Object.values(ACTION_CODES));
const decode=(value,label)=>{try{return typeof value==='string'?JSON.parse(value):value;}catch{throw Error(`${label}不是有效 JSON`);}};
function isHarnessCase(value) {
  return Array.isArray(value?.steps) && value.operationLog === undefined;
}
function harnessCaseIssues(doc) {
  const issues = [];
  if (typeof doc.name !== 'string' || !doc.name.trim()
      || typeof doc.targetPackage !== 'string' || !/^[A-Za-z][\w]*(\.[A-Za-z][\w]*)+$/.test(doc.targetPackage)) {
    issues.push({ index: -1, reason: 'SoloPiHarness 用例缺少名称或目标包名' });
  }
  if (!doc.steps.length || doc.steps.length > 2000) {
    return [...issues, { index: -1, reason: 'SoloPiHarness 用例必须包含 1 至 2000 个动作' }];
  }
  const ids = new Set();
  doc.steps.forEach((step, index) => {
    if (!step || !HARNESS_RECORD_TOOLS.has(step.toolName) || typeof step.id !== 'string'
        || !step.id || ids.has(step.id) || !step.arguments || Array.isArray(step.arguments)
        || typeof step.arguments !== 'object' || (step.assertion != null
          && !['element_exists', 'element_gone', 'text_contains', 'text_matches'].includes(step.assertion?.type))) {
      issues.push({ index, reason: '步骤包含不受支持的录制操作或断言' });
    } else if (HARNESS_INPUT_TOOLS.has(step.toolName)
        && (typeof step.arguments.text !== 'string' || !step.arguments.text.trim())) {
      issues.push({ index, reason: '请填写本步骤的输入内容' });
    }
    if (step?.id) ids.add(step.id);
  });
  return issues;
}
function nativeCaseIssues(document, inputs = {}){
 const issues=[];let doc,log;
 try{doc=applyNativeInputs(decode(document,'原生用例'),inputs);}catch(e){return[{index:-1,reason:e.message}];}
 if(isHarnessCase(doc))return harnessCaseIssues(doc);
 log=doc?.operationLog;
 if(!doc||!/^([A-Za-z][\w]*\.)+[A-Za-z][\w]*$/.test(doc.targetAppPackage||''))issues.push({index:-1,reason:'原生用例缺少有效目标包名'});
 if(!Array.isArray(log?.steps)||!log.steps.length||log.steps.length>2000)return [...issues,{index:-1,reason:'原生用例必须有 1–2000 个动作'}];
 const ids=new Set();
 log.steps.forEach((s,index)=>{
  const method=s?.operationMethod,action=method?.actionEnum,params=method?.operationParam;
  const fail=reason=>issues.push({index,action,reason});
  if(!ALLOWED.has(action)){fail('动作不在 47 类普通用例能力中');return;}
  if(!s.stepId||!s.operationId||ids.has(s.stepId))fail('原生步骤标识缺失或重复');ids.add(s.stepId);
  if(method.encrypt===true||method.safeEncrypt===true)fail('加密参数需先解密核对，不能直接执行');
  if(!params||typeof params!=='object'||Array.isArray(params)){fail('动作参数必须是对象');return;}
  for(const key of REQUIRED_PARAMS[action]||[])if(params[key]===undefined||params[key]===null||String(params[key]).trim()==='')fail(`请填写 ${action}.${key}`);
  if(Object.values(params).some(v=>!['string','number','boolean'].includes(typeof v)))fail('原生动作参数值必须是文本、数字或布尔值');
  if(NODE_ACTIONS.has(action)&&!['resourceId','text','description','xpath','id'].some(key=>typeof s.operationNode?.[key]==='string'&&s.operationNode[key].trim()))fail('元素动作缺少原生定位条件');
 });
 try{const settings=decode(doc.advanceSettings||'{}','advanceSettings');if(!settings||Array.isArray(settings)||typeof settings!=='object')issues.push({index:-1,reason:'高级设置必须是对象'});}catch(e){issues.push({index:-1,reason:e.message});}
 return issues;
}
function applyNativeInputs(document, inputs = {}) {
 const doc=JSON.parse(JSON.stringify(document));
 if (isHarnessCase(doc)) {
  doc.steps.forEach((step, index) => {
   const key = `inputText_${index}`;
   if (HARNESS_INPUT_TOOLS.has(step?.toolName) && Object.hasOwn(inputs, key)) {
    step.arguments = { ...step.arguments, text: String(inputs[key]) };
   }
  });
  return doc;
 }
 const log=decode(doc?.operationLog,'operationLog');
 if(Array.isArray(log?.steps))log.steps.forEach((s,index)=>{if(INPUT_ACTIONS.has(s.operationMethod?.actionEnum)&&inputs[`inputText_${index}`]!==undefined)s.operationMethod.operationParam={...s.operationMethod.operationParam,text:String(inputs[`inputText_${index}`])};});
 if(doc)doc.operationLog=log;
 return doc;
}
module.exports={ACTION_CODES,NODE_ACTIONS,REQUIRED_PARAMS,INPUT_ACTIONS,HARNESS_INPUT_TOOLS,isHarnessCase,nativeCaseIssues,applyNativeInputs,decode};
