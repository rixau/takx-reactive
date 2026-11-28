// The Test page (#32): runs the `test-page` check set (checks/testPage.ts) and shows each check's status as it
// finishes, then a final line. It also shows a run HeadlessChecks.java started (run-checks), live. State comes from
// the runner's progress events (onRunProgress), never from refs, so every result re-renders (rixau/atak-reactive#80).
import { useEffect, useState } from 'react';
import { isRunning, onRunProgress, runChecks, type CheckStatus, type RunProgress } from '../checks/runner';
import { TEST_PAGE_SET } from '../checks/testPage';

const COLORS: Record<CheckStatus, { bg: string; fg: string }> = {
  pass: { bg: '#1a3a2a', fg: '#4ade80' },
  fail: { bg: '#3a1a1a', fg: '#f87171' },
  skip: { bg: '#2b2d42', fg: '#8d99ae' },
};

// The last run survives leaving and re-opening the page.
let lastRun: RunProgress | null = null;
onRunProgress((p) => {
  if (p.set === TEST_PAGE_SET) lastRun = p;
});

export function TestPage() {
  const [run, setRun] = useState<RunProgress | null>(lastRun);

  useEffect(() => onRunProgress((p) => p.set === TEST_PAGE_SET && setRun(p)), []);

  const start = () => {
    if (!isRunning(TEST_PAGE_SET)) void runChecks(TEST_PAGE_SET, { expect: {} });
  };

  const count = (s: CheckStatus) => run?.results.filter((r) => r.status === s).length ?? 0;
  const [pass, fail, skip] = [count('pass'), count('fail'), count('skip')];
  const running = run !== null && !run.done;
  const pending = run ? run.plan.slice(run.results.length) : [];

  return (
    <div>
      <div
        style={{
          display: 'flex',
          justifyContent: 'space-between',
          alignItems: 'center',
          padding: '10px 12px',
          marginBottom: 12,
          borderRadius: 8,
          background: !run || running ? '#16213e' : fail === 0 ? '#1a3a2a' : '#3a1a1a',
        }}
      >
        <span id="test-page-status" data-done={run?.done ?? false} style={{ color: '#edf2f4', fontSize: 14, fontWeight: 600 }}>
          {!run ? 'Not run' : running ? `Running ${run.results.length + 1}/${run.plan.length}...` : fail === 0 ? 'No failures' : `${fail} failed`}
        </span>
        <button type="button" onClick={start} disabled={running} style={{ fontSize: 12 }}>
          {run ? 'Run again' : 'Run checks'}
        </button>
      </div>
      {run?.results.map((r) => (
        <div
          key={r.id}
          data-check={r.id}
          data-status={r.status}
          style={{ padding: '6px 10px', marginBottom: 3, borderRadius: 4, fontSize: 12, background: COLORS[r.status].bg, color: COLORS[r.status].fg }}
        >
          {r.status.toUpperCase()}: {r.id} <span style={{ opacity: 0.8 }}>({r.ms} ms) — {r.detail}</span>
        </div>
      ))}
      {running && pending.length > 0 && (
        <div style={{ color: '#8d99ae', padding: '8px 0', fontSize: 12 }}>Running {pending[0]}, then {pending.length - 1} more</div>
      )}
      {run?.done && (
        <div id="test-page-complete" style={{ color: '#edf2f4', padding: '8px 0', fontSize: 12, fontWeight: 600 }}>
          TEST_PAGE:COMPLETE pass={pass} skip={skip} fail={fail} of {run.plan.length}
        </div>
      )}
    </div>
  );
}
