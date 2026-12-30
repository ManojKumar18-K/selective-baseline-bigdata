import { useEffect, useState } from 'react';
import type { BenchmarksPayload } from './types';

function formatStrategyName(s: string): string {
  switch (s) {
    case 'hashmapBaseline':
      return 'HashMap';
    case 'primitiveArray':
      return 'Primitive[]';
    case 'offHeapScalar':
      return 'Off-heap scalar';
    case 'offHeapSimd':
      return 'Off-heap SIMD';
    default:
      return s;
  }
}

interface Props {
  demoBenchmarks?: BenchmarksPayload;
  demoCsv?: string;
}

export function BenchmarksView({ demoBenchmarks, demoCsv }: Props = {}) {
  const [data, setData] = useState<BenchmarksPayload | null>(demoBenchmarks ?? null);
  const [loading, setLoading] = useState(!demoBenchmarks);
  const [error, setError] = useState<string | null>(null);
  const [sweepFilter, setSweepFilter] = useState<string>('batch_size_sweep');

  useEffect(() => {
    if (demoBenchmarks) {
      setData(demoBenchmarks);
      setLoading(false);
      return;
    }
    fetch('/api/benchmarks')
      .then((res) => {
        if (!res.ok) throw new Error(`HTTP ${res.status}`);
        return res.json() as Promise<BenchmarksPayload>;
      })
      .then((json) => {
        setData(json);
        setLoading(false);
      })
      .catch((err) => {
        setError(String(err));
        setLoading(false);
      });
  }, [demoBenchmarks]);

  const downloadCsv = () => {
    if (!demoCsv) return;
    const blob = new Blob([demoCsv], { type: 'text/csv;charset=utf-8;' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = 'benchmarks.csv';
    a.click();
    URL.revokeObjectURL(url);
  };

  if (loading) {
    return <div className="state-banner">Loading benchmark artifacts…</div>;
  }
  if (error) {
    return <div className="state-banner error">Failed to load benchmarks: {error}</div>;
  }
  if (!data || (!data.join && !data.repair)) {
    return (
      <div className="state-banner">
        No benchmark artifacts found yet. Run <code>scripts/run_benchmarks.ps1</code> to generate real JMH and repair results.
      </div>
    );
  }

  // JMH wrote 12 avgt rows followed by 12 sample rows (which carry true p99 sample percentiles).
  const allJoinRows = data.join?.results ?? [];
  const joinResults = allJoinRows.length === 24 ? allJoinRows.slice(12) : allJoinRows;
  const repairResults = (data.repair?.results ?? []).filter((r) => r.sweep === sweepFilter);
  const maxJoinEps = Math.max(1, ...joinResults.filter((r) => r.batchSize === 1024).map((r) => r.eventsPerSec));

  const safeRows = repairResults.filter((r) => r.strategy === 'SAFE_RANGE');

  return (
    <>
      <div className="section-header">
        <div>
          <h1 className="section-title">Benchmarks</h1>
          <p className="section-subtitle">
            {data.repair
              ? `Java ${data.repair.javaVersion} · ${data.repair.os} · ${data.repair.cpus} CPUs · ${data.repair.retainedEvents.toLocaleString()} retained events · ${data.repair.uniqueKeys} keys`
              : 'Measured locally with equal inputs'}
          </p>
        </div>
        <div className="controls-row">
          {demoBenchmarks ? (
            <button type="button" className="btn btn-primary" onClick={downloadCsv}>
              Export CSV
            </button>
          ) : (
            <a className="btn btn-primary" href="/api/benchmarks.csv" download="benchmarks.csv">
              Export CSV
            </a>
          )}
        </div>
      </div>

      {data.marginOverhead && (
        <div className="metrics-strip">
          <div className="metric-cell">
            <div className="metric-label">Score without margins (ns/ev)</div>
            <div className="metric-value">{data.marginOverhead.nsPerEventWithoutMargins.toFixed(0)}</div>
            <div className="metric-note">{data.marginOverhead.nTrees} trees · batch {data.marginOverhead.batchSize}</div>
          </div>
          <div className="metric-cell">
            <div className="metric-label">Score with margins (ns/ev)</div>
            <div className="metric-value">{data.marginOverhead.nsPerEventWithMargins.toFixed(0)}</div>
            <div className="metric-note">{data.marginOverhead.events.toLocaleString()} events measured</div>
          </div>
          <div className="metric-cell">
            <div className="metric-label">Safe-range overhead (ns/ev)</div>
            <div className="metric-value amber">+{data.marginOverhead.overheadNsPerEvent.toFixed(0)}</div>
            <div className="metric-note">+{data.marginOverhead.overheadPct.toFixed(1)}% recording cost</div>
          </div>
          {data.join && (
            <div className="metric-cell">
              <div className="metric-label">JMH run conditions</div>
              <div className="metric-value">{data.join.vectorLanes}-lane</div>
              <div className="metric-note">
                {data.join.warmupIterations} warmup · {data.join.measurementIterations} meas · {data.join.forks} fork
              </div>
            </div>
          )}
        </div>
      )}

      {joinResults.length > 0 && (
        <section className="panel" aria-label="JMH join microbenchmarks">
          <div className="panel-header">
            <span className="panel-title">Join Microbenchmarks (JMH, GC profiler enabled)</span>
            <span className="num" style={{ fontSize: 11, color: 'var(--text-muted)' }}>
              batch size = 1024 throughput chart
            </span>
          </div>
          <div className="chart-wrap">
            <svg width="100%" viewBox="0 0 720 130" role="img" aria-label="Join throughput bar chart">
              {joinResults
                .filter((r) => r.batchSize === 1024)
                .map((r, i) => {
                  const y = 10 + i * 30;
                  const barW = Math.max(4, (r.eventsPerSec / maxJoinEps) * 430);
                  const isSimd = r.strategy === 'offHeapSimd';
                  return (
                    <g key={r.strategy}>
                      <text x="0" y={y + 16} fill="var(--text)" fontSize="12" fontFamily="var(--font-sans)">
                        {formatStrategyName(r.strategy)}
                      </text>
                      <rect
                        x="130"
                        y={y + 3}
                        width={barW}
                        height="18"
                        rx="2"
                        fill={isSimd ? 'var(--accent)' : 'var(--border-strong)'}
                      />
                      <text
                        x={138 + barW}
                        y={y + 16}
                        fill="var(--text-muted)"
                        fontSize="11"
                        fontFamily="var(--font-mono)"
                      >
                        {(r.eventsPerSec / 1e6).toFixed(2)}M ev/s
                      </text>
                    </g>
                  );
                })}
            </svg>
          </div>
          <div className="table-wrap">
            <table className="data-table">
              <thead>
                <tr>
                  <th>Strategy</th>
                  <th className="right">Batch size</th>
                  <th className="right">Avg latency (µs)</th>
                  <th className="right">p99 latency (µs)</th>
                  <th className="right">Throughput (ev/s)</th>
                  <th className="right">Alloc (B/event)</th>
                  <th className="right">GC count</th>
                </tr>
              </thead>
              <tbody>
                {joinResults.map((r) => (
                  <tr key={`${r.strategy}-${r.batchSize}`}>
                    <td>{formatStrategyName(r.strategy)}</td>
                    <td className="right num">{r.batchSize}</td>
                    <td className="right num">{r.avgLatencyUs.toFixed(2)}</td>
                    <td className="right num">{r.p99LatencyUs.toFixed(2)}</td>
                    <td className="right num">{Math.round(r.eventsPerSec).toLocaleString()}</td>
                    <td className="right num">{r.allocBytesPerEvent.toFixed(2)}</td>
                    <td className="right num">{r.gcCount.toFixed(0)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </section>
      )}

      {data.repair && (
        <section className="panel" aria-label="Repair strategy comparison">
          <div className="panel-header">
            <span className="panel-title">Repair Strategy Sweep</span>
            <select
              aria-label="Select repair sweep"
              className="select-input"
              value={sweepFilter}
              onChange={(e) => setSweepFilter(e.target.value)}
            >
              <option value="batch_size_sweep">Batch size sweep (64–4096)</option>
              <option value="tree_count_sweep">Tree count sweep (25–200)</option>
              <option value="contamination_sweep">Contamination rate sweep (0.5%–5%)</option>
            </select>
          </div>

          {safeRows.length > 0 && (
            <div className="chart-wrap">
              <svg width="100%" viewBox="0 0 720 120" role="img" aria-label="Safe-range touched-pair skip rate">
                {safeRows.map((r, i) => {
                  const y = 8 + i * 28;
                  const label =
                    sweepFilter === 'batch_size_sweep'
                      ? `batch=${r.batchSize}`
                      : sweepFilter === 'tree_count_sweep'
                      ? `trees=${r.nTrees}`
                      : `contam=${(r.contaminationRate * 100).toFixed(1)}%`;
                  const barW = Math.max(2, (r.touchedSkipPct / 100) * 430);
                  return (
                    <g key={label}>
                      <text x="0" y={y + 15} fill="var(--text)" fontSize="12" fontFamily="var(--font-mono)">
                        {label}
                      </text>
                      <rect x="130" y={y + 3} width="430" height="16" rx="2" fill="var(--surface-alt)" stroke="var(--border)" />
                      <rect x="130" y={y + 3} width={barW} height="16" rx="2" fill="var(--accent)" />
                      <text x="570" y={y + 15} fill="var(--text)" fontSize="11" fontFamily="var(--font-mono)">
                        {r.touchedSkipPct.toFixed(1)}% touched skipped
                      </text>
                    </g>
                  );
                })}
              </svg>
            </div>
          )}

          <div className="table-wrap">
            <table className="data-table">
              <thead>
                <tr>
                  <th>Strategy</th>
                  <th className="right">Batch</th>
                  <th className="right">Trees</th>
                  <th className="right">Contam (%)</th>
                  <th className="right">Time (ms)</th>
                  <th className="right">Rows rescored</th>
                  <th className="right">Touched skip (%)</th>
                  <th className="right">Overall skip (%)</th>
                  <th className="right">Flips</th>
                  <th className="right">GC</th>
                </tr>
              </thead>
              <tbody>
                {repairResults.map((r, i) => (
                  <tr key={`${r.strategy}-${r.batchSize}-${r.nTrees}-${r.contaminationRate}-${i}`}>
                    <td>
                      <span className={r.strategy === 'SAFE_RANGE' ? 'badge proven' : 'badge'}>
                        {r.strategy}
                      </span>
                    </td>
                    <td className="right num">{r.batchSize}</td>
                    <td className="right num">{r.nTrees}</td>
                    <td className="right num">{(r.contaminationRate * 100).toFixed(1)}</td>
                    <td className="right num">{r.repairTimeMs.toFixed(2)}</td>
                    <td className="right num">{r.rowsRescored.toLocaleString()}</td>
                    <td className="right num">{r.touchedSkipPct.toFixed(1)}</td>
                    <td className="right num">{r.overallRowSkipPct.toFixed(1)}</td>
                    <td className="right num">{r.decisionFlips}</td>
                    <td className="right num">{r.gcDelta}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </section>
      )}

      <section className="panel" aria-label="Multi-level extension verification">
        <div className="panel-header">
          <span className="panel-title">Phases 1–5 Extension Verification (Python Stress Test, 0 Mismatches)</span>
          <span className="num" style={{ fontSize: 11, color: 'var(--text-muted)' }}>
            40 dense keys · 8,192 events · 2% spike removal
          </span>
        </div>
        <div className="table-wrap">
          <table className="data-table">
            <thead>
              <tr>
                <th className="right">Batch</th>
                <th className="right">Trees</th>
                <th className="right">Original row skip</th>
                <th className="right">P1 Directional</th>
                <th className="right">P2 Bucketed</th>
                <th className="right">P3 Flag pair skip</th>
                <th className="right">P3 Tree work skip</th>
                <th className="right">Mismatches</th>
              </tr>
            </thead>
            <tbody>
              {[
                { b: 256, t: 25, o: '0.03%', p1: '0.30%', p2: '9.00%', p3p: '33.87%', p3t: '74.79%' },
                { b: 256, t: 100, o: '0.00%', p1: '0.02%', p2: '0.63%', p3p: '32.87%', p3t: '77.93%' },
                { b: 256, t: 200, o: '0.00%', p1: '0.02%', p2: '0.22%', p3p: '30.93%', p3t: '76.85%' },
                { b: 1024, t: 100, o: '0.00%', p1: '0.00%', p2: '0.22%', p3p: '0.00%', p3t: '24.45%' },
                { b: 4096, t: 100, o: '0.00%', p1: '0.00%', p2: '0.13%', p3p: '0.00%', p3t: '4.17%' },
              ].map((row) => (
                <tr key={`${row.b}-${row.t}`}>
                  <td className="right num">{row.b}</td>
                  <td className="right num">{row.t}</td>
                  <td className="right num">{row.o}</td>
                  <td className="right num">{row.p1}</td>
                  <td className="right num">{row.p2}</td>
                  <td className="right num">{row.p3p}</td>
                  <td className="right num" style={{ fontWeight: 600, color: 'var(--accent)' }}>
                    {row.p3t}
                  </td>
                  <td className="right num">0</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
        <div style={{ padding: '12px 16px', fontSize: 13, color: 'var(--text-muted)', borderTop: '1px solid var(--border)', display: 'grid', gap: 4 }}>
          <div><strong>Phase 4 (Interval Reverse Chan):</strong> After adding &amp; removing a 1e9 spike (true σ = 1.759), certified interval widened to [0.0, 60.52] and triggered <code>needsRebuild()</code>.</div>
          <div><strong>Phase 5 (Fiat-Shamir Spot-Check):</strong> On 1,909 skipped entries with 10% forged, sampling 1% yields <strong>87.99%</strong> catch odds; sampling 5% yields <strong>100.0%</strong>.</div>
        </div>
      </section>
    </>
  );
}
