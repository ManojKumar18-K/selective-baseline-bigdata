import { useEffect, useState } from 'react';
import {
  Activity,
  BarChart3,
  Info,
  Menu,
  Moon,
  Network,
  PanelLeftClose,
  PanelLeftOpen,
  RotateCcw,
  Server,
  Sun,
  X,
} from 'lucide-react';
import { AboutView } from './AboutView';
import { BenchmarksView } from './BenchmarksView';
import { IS_DEMO_MODE, RECORDED_RUN } from './demo/demoData';
import { LiveView, type LatencyPoint } from './LiveView';
import { NodesView } from './NodesView';
import { RepairView } from './RepairView';
import type { AppState, RepairStrategy } from './types';

type Tab = 'live' | 'repair' | 'benchmarks' | 'nodes' | 'about';
type ConnState = 'loading' | 'connected' | 'disconnected' | 'error';

const NAV_ITEMS: { id: Tab; label: string; Icon: typeof Activity }[] = [
  { id: 'live', label: 'Live', Icon: Activity },
  { id: 'repair', label: 'Repair', Icon: RotateCcw },
  { id: 'benchmarks', label: 'Benchmarks', Icon: BarChart3 },
  { id: 'nodes', label: 'Nodes', Icon: Network },
  { id: 'about', label: 'About', Icon: Info },
];

const MAX_SAMPLES = 900;

function appendSample(prev: LatencyPoint[], next: AppState): LatencyPoint[] {
  const pt: LatencyPoint = {
    ts: next.timestampMs,
    avgMs: next.metrics.avgBatchLatencyMs,
    p99Ms: next.metrics.p99BatchLatencyMs,
    eventsPerSec: next.metrics.eventsPerSec,
  };
  if (prev.length > 0 && prev[prev.length - 1].ts === pt.ts) return prev;
  const updated = [...prev, pt];
  return updated.length > MAX_SAMPLES ? updated.slice(updated.length - MAX_SAMPLES) : updated;
}

function LiveSkeleton() {
  return (
    <div className="section-stack" aria-busy="true" aria-label="Loading live metrics">
      <div className="skeleton" style={{ width: 280, height: 44 }} />
      <div className="tinted-grid">
        <div className="skeleton" style={{ height: 204 }} />
        <div className="skeleton" style={{ height: 204 }} />
        <div className="skeleton" style={{ height: 204 }} />
      </div>
      <div className="quiet-band">
        <div className="skeleton" style={{ height: 144 }} />
        <div className="skeleton" style={{ height: 144 }} />
        <div className="skeleton" style={{ height: 144 }} />
        <div className="skeleton" style={{ height: 144 }} />
      </div>
      <div className="skeleton" style={{ height: 320 }} />
    </div>
  );
}

export function App() {
  const [tab, setTab] = useState<Tab>('live');
  const [collapsed, setCollapsed] = useState(false);
  const [mobileMenuOpen, setMobileMenuOpen] = useState(false);
  const [theme, setTheme] = useState<'light' | 'dark'>(() =>
    localStorage.getItem('sbr-theme') === 'dark' ? 'dark' : 'light'
  );

  // Demo mode plays recorded frames purely client-side (zero backend calls).
  const [demoFrameIdx, setDemoFrameIdx] = useState(RECORDED_RUN.initialFrameIndex);
  const initialDemoFrame = RECORDED_RUN.frames[RECORDED_RUN.initialFrameIndex];

  const [state, setState] = useState<AppState | null>(IS_DEMO_MODE ? initialDemoFrame.state : null);
  const [samples, setSamples] = useState<LatencyPoint[]>(
    IS_DEMO_MODE
      ? RECORDED_RUN.frames.slice(0, RECORDED_RUN.initialFrameIndex + 1).map((f) => ({
          ts: f.state.timestampMs,
          avgMs: f.state.metrics.avgBatchLatencyMs,
          p99Ms: f.state.metrics.p99BatchLatencyMs,
          eventsPerSec: f.state.metrics.eventsPerSec,
        }))
      : []
  );
  const [conn, setConn] = useState<ConnState>(IS_DEMO_MODE ? 'connected' : 'loading');
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    document.documentElement.setAttribute('data-theme', theme);
    localStorage.setItem('sbr-theme', theme);
  }, [theme]);

  useEffect(() => {
    if (IS_DEMO_MODE) return;
    let closed = false;
    setConn('loading');

    fetch('/api/state')
      .then((res) => {
        if (!res.ok) throw new Error(`HTTP ${res.status}`);
        return res.json() as Promise<AppState>;
      })
      .then((initial) => {
        if (!closed) {
          setState(initial);
          setSamples((prev) => appendSample(prev, initial));
          setConn('connected');
          setError(null);
        }
      })
      .catch((err) => {
        if (!closed) {
          setError(String(err));
          setConn('error');
        }
      });

    const es = new EventSource('/api/events');
    es.onopen = () => {
      if (!closed) {
        setConn('connected');
        setError(null);
      }
    };
    es.onmessage = (event) => {
      try {
        const next = JSON.parse(event.data) as AppState;
        if (!closed) {
          setState(next);
          setSamples((prev) => appendSample(prev, next));
          setConn('connected');
        }
      } catch {
        // ignore malformed frame
      }
    };
    es.onerror = () => {
      if (!closed) {
        setConn('disconnected');
      }
    };

    return () => {
      closed = true;
      es.close();
    };
  }, []);

  const stepDemoFrame = (nextIdx: number) => {
    const clamped = Math.max(0, Math.min(RECORDED_RUN.frames.length - 1, nextIdx));
    setDemoFrameIdx(clamped);
    const frame = RECORDED_RUN.frames[clamped];
    setState(frame.state);
    setSamples(
      RECORDED_RUN.frames.slice(0, clamped + 1).map((f) => ({
        ts: f.state.timestampMs,
        avgMs: f.state.metrics.avgBatchLatencyMs,
        p99Ms: f.state.metrics.p99BatchLatencyMs,
        eventsPerSec: f.state.metrics.eventsPerSec,
      }))
    );
  };

  const postJson = async (url: string, body?: object) => {
    setBusy(true);
    setError(null);
    try {
      const res = await fetch(url, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: body ? JSON.stringify(body) : undefined,
      });
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      const refreshed = await fetch('/api/state').then((r) => r.json() as Promise<AppState>);
      setState(refreshed);
      setSamples((prev) => appendSample(prev, refreshed));
    } catch (err) {
      setError(String(err));
    } finally {
      setBusy(false);
    }
  };

  const handleRunRepair = async (strategy: RepairStrategy, count: number) => {
    if (IS_DEMO_MODE) {
      const next = demoFrameIdx < RECORDED_RUN.frames.length - 1 ? demoFrameIdx + 1 : 1;
      stepDemoFrame(next);
      return;
    }
    await postJson('/api/repair', { strategy, count });
  };

  const handleReplay = async () => {
    if (IS_DEMO_MODE) {
      const next = demoFrameIdx < RECORDED_RUN.frames.length - 1 ? demoFrameIdx + 1 : RECORDED_RUN.frames.length - 1;
      stepDemoFrame(next);
      return;
    }
    await postJson('/api/replay');
  };

  const handleReset = async () => {
    if (IS_DEMO_MODE) {
      stepDemoFrame(0);
      return;
    }
    await postJson('/api/reset');
  };

  const activeDemoFrame = RECORDED_RUN.frames[demoFrameIdx];
  const totalOffHeapMb = state
    ? state.metrics.arrowOffHeapMb + state.metrics.baselineOffHeapMb + state.metrics.ringOffHeapMb
    : 0;

  return (
    <div className="shell">
      {mobileMenuOpen && (
        <div
          className="mobile-backdrop"
          onClick={() => setMobileMenuOpen(false)}
          aria-hidden="true"
        />
      )}

      <aside
        className={`sidebar ${collapsed ? 'collapsed' : ''} ${mobileMenuOpen ? 'mobile-open' : ''}`}
        aria-label="Primary navigation"
      >
        <div className="sidebar-top">
          {(!collapsed || mobileMenuOpen) && (
            <div className="sidebar-brand">
              <span className="brand-mark" aria-hidden="true">
                <svg width="14" height="14" viewBox="0 0 14 14" fill="none">
                  <rect x="2" y="2" width="4.5" height="4.5" rx="1" stroke="currentColor" strokeWidth="1.5" />
                  <rect x="7.5" y="7.5" width="4.5" height="4.5" rx="1" stroke="currentColor" strokeWidth="1.5" />
                  <path d="M6.5 4.25H9.75V7.5" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" />
                </svg>
              </span>
              <span>SBR Engine</span>
            </div>
          )}
          <button
            type="button"
            className="collapse-btn desktop-only"
            onClick={() => setCollapsed((c) => !c)}
            aria-label={collapsed ? 'Expand sidebar' : 'Collapse sidebar'}
            title={collapsed ? 'Expand sidebar' : 'Collapse sidebar'}
          >
            {collapsed ? <PanelLeftOpen size={16} strokeWidth={1.6} /> : <PanelLeftClose size={16} strokeWidth={1.6} />}
          </button>
          <button
            type="button"
            className="collapse-btn mobile-only"
            onClick={() => setMobileMenuOpen(false)}
            aria-label="Close menu"
          >
            <X size={16} strokeWidth={1.6} />
          </button>
        </div>

        <div className="sidebar-context">
          <span className="context-badge" aria-hidden="true">
            <Server size={16} strokeWidth={1.6} />
          </span>
          {(!collapsed || mobileMenuOpen) && (
            <div className="context-meta">
              <div className="context-name">Local cluster</div>
              <div className="context-sub">2 partitions</div>
            </div>
          )}
        </div>

        <div className="sidebar-divider" />

        <nav className="sidebar-nav">
          {NAV_ITEMS.map(({ id, label, Icon }) => {
            const active = tab === id;
            return (
              <button
                key={id}
                type="button"
                className={`nav-item ${active ? 'active' : ''}`}
                aria-current={active ? 'page' : undefined}
                title={collapsed ? label : undefined}
                onClick={() => {
                  setTab(id);
                  setMobileMenuOpen(false);
                }}
              >
                <Icon size={18} strokeWidth={1.6} aria-hidden="true" />
                {(!collapsed || mobileMenuOpen) && <span>{label}</span>}
              </button>
            );
          })}
        </nav>

        {(!collapsed || mobileMenuOpen) && state && (
          <>
            <div className="sidebar-divider" style={{ marginTop: 'auto' }} />
            <div className="sidebar-stats">
              <div className="sidebar-stat-row">
                <span>Stream</span>
                <span className="sidebar-stat-val">
                  {(state.metrics.streamCursor / 1000).toFixed(1)}k / {(state.metrics.streamTotal / 1000).toFixed(1)}k
                </span>
              </div>
              <div className="sidebar-stat-row">
                <span>Baseline</span>
                <span className="sidebar-stat-val">
                  v{state.lastRepair?.baselineVersionId ?? state.metrics.liveBaselineVersions}
                </span>
              </div>
              <div className="sidebar-stat-row">
                <span>Off-heap</span>
                <span className="sidebar-stat-val">{totalOffHeapMb.toFixed(1)} MB</span>
              </div>
            </div>
          </>
        )}
      </aside>

      <div className="main-pane">
        <header className="topbar">
          <div style={{ display: 'flex', alignItems: 'center', gap: 12 }}>
            <button
              type="button"
              className="icon-pill-btn mobile-only"
              onClick={() => setMobileMenuOpen(true)}
              aria-label="Open navigation menu"
            >
              <Menu size={18} strokeWidth={1.6} />
            </button>
            {IS_DEMO_MODE && (
              <span className="demo-badge">
                Step {demoFrameIdx + 1}/{RECORDED_RUN.frames.length}: {activeDemoFrame.label}
              </span>
            )}
          </div>
          <div className="topbar-actions">
            <span className="status-pill" aria-live="polite">
              <span
                className={`status-dot ${
                  conn === 'loading' ? 'loading' : conn === 'error' || conn === 'disconnected' ? 'error' : ''
                }`}
                aria-hidden="true"
              />
              <span>
                {IS_DEMO_MODE
                  ? 'Demo replay'
                  : conn === 'connected'
                  ? 'Live · 1s SSE'
                  : conn === 'loading'
                  ? 'Connecting…'
                  : 'Offline'}
              </span>
            </span>
            <button
              type="button"
              className="icon-pill-btn"
              onClick={() => setTheme(theme === 'light' ? 'dark' : 'light')}
              aria-label={`Switch to ${theme === 'light' ? 'dark' : 'light'} theme`}
            >
              {theme === 'light' ? (
                <>
                  <Moon size={16} strokeWidth={1.6} aria-hidden="true" />
                  <span>Dark</span>
                </>
              ) : (
                <>
                  <Sun size={16} strokeWidth={1.6} aria-hidden="true" />
                  <span>Light</span>
                </>
              )}
            </button>
          </div>
        </header>

        {IS_DEMO_MODE && (
          <div className="demo-banner" role="note">
            <span>Recorded replay of a real run. The Java engine runs locally.</span>
          </div>
        )}

        <main className="content-wrap">
          {error && (
            <div className="notice-card error" role="alert">
              Engine error: {error}
            </div>
          )}

          {!state && conn === 'loading' && <LiveSkeleton />}

          {!state && (conn === 'error' || conn === 'disconnected') && (
            <div className="notice-card error">
              Disconnected from the Java engine. Start <code>scripts/run_demo.ps1</code> and reload.
            </div>
          )}

          {state && tab === 'live' && (
            <LiveView
              state={state}
              samples={samples}
              busy={busy}
              onReplay={handleReplay}
              onRunRepair={() => handleRunRepair('SAFE_RANGE', 120)}
              onOpenAbout={() => setTab('about')}
              onOpenRepair={() => setTab('repair')}
            />
          )}
          {state && tab === 'repair' && (
            <RepairView
              state={state}
              busy={busy}
              onRunRepair={handleRunRepair}
              onReset={handleReset}
              demoMode={IS_DEMO_MODE}
              demoBatchDetails={RECORDED_RUN.batchDetails}
              demoVerifyStandard={activeDemoFrame.verifyStandard}
              demoVerifyAudit={activeDemoFrame.verifyAudit}
            />
          )}
          {tab === 'benchmarks' && (
            <BenchmarksView
              demoBenchmarks={IS_DEMO_MODE ? RECORDED_RUN.benchmarks : undefined}
              demoCsv={IS_DEMO_MODE ? RECORDED_RUN.benchmarksCsv : undefined}
            />
          )}
          {state && tab === 'nodes' && <NodesView state={state} />}
          {tab === 'about' && <AboutView />}
        </main>
      </div>
    </div>
  );
}
