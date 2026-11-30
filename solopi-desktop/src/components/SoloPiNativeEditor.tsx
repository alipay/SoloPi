import { useLanguage } from '../language';
import { useMemo, useState } from 'react';
import { HARNESS_INPUT_TOOLS, INPUT_ACTIONS, REQUIRED_PARAMS, nativeCaseIssues } from '../../electron/solopi-native-schema';
export default function SoloPiNativeEditor({ value, inputs, onChange, onInputChange, restartApp, timeout, onRestartChange, onTimeoutChange }: {
  value: string; inputs: Record<string, string>; onChange: (value: string) => void; onInputChange: (key: string, value: string) => void;
  restartApp: string; timeout: string; onRestartChange: (value: string) => void; onTimeoutChange: (value: string) => void;
}) {
  const { t } = useLanguage();

  const document = useMemo(() => { try { return JSON.parse(value); } catch { return null; } }, [value]);
  const [page, setPage] = useState(0);
  const harness = Array.isArray(document?.steps) && document.operationLog === undefined;
  const steps = harness ? document.steps : Array.isArray(document?.operationLog?.steps) ? document.operationLog.steps : [];
  const currentPage = Math.min(page, Math.max(0, Math.ceil(steps.length / 20) - 1));
  const issues = useMemo(() => nativeCaseIssues(value, inputs), [value, inputs]);
  const setParam = (index: number, key: string, content: string) => {
    const next = JSON.parse(value);
    if (harness) {
      // Keep typed numbers, booleans and locators intact when editing parameters.
      const args = next.steps[index].arguments;
      if (typeof args[key] !== 'string') return;
      args[key] = content;
    } else {
      next.operationLog.steps[index].operationMethod.operationParam[key] = content;
    }
    onChange(JSON.stringify(next, null, 2));
  };
  return <div className="space-y-3 rounded-xl border border-blue-100 bg-blue-50/40 p-3">
    <p className="text-sm font-bold">{t(`SoloPi 原生操作序列 · ${steps.length} 步`, `Native SoloPi sequence · ${steps.length} ${steps.length === 1 ? 'step' : 'steps'}`)}</p>
    <p className="text-xs leading-relaxed text-slate-500">{t("由手机原有引擎执行，保留变量、手势和断言语义。点击每步可调整参数；录制输入已移除，请补充需要的文本。", "Runs in SoloPi on the phone and preserves variables, gestures, and assertions. Select a step to edit its parameters. Re-enter any text removed from the recording.")}</p>
    {issues.length > 0 && <div role="status" className="rounded-lg bg-amber-50 p-2 text-xs text-amber-800">{issues.slice(0, 8).map((issue, i) => <p key={i}>{t(`第 ${issue.index + 1} 步：`, `Step ${issue.index + 1}: `)}{issue.reason}</p>)}</div>}
    <div className="max-h-80 space-y-2 overflow-auto">
      {steps.slice(currentPage * 20, currentPage * 20 + 20).map((step: any, offset: number) => {
        const index = currentPage * 20 + offset;
        const action = harness ? step?.toolName : step?.operationMethod?.actionEnum || '';
        const params = (harness ? step?.arguments : step?.operationMethod?.operationParam) || {};
        const isInput = harness ? HARNESS_INPUT_TOOLS.has(action) : INPUT_ACTIONS.has(action);
        const required = harness ? (isInput ? ['text'] : []) : REQUIRED_PARAMS[action] || [];
        const keys = [...new Set([...Object.keys(params), ...required])];
        return <details key={step?.stepId || step?.id || index} className="rounded-lg border border-slate-200 bg-white p-2">
          <summary className="cursor-pointer text-xs font-bold">{index + 1}. {action}</summary>
          {keys.map(key => {
            const textInput = isInput && key === 'text';
            const typedParameter = harness && !textInput && typeof params[key] !== 'string';
            return <label key={key} className="mt-2 block text-xs text-slate-500">{textInput ? t("输入内容", "Input text") : key}
              <textarea aria-label={t(`第 ${index + 1} 步 ${key}`, `Step ${index + 1} ${key}`)}
                value={textInput ? inputs[`inputText_${index}`] ?? params[key] ?? '' : typedParameter ? JSON.stringify(params[key]) : params[key] ?? ''}
                readOnly={typedParameter}
                onChange={event => textInput ? onInputChange(`inputText_${index}`, event.target.value) : setParam(index, key, event.target.value)}
                className="mt-1 min-h-14 w-full rounded-lg border bg-slate-50 p-2 font-mono text-xs" />
            </label>;
          })}
          {keys.length === 0 && <p className="mt-2 text-xs text-slate-500">{t("此动作没有额外参数。", "This action has no extra parameters.")}</p>}
        </details>;
      })}
    </div>
    {steps.length > 20 && <div className="flex items-center justify-between text-xs"><button type="button" disabled={currentPage === 0} onClick={() => setPage(currentPage - 1)}>{t("上一页", "Previous page")}</button><span>{currentPage + 1} / {Math.ceil(steps.length / 20)}</span><button type="button" disabled={(currentPage + 1) * 20 >= steps.length} onClick={() => setPage(currentPage + 1)}>{t("下一页", "Next page")}</button></div>}
    <label className="flex items-center gap-2 text-xs"><input type="checkbox" checked={restartApp !== 'false'} onChange={e => onRestartChange(String(e.target.checked))} />{t("回放前重新启动目标应用", "Relaunch the target app before replay")}</label>
    <label className="block text-xs">{t("回放时限(ms)", "Replay timeout (ms)")}<input type="number" min="100" max="3600000" value={timeout} onChange={e => onTimeoutChange(e.target.value)} className="mt-1 w-full rounded-lg border p-2" /></label>
    <details><summary className="cursor-pointer text-xs font-bold text-slate-500">{t("完整动作、定位与高级配置 JSON", "Full action, locator, and advanced configuration JSON")}</summary><textarea aria-label={t("原生动作序列 JSON", "Native action sequence JSON")} value={value} onChange={e => onChange(e.target.value)} className="mt-2 h-64 w-full rounded-lg border bg-slate-50 p-2 font-mono text-xs" /></details>
  </div>;
}
