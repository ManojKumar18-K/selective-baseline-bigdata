import { useMemo, useRef, useState } from 'react';
import { ArrowUpRight, BookOpen, Gauge, Play, RotateCcw, ShieldAlert, Sparkles, Zap } from 'lucide-react';
import type { AppState } from './types';

export interface LatencyPoint {
  ts: number;
  avgMs: number;
  p99Ms: number;
  eventsPerSec: number;
}

type WindowFilter = '1m' | '5m' | '15m' | 'all';

interface Props {
  state: AppState;
  samples: LatencyPoint[];
  busy: boolean;
  onReplay: () => Promise<void>;
  onRunRepair: () => Promise<void>;
  onOpenAbout: () => void;
  onOpenRepair: () => void;
}

const FILTER_OPTIONS: { id: WindowFilter; label: string; ms: number | null }[] = [
  { id: '1m', label: '1m', ms: 60_000 },
  { id: '5m', label: '5m', ms: 300_000 },
  { id: '15m', label: '15m', ms: 900_000 },
  { id: 'all', label: 'All', ms: null },
];

function formatTimeLabel(ts: number): string {
  const d = new Date(ts);
  return d.toLocaleTimeString([], { hour12: false, hour: '2-digit', minute: '2-digit', second: '2-digit' });
}

export function LiveView({ state, samples, busy, onReplay, onRunRepair, onOpenAbout, onOpenRepair }: Props) {
  const [windowFilter, setWindowFilter] = useState<WindowFilter>('all');
  const flaggedRef = useRef<HTMLElement | null>(null);

  const m = state.metrics;
  const totalOffHeapMb = m.arrowOffHeapMb + m.baselineOffHeapMb + m.ringOffHeapMb;

  const filteredSamples = useMemo(() => {
    const opt = FILTER_OPTIONS.find((o) => o.id === windowFilter);
    if (!opt || opt.ms === null) return samples;
    const cutoff = state.timestampMs - opt.ms;
    const slice = samples.filter((s) => s.ts >= cutoff);
    return slice.length > 0 ? slice : samples.slice(-1);
  }, [samples, windowFilter, state.timestampMs]);

  const scrollToFlagged = () => {
    flaggedRef.current?.scrollIntoView({ behavior: 'smooth', block: 'start' });
  };

  // SVG line chart geometry (crisp responsive viewBox)
  const W = 960;
  const H = 220;
  const padL = 56;
  const padR = 20;
  const padT = 18;
  const padB = 34;
  const plotW = W - padL - padR;
  const plotH = H - padT - padB;

  const maxY = useMemo(() => {
    const peak = filteredSamples.reduce((acc, s) => Math.max(acc, s.p99Ms, s.avgMs), 0);
    return Math.max(0.5, peak * 1.25);
  }, [filteredSamples]);

  const xFor = (i: number) =>
    filteredSamples.length <= 1
      ? padL + plotW / 2
      : padL + (i / (filteredSamples.length - 1)) * plotW;

  const yFor = (val: number) => padT + plotH - (Math.min(val, maxY) / maxY) * plotH;

  const p99Path = filteredSamples
    .map((s, i) => `${i === 0 ? 'M' : 'L'} ${xFor(i).toFixed(1)} ${yFor(s.p99Ms).toFixed(1)}`)
    .join(' ');

  const avgPath = filteredSamples
    .map((s, i) => `${i === 0 ? 'M' : 'L'} ${xFor(i).toFixed(1)} ${yFor(s.avgMs).toFixed(1)}`)
    .join(' ');

  const areaPath =
    filteredSamples.length > 1
      ? `${p99Path} L ${xFor(filteredSamples.length - 1).toFixed(1)} ${(padT + plotH).toFixed(1)} L ${xFor(0).toFixed(1)} ${(padT + plotH).toFixed(1)} Z`
      : '';

  const yTicks = [0, 0.25, 0.5, 0.75, 1].map((t) => t * maxY);
  const lastSample = filteredSamples[filteredSamples.length - 1];

  return (
    <>
      {/* Section 1: Welcoming Hero + 4-Step Pipeline + Three Gradient Metric Cards */}
      <section className="section-stack" aria-label="Primary metrics">
        <div className="hero-card">
          <div className="hero-top">
            <div>
              <div className="hero-eyebrow">
                <Sparkles size={13} strokeWidth={2} aria-hidden="true" />
                <span>Real-time anomaly detection · Phases 1–6</span>
              </div>
              <h1 className="hero-title">Selective Baseline Repair</h1>
              <p className="hero-desc">
                Watches live server telemetry, flags weird spikes against each service&apos;s rolling baseline,
                and fixes poisoned baselines when late confirmations arrive — skipping provably unchanged batches.
              </p>
            </div>
            <div className="hero-actions">
              <button
                type="button"
                className="hero-btn-primary"
                disabled={busy || m.streamCursor >= m.streamTotal}
                onClick={onReplay}
              >
                <Play size={15} strokeWidth={2} aria-hidden="true" />
                <span>{busy ? 'Ingesting…' : 'Replay +8 batches'}</span>
              </button>
              <button type="button" className="hero-btn-ghost" disabled={busy} onClick={onRunRepair}>
                <RotateCcw size={15} strokeWidth={2} aria-hidden="true" />
                <span>Run repair</span>
              </button>
              <button type="button" className="hero-btn-ghost" onClick={onOpenAbout}>
                <BookOpen size={15} strokeWidth={2} aria-hidden="true" />
                <span>How it works</span>
              </button>
            </div>
          </div>

          <div className="pipeline-strip" aria-label="How telemetry flows through SBR">
            <div className="pipe-step">
              <span className="pipe-step-num">Step 01</span>
              <span className="pipe-step-title">Telemetry In</span>
              <span className="pipe-step-sub">256-row micro-batches via mmap ring buffer</span>
            </div>
            <div className="pipe-step">
              <span className="pipe-step-num">Step 02</span>
              <span className="pipe-step-title">Baseline Z-Scores</span>
              <span className="pipe-step-sub">Compared to each service&apos;s normal mean &amp; std</span>
            </div>
            <div className="pipe-step">
              <span className="pipe-step-num">Step 03</span>
              <span className="pipe-step-title">100 Quiz Trees</span>
              <span className="pipe-step-sub">Frozen Isolation Forest flags score &lt; 0</span>
            </div>
            <div className="pipe-step">
              <span className="pipe-step-num">Step 04</span>
              <span className="pipe-step-title">Safe-Range Repair</span>
              <span className="pipe-step-sub">Skips safe slices &amp; writes SHA-256 receipts</span>
            </div>
          </div>
        </div>

        <div className="tinted-grid">
          <article className="tinted-card lavender">
            <div>
              <div className="card-head-row">
                <h2 className="tinted-title">Events per second</h2>
                <span className="card-icon-badge" aria-hidden="true">
                  <Zap size={18} strokeWidth={2} />
                </span>
              </div>
              <div className="tinted-value num">{Math.round(m.eventsPerSec).toLocaleString()}</div>
              <p className="tinted-desc num">
                {m.eventsScored.toLocaleString()} scored · {m.streamCursor.toLocaleString()} / {m.streamTotal.toLocaleString()} replayed
              </p>
            </div>
            <div className="tinted-footer">
              <button
                type="button"
                className="pill-btn"
                disabled={busy || m.streamCursor >= m.streamTotal}
                onClick={onReplay}
              >
                {busy ? 'Ingesting…' : 'Replay +8 batches'}
              </button>
            </div>
          </article>

          <article className="tinted-card mist">
            <div>
              <div className="card-head-row">
                <h2 className="tinted-title">p99 join latency</h2>
                <span className="card-icon-badge" aria-hidden="true">
                  <Gauge size={18} strokeWidth={2} />
                </span>
              </div>
              <div className="tinted-value num">{m.p99BatchLatencyMs.toFixed(2)} ms</div>
              <p className="tinted-desc num">
                Avg {m.avgBatchLatencyMs.toFixed(2)} ms per {m.batchSize}-event batch
              </p>
            </div>
            <div className="tinted-footer">
              <button type="button" className="pill-btn" onClick={onOpenRepair}>
                Open repair tape
              </button>
            </div>
          </article>

          <article className="tinted-card lime">
            <div>
              <div className="card-head-row">
                <h2 className="tinted-title">Flagged anomalies</h2>
                <span className="card-icon-badge" aria-hidden="true">
                  <ShieldAlert size={18} strokeWidth={2} />
                </span>
              </div>
              <div className="tinted-value num">{m.totalFlagged.toLocaleString()}</div>
              <p className="tinted-desc num">
                {m.totalRepairs} {m.totalRepairs === 1 ? 'repair' : 'repairs'} applied · {m.totalFlips} {m.totalFlips === 1 ? 'decision flip' : 'decision flips'}
              </p>
            </div>
            <div className="tinted-footer">
              <button type="button" className="pill-btn" onClick={scrollToFlagged}>
                Inspect flagged
              </button>
            </div>
          </article>
        </div>
      </section>

      {/* Section 2: Quiet Status Row (matches asymmetric reference band) */}
      <section className="quiet-band" aria-label="Engine resources">
        <div className="quiet-intro">
          <h2 className="quiet-intro-title">Engine state</h2>
          <p className="quiet-intro-desc">
            Off-heap Arrow buffers and ref-counted baselines stay live without intermediate copies after Parquet decode.
          </p>
        </div>

        <article className="quiet-card">
          <div>
            <h3 className="quiet-card-title">Baseline version</h3>
            <div className="quiet-card-value num">
              v{state.lastRepair?.baselineVersionId ?? m.liveBaselineVersions}
            </div>
          </div>
          <div className="quiet-card-foot">
            <span className="num">
              {m.liveBaselineVersions} live · {m.freedBaselineVersions} freed
            </span>
            <ArrowUpRight size={18} strokeWidth={1.6} aria-hidden="true" />
          </div>
        </article>

        <article className="quiet-card">
          <div>
            <h3 className="quiet-card-title">Retained batches</h3>
            <div className="quiet-card-value num">{m.retainedCount}</div>
          </div>
          <div className="quiet-card-foot">
            <span className="num">
              {m.uniqueKeys} keys · {m.batchSize} ev/batch
            </span>
            <ArrowUpRight size={18} strokeWidth={1.6} aria-hidden="true" />
          </div>
        </article>

        <article className="quiet-card">
          <div>
            <h3 className="quiet-card-title">Memory use</h3>
            <div className="quiet-card-value num">{totalOffHeapMb.toFixed(1)} MB</div>
          </div>
          <div className="quiet-card-foot">
            <span className="num">
              Off-heap · {m.heapUsedMb.toFixed(0)} / {m.heapMaxMb.toFixed(0)} MB heap
            </span>
            <ArrowUpRight size={18} strokeWidth={1.6} aria-hidden="true" />
          </div>
        </article>
      </section>

      {/* Section 3: Time Filters, Latency Line Chart, and Flagged Events Table */}
      <section className="section-stack" aria-label="Latency and flagged events">
        <div className="filter-row">
          <div className="filter-pills" role="group" aria-label="Latency time window">
            {FILTER_OPTIONS.map((opt) => (
              <button
                key={opt.id}
                type="button"
                className={`filter-pill ${windowFilter === opt.id ? 'active' : ''}`}
                aria-pressed={windowFilter === opt.id}
                onClick={() => setWindowFilter(opt.id)}
              >
                {opt.label}
              </button>
            ))}
          </div>
          <span className="filter-caption">
            {filteredSamples.length} live SSE {filteredSamples.length === 1 ? 'sample' : 'samples'} (1s interval)
          </span>
        </div>

        <div>
          <h2 className="block-heading">Latency</h2>
          <div className="surface-card">
            <div className="chart-card-inner">
              <div className="chart-header">
                <div>
                  <div className="chart-label">Batch join &amp; scoring latency (p99)</div>
                  <div className="chart-big-num">{m.p99BatchLatencyMs.toFixed(2)} ms</div>
                </div>
                <div className="chart-meta">
                  <span className="chart-legend-item">
                    <span className="legend-line" />
                    p99 latency (ms)
                  </span>
                  <span className="chart-legend-item">
                    <span className="legend-line dashed" />
                    avg latency (ms)
                  </span>
                </div>
              </div>

              <div className="chart-svg-wrap">
                {filteredSamples.length === 0 ? (
                  <div className="chart-empty">Waiting for first SSE telemetry sample…</div>
                ) : (
                  <svg
                    viewBox={`0 0 ${W} ${H}`}
                    width="100%"
                    height="220"
                    role="img"
                    aria-label="Live batch latency line chart"
                  >
                    <defs>
                      <linearGradient id="latencyAreaGrad" x1="0" y1="0" x2="0" y2="1">
                        <stop offset="0%" stopColor="var(--chart-blue)" stopOpacity="0.28" />
                        <stop offset="100%" stopColor="var(--chart-blue)" stopOpacity="0.02" />
                      </linearGradient>
                    </defs>
                    {yTicks.map((tv) => {
                      const y = yFor(tv);
                      return (
                        <g key={tv}>
                          <line
                            x1={padL}
                            y1={y}
                            x2={W - padR}
                            y2={y}
                            stroke="var(--border)"
                            strokeWidth="1"
                          />
                          <text
                            x={padL - 10}
                            y={y + 4}
                            textAnchor="end"
                            fill="var(--text-muted)"
                            fontSize="12"
                          >
                            {tv.toFixed(2)}
                          </text>
                        </g>
                      );
                    })}

                    {areaPath && (
                      <path d={areaPath} fill="url(#latencyAreaGrad)" />
                    )}

                    {filteredSamples.length > 1 && (
                      <>
                        <path
                          d={avgPath}
                          fill="none"
                          stroke="var(--text-muted)"
                          strokeWidth="1.75"
                          strokeDasharray="5 5"
                          strokeLinejoin="round"
                        />
                        <path
                          d={p99Path}
                          fill="none"
                          stroke="var(--chart-blue)"
                          strokeWidth="2.5"
                          strokeLinejoin="round"
                          strokeLinecap="round"
                        />
                      </>
                    )}

                    {lastSample && (
                      <>
                        <circle
                          cx={xFor(filteredSamples.length - 1)}
                          cy={yFor(lastSample.avgMs)}
                          r="3.5"
                          fill="var(--surface)"
                          stroke="var(--text-muted)"
                          strokeWidth="2"
                        />
                        <circle
                          cx={xFor(filteredSamples.length - 1)}
                          cy={yFor(lastSample.p99Ms)}
                          r="5"
                          fill="var(--chart-blue)"
                          stroke="var(--surface)"
                          strokeWidth="2"
                        />
                      </>
                    )}

                    {/* X-axis endpoints */}
                    <text x={padL} y={H - 8} fill="var(--text-muted)" fontSize="12">
                      {formatTimeLabel(filteredSamples[0].ts)}
                    </text>
                    {filteredSamples.length > 1 && (
                      <text x={W - padR} y={H - 8} textAnchor="end" fill="var(--text-muted)" fontSize="12">
                        {formatTimeLabel(filteredSamples[filteredSamples.length - 1].ts)}
                      </text>
                    )}
                    {filteredSamples.length === 1 && (
                      <text x={padL + plotW / 2} y={H - 8} textAnchor="middle" fill="var(--text-muted)" fontSize="12">
                        {formatTimeLabel(filteredSamples[0].ts)} · accumulating live samples…
                      </text>
                    )}
                  </svg>
                )}
              </div>
            </div>
          </div>
        </div>

        <section
          ref={flaggedRef}
          className="surface-card"
          aria-label="Recent flagged anomalies"
        >
          <div className="table-header-bar">
            <h2 className="table-header-title">Flagged events</h2>
            <span className="table-header-sub">
              decision_function &lt; 0.0 · latest {state.flagged.length} of {m.totalFlagged.toLocaleString()}
            </span>
          </div>

          {state.flagged.length === 0 ? (
            <div style={{ padding: '28px', color: 'var(--text-muted)', fontSize: 15 }}>
              No anomalies flagged yet. Replay more batches to stream telemetry through the model.
            </div>
          ) : (
            <div className="table-wrap">
              <table className="clean-table">
                <thead>
                  <tr>
                    <th className="right">Event idx</th>
                    <th className="right">Batch</th>
                    <th>Key (node | service)</th>
                    <th className="right">CPU (%)</th>
                    <th className="right">Memory (%)</th>
                    <th className="right">Latency (ms)</th>
                    <th className="right">Status</th>
                    <th className="right">Score</th>
                    <th className="right">Baseline</th>
                  </tr>
                </thead>
                <tbody>
                  {state.flagged.slice(0, 20).map((ev) => (
                    <tr key={`${ev.batchId}-${ev.eventIndex}`}>
                      <td className="right num">{ev.eventIndex.toLocaleString()}</td>
                      <td className="right num">#{ev.batchId}</td>
                      <td>{ev.keyName}</td>
                      <td className="right num">{ev.cpu.toFixed(2)}</td>
                      <td className="right num">{ev.mem.toFixed(2)}</td>
                      <td className="right num">{ev.latency.toFixed(2)}</td>
                      <td className="right num">
                        {ev.statusCode >= 400 ? (
                          <span className="err-chip">{ev.statusCode}</span>
                        ) : (
                          ev.statusCode
                        )}
                      </td>
                      <td className="right num" style={{ color: 'var(--status-err)', fontWeight: 600 }}>
                        {ev.score.toFixed(5)}
                      </td>
                      <td className="right num">v{ev.baselineVersionId}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </section>
      </section>
    </>
  );
}
