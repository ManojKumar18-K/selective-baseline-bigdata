import { useEffect, useRef, useState } from 'react';
import type { AppState, BatchDetailResponse, CellStatus, RepairStrategy, VerificationResponse, VerifyStatus } from './types';

interface Props {
  state: AppState;
  busy: boolean;
  onRunRepair: (strategy: RepairStrategy, count: number) => Promise<void>;
  onReset: () => Promise<void>;
  demoMode?: boolean;
  demoBatchDetails?: Record<string, BatchDetailResponse>;
  demoVerifyStandard?: VerificationResponse | null;
  demoVerifyAudit?: VerificationResponse | null;
}

const FEATURES = ['CPU usage', 'Memory usage', 'Latency (ms)'];

function statusClass(status: CellStatus): string {
  switch (status) {
    case 'PROVEN_UNCHANGED':
      return 'pattern-proven';
    case 'RESCORED':
      return 'pattern-rescored';
    case 'DECISION_FLIPPED':
      return 'pattern-flipped';
    default:
      return 'pattern-not-touched';
  }
}

function badgeClass(status: CellStatus): string {
  switch (status) {
    case 'PROVEN_UNCHANGED':
      return 'badge proven';
    case 'RESCORED':
      return 'badge rescored';
    case 'DECISION_FLIPPED':
      return 'badge flipped';
    default:
      return 'badge';
  }
}

function statusLabel(status: CellStatus): string {
  switch (status) {
    case 'PROVEN_UNCHANGED':
      return 'proven unchanged';
    case 'RESCORED':
      return 'rescored';
    case 'DECISION_FLIPPED':
      return 'decision flipped';
    default:
      return 'not touched';
  }
}

function fmt(n: number | null | undefined, digits = 4): string {
  if (n === null || n === undefined || !Number.isFinite(n)) return 'inf';
  return n.toFixed(digits);
}

function hypergeometricCatchProb(total: number, forged: number, samples: number): number {
  if (total <= 0 || forged <= 0 || samples <= 0) return 0;
  if (samples > total - forged) return 1;
  let miss = 1;
  for (let i = 0; i < samples; i++) {
    miss *= (total - forged - i) / (total - i);
  }
  return 1 - miss;
}

export function RepairView({
  state,
  busy,
  onRunRepair,
  onReset,
  demoMode = false,
  demoBatchDetails,
  demoVerifyStandard = null,
  demoVerifyAudit = null,
}: Props) {
  const [strategy, setStrategy] = useState<RepairStrategy>('SAFE_RANGE');
  const [count, setCount] = useState<number>(120);
  const [selectedBatchId, setSelectedBatchId] = useState<number | null>(null);
  const [detail, setDetail] = useState<BatchDetailResponse | null>(null);
  const [detailError, setDetailError] = useState<string | null>(null);
  const [selectedKeyIdx, setSelectedKeyIdx] = useState<number>(0);
  const [verifyReport, setVerifyReport] = useState<VerificationResponse | null>(null);
  const [verifyBusy, setVerifyBusy] = useState(false);
  const cellRefs = useRef<(HTMLButtonElement | null)[]>([]);

  const tape = state.tape;

  // Clear or update verify report when external recorded frame changes in demo mode
  useEffect(() => {
    if (demoMode && verifyReport) {
      if (verifyReport.mode === 'spot') {
        setVerifyReport(demoVerifyStandard ?? null);
      } else {
        const next = verifyReport.mode === 'audit' ? demoVerifyAudit : demoVerifyStandard;
        setVerifyReport(next ?? null);
      }
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [demoMode, demoVerifyStandard, demoVerifyAudit]);

  const runVerify = async (mode: 'standard' | 'audit' | 'spot') => {
    if (demoMode) {
      const baseRec = mode === 'audit' ? demoVerifyAudit : demoVerifyStandard;
      if (mode === 'spot' && baseRec) {
        const pool = Math.max(baseRec.entriesChecked, 1);
        const sampled = Math.min(pool, Math.max(8, Math.ceil(pool * 0.05)));
        const forged10 = Math.max(1, Math.ceil(pool * 0.1));
        const prob = hypergeometricCatchProb(pool, forged10, sampled);
        setVerifyReport({
          ...baseRec,
          mode: 'spot',
          status: baseRec.status === 'PASS' ? 'SPOT_AUDITED' : baseRec.status,
          spotSampledEntries: sampled,
          spotPoolEntries: pool,
          spotDetectionProb10PctForgery: prob,
          verifyTimeMs: Math.max(baseRec.verifyTimeMs, Number((baseRec.verifyTimeMs * 1.4).toFixed(2))),
          recoveryNotes: [
            ...baseRec.recoveryNotes,
            `Recorded demo preview: ${sampled}/${pool} entries sampled (P(catch 10% forged) = ${(prob * 100).toFixed(1)}%). Run locally for live SHA-256-seeded rescoring.`,
          ],
        });
        return;
      }
      setVerifyReport(
        baseRec ?? {
          status: 'NOT_CHECKABLE',
          mode,
          chainValid: true,
          tailAnchorValid: true,
          modelHashesValid: true,
          certificatesChecked: 0,
          entriesChecked: 0,
          notCheckableCount: 0,
          latestCertificateHash: null,
          latestSequence: 0,
          verifyTimeMs: 0,
          failures: [],
          recoveryNotes: ['Run a repair step first to record a certificate.'],
          perBatch: [],
        }
      );
      return;
    }
    setVerifyBusy(true);
    try {
      const url = mode === 'spot' ? '/api/verify?mode=spot&rate=0.05' : `/api/verify?mode=${mode}`;
      const res = await fetch(url, { method: 'POST' });
      const data = (await res.json()) as VerificationResponse;
      setVerifyReport(data);
    } catch (err) {
      setVerifyReport({
        status: 'FAIL',
        mode,
        chainValid: false,
        tailAnchorValid: false,
        modelHashesValid: false,
        certificatesChecked: 0,
        entriesChecked: 0,
        notCheckableCount: 0,
        latestCertificateHash: null,
        latestSequence: 0,
        verifyTimeMs: 0,
        failures: [String(err)],
        recoveryNotes: [],
        perBatch: [],
      });
    } finally {
      setVerifyBusy(false);
    }
  };

  const verifyByBatch = new Map<number, { status: VerifyStatus; reason: string }>();
  if (verifyReport) {
    for (const pb of verifyReport.perBatch) {
      verifyByBatch.set(pb.batchId, { status: pb.status, reason: pb.reason });
    }
  }

  useEffect(() => {
    if (tape.length === 0) {
      setSelectedBatchId(null);
      return;
    }
    if (selectedBatchId !== null && tape.some((t) => t.batchId === selectedBatchId)) {
      return;
    }
    const preferred =
      tape.find((t) => t.status === 'DECISION_FLIPPED') ||
      tape.find((t) => t.status === 'RESCORED') ||
      tape.find((t) => t.status === 'PROVEN_UNCHANGED') ||
      tape[0];
    setSelectedBatchId(preferred.batchId);
  }, [tape, selectedBatchId]);

  useEffect(() => {
    if (selectedBatchId === null) {
      setDetail(null);
      return;
    }
    if (demoMode && demoBatchDetails) {
      const rec = demoBatchDetails[String(selectedBatchId)] ?? null;
      setDetail(rec);
      setDetailError(rec ? null : `Batch #${selectedBatchId} was evicted before the final recorded snapshot.`);
      setSelectedKeyIdx(0);
      return;
    }
    let cancelled = false;
    setDetailError(null);
    fetch(`/api/batch/${selectedBatchId}`)
      .then((res) => {
        if (!res.ok) throw new Error(`HTTP ${res.status}`);
        return res.json() as Promise<BatchDetailResponse>;
      })
      .then((data) => {
        if (!cancelled) {
          setDetail(data);
          setSelectedKeyIdx(0);
        }
      })
      .catch((err) => {
        if (!cancelled) setDetailError(String(err));
      });
    return () => {
      cancelled = true;
    };
  }, [selectedBatchId, state.lastRepair?.timestampMs, demoMode, demoBatchDetails]);

  const handleTapeKeyDown = (e: React.KeyboardEvent, idx: number) => {
    if (e.key === 'ArrowRight' && idx < tape.length - 1) {
      e.preventDefault();
      setSelectedBatchId(tape[idx + 1].batchId);
      cellRefs.current[idx + 1]?.focus();
    } else if (e.key === 'ArrowLeft' && idx > 0) {
      e.preventDefault();
      setSelectedBatchId(tape[idx - 1].batchId);
      cellRefs.current[idx - 1]?.focus();
    } else if (e.key === 'Home' && tape.length > 0) {
      e.preventDefault();
      setSelectedBatchId(tape[0].batchId);
      cellRefs.current[0]?.focus();
    } else if (e.key === 'End' && tape.length > 0) {
      e.preventDefault();
      setSelectedBatchId(tape[tape.length - 1].batchId);
      cellRefs.current[tape.length - 1]?.focus();
    }
  };

  const lr = state.lastRepair;
  const activeKey = detail && detail.keys[selectedKeyIdx] ? detail.keys[selectedKeyIdx] : null;

  return (
    <>
      <div className="section-header">
        <div>
          <h1 className="section-title">Lineage-Guided Repair Tape</h1>
          <p className="section-subtitle">
            Retained micro-batches ({tape.length} × {state.metrics.batchSize} events). Use arrow keys to step across cells.
          </p>
        </div>
        <div className="controls-row">
          <select
            aria-label="Repair strategy"
            className="select-input"
            value={strategy}
            onChange={(e) => setStrategy(e.target.value as RepairStrategy)}
          >
            <option value="SAFE_RANGE">SAFE_RANGE</option>
            <option value="DIRECTIONAL_SAFE_RANGE">DIRECTIONAL_SAFE_RANGE (P1)</option>
            <option value="BUCKETED_SAFE_RANGE">BUCKETED_SAFE_RANGE (P2)</option>
            <option value="FLAG_INVARIANT_PARTIAL">FLAG_INVARIANT_PARTIAL (P3)</option>
            <option value="MATCHING_KEYS">MATCHING_KEYS</option>
            <option value="FULL_REPLAY">FULL_REPLAY</option>
          </select>
          <select
            aria-label="Confirmation batch size"
            className="select-input"
            value={count}
            onChange={(e) => setCount(Number(e.target.value))}
          >
            <option value={40}>40 confirmations</option>
            <option value={120}>120 confirmations</option>
            <option value={300}>300 confirmations</option>
          </select>
          <button className="btn btn-primary" disabled={busy} onClick={() => onRunRepair(strategy, count)}>
            {busy ? 'Repairing…' : 'Run repair'}
          </button>
          <button className="btn" disabled={busy || verifyBusy} onClick={() => runVerify('standard')}>
            {verifyBusy ? 'Verifying…' : 'Verify repair'}
          </button>
          <button className="btn" disabled={busy || verifyBusy} onClick={() => runVerify('spot')}>
            Spot-check (5%)
          </button>
          <button className="btn" disabled={busy || verifyBusy} onClick={() => runVerify('audit')}>
            Audit (full rescore)
          </button>
          <button className="btn" disabled={busy} onClick={onReset}>
            Reset stream
          </button>
        </div>
      </div>

      <div className="metrics-strip">
        <div className="metric-cell">
          <div className="metric-label">Last strategy</div>
          <div className="metric-value accent">{lr.strategy ?? '—'}</div>
          <div className="metric-note">
            {lr.baselineVersionId !== undefined ? `baseline v${lr.baselineVersionId}` : 'no repair run yet'}
          </div>
        </div>
        <div className="metric-cell">
          <div className="metric-label">Repair time (ms)</div>
          <div className="metric-value">{lr.repairTimeMs !== undefined ? lr.repairTimeMs.toFixed(2) : '—'}</div>
          <div className="metric-note">
            {lr.admittedRemoved ?? 0} admitted removed / {lr.confirmationsReceived ?? 0} conf
          </div>
        </div>
        <div className="metric-cell">
          <div className="metric-label">Touched pair skip (%)</div>
          <div className="metric-value accent">
            {lr.touchedSkipPct !== undefined ? lr.touchedSkipPct.toFixed(1) : '—'}
          </div>
          <div className="metric-note">
            {lr.pairsSkipped ?? 0} skipped / {lr.pairsChecked ?? 0} checked
          </div>
        </div>
        <div className="metric-cell">
          <div className="metric-label">Overall row skip (%)</div>
          <div className="metric-value">
            {lr.overallRowSkipPct !== undefined ? lr.overallRowSkipPct.toFixed(1) : '—'}
          </div>
          <div className="metric-note">
            {lr.rowsRescored ?? 0} rescored / {lr.rowsTotal ?? 0} total
          </div>
        </div>
        <div className="metric-cell">
          <div className="metric-label">Batches rescored</div>
          <div className="metric-value amber">{lr.batchesRescored ?? 0}</div>
          <div className="metric-note">
            {lr.batchesProvenUnchanged ?? 0} proven unchanged · {lr.batchesNotTouched ?? 0} untouched
          </div>
        </div>
        <div className="metric-cell">
          <div className="metric-label">Decision flips</div>
          <div className={`metric-value ${(lr.decisionFlips ?? 0) > 0 ? 'red' : ''}`}>
            {lr.decisionFlips ?? 0}
          </div>
          <div className="metric-note">{lr.batchesFlipped ?? 0} batches flipped</div>
        </div>
      </div>

      {verifyReport && (
        <div
          className={`state-banner ${verifyReport.status === 'FAIL' ? 'error' : ''}`}
          role="status"
          style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 16, flexWrap: 'wrap' }}
        >
          <div>
            <strong>
              {verifyReport.status === 'PASS'
                ? 'PASS (consistent)'
                : verifyReport.status === 'SPOT_AUDITED'
                ? 'SPOT_AUDITED (probabilistic)'
                : verifyReport.status === 'AUDITED'
                ? 'AUDITED (independently rescored)'
                : verifyReport.status === 'NOT_CHECKABLE'
                ? 'NOT_CHECKABLE (evicted batches)'
                : verifyReport.status === 'RECOVERY_NEEDED'
                ? 'RECOVERY_NEEDED'
                : 'FAIL'}
            </strong>{' '}
            · {verifyReport.certificatesChecked} certs · {verifyReport.entriesChecked} entries
            {verifyReport.status === 'SPOT_AUDITED' &&
              verifyReport.spotSampledEntries !== undefined &&
              verifyReport.spotPoolEntries !== undefined &&
              ` · sampled ${verifyReport.spotSampledEntries}/${verifyReport.spotPoolEntries}`}{' '}
            · {verifyReport.verifyTimeMs.toFixed(2)} ms · chain {verifyReport.chainValid ? 'ok' : 'broken'} · anchor{' '}
            {verifyReport.tailAnchorValid ? 'ok' : 'invalid'} · models {verifyReport.modelHashesValid ? 'ok' : 'mismatch'}
            {verifyReport.failures.length > 0 && (
              <div style={{ marginTop: 6, fontSize: 13 }}>{verifyReport.failures.slice(0, 3).join(' | ')}</div>
            )}
            {verifyReport.recoveryNotes.length > 0 && (
              <div style={{ marginTop: 6, fontSize: 13 }}>{verifyReport.recoveryNotes.join(' | ')}</div>
            )}
          </div>
          <span className="num" style={{ fontSize: 12 }}>
            {verifyReport.latestCertificateHash
              ? `head ${verifyReport.latestCertificateHash.slice(0, 12)}`
              : ''}
          </span>
        </div>
      )}

      <section className="panel" aria-label="Retained micro-batch repair tape">
        <div className="panel-header">
          <span className="panel-title">Retained Batch Tape</span>
          <div className="tape-legend">
            <span className="legend-item">
              <span className="legend-swatch pattern-not-touched" />
              Not touched
            </span>
            <span className="legend-item">
              <span className="legend-swatch pattern-proven" />
              Proven unchanged
            </span>
            <span className="legend-item">
              <span className="legend-swatch pattern-rescored" />
              Rescored
            </span>
            <span className="legend-item">
              <span className="legend-swatch pattern-flipped" />
              Decision flipped
            </span>
          </div>
        </div>
        <div className="tape-container">
          {tape.length === 0 ? (
            <div className="state-banner">No retained micro-batches yet.</div>
          ) : (
            <>
              <div className="tape-grid" role="listbox" aria-label="Retained batches">
                {tape.map((cell, idx) => {
                  const selected = cell.batchId === selectedBatchId;
                  const vb = verifyByBatch.get(cell.batchId);
                  const vTag = vb ? ` · ${vb.status}` : '';
                  const vMarker = vb
                    ? vb.status === 'FAIL'
                      ? '!'
                      : vb.status === 'AUDITED'
                      ? 'A'
                      : vb.status === 'SPOT_AUDITED'
                      ? 'S'
                      : vb.status === 'PASS'
                      ? 'P'
                      : '?'
                    : '';
                  return (
                    <button
                      key={cell.batchId}
                      ref={(el) => {
                        cellRefs.current[idx] = el;
                      }}
                      type="button"
                      role="option"
                      aria-selected={selected}
                      aria-label={`Batch ${cell.batchId}, ${statusLabel(cell.status)}, ${cell.flips} flips${vTag}`}
                      title={`Batch #${cell.batchId} · ${statusLabel(cell.status)} · keys=${cell.keyCount} · flips=${cell.flips}${vTag}${vb ? ` (${vb.reason})` : ''}`}
                      className={`tape-cell ${statusClass(cell.status)} ${selected ? 'selected' : ''}`}
                      style={
                        vb?.status === 'FAIL'
                          ? { outline: '2px solid var(--red)', outlineOffset: '1px' }
                          : undefined
                      }
                      onClick={() => setSelectedBatchId(cell.batchId)}
                      onKeyDown={(e) => handleTapeKeyDown(e, idx)}
                    >
                      {vMarker || (cell.flips > 0 ? cell.flips : cell.batchId % 8 === 0 ? cell.batchId : '')}
                    </button>
                  );
                })}
              </div>
              <div className="tape-axis">
                <span>batch #{tape[0].batchId} (oldest retained)</span>
                <span>batch #{tape[tape.length - 1].batchId} (newest)</span>
              </div>
            </>
          )}
        </div>
      </section>

      {detailError && <div className="state-banner error">Failed to load batch detail: {detailError}</div>}
      {detail && (
        <section className="panel" aria-label="Selected batch safe-range calculation">
          <div className="panel-header">
            <span className="panel-title">
              Batch #{detail.batchId} · {detail.size} events · initial baseline v{detail.initialBaselineVersionId}
            </span>
            <span className={badgeClass(detail.status)}>
              {statusLabel(detail.status)}
              {detail.flips > 0 ? ` (${detail.flips} flips)` : ''}
            </span>
          </div>

          {activeKey && (
            <div>
              <div style={{ padding: '12px 14px 0', display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 8 }}>
                <span className="num" style={{ fontWeight: 600 }}>
                  {activeKey.keyName} ({activeKey.rowCount} rows · last scored at v{activeKey.versionUsed})
                </span>
                <span className={badgeClass(activeKey.status)}>
                  {statusLabel(activeKey.status)}
                </span>
              </div>
              <div className="inequality-grid">
                {[0, 1, 2].map((f) => {
                  const safe = activeKey.featureSafe[f];
                  const touched = activeKey.status !== 'NOT_TOUCHED';
                  return (
                    <div key={f} className="ineq-box">
                      <div className="ineq-head">
                        <strong style={{ fontSize: 12 }}>{FEATURES[f]}</strong>
                        {touched ? (
                          <span className={safe ? 'badge proven' : 'badge rescored'}>
                            {safe ? 'SAFE' : 'UNSAFE'}
                          </span>
                        ) : (
                          <span className="badge">not checked</span>
                        )}
                      </div>
                      <div className="ineq-formula">
                        <div>
                          old μ={fmt(activeKey.meanUsed[f], 4)} σ={fmt(activeKey.stdUsed[f], 4)}
                        </div>
                        <div>
                          new μ={touched ? fmt(activeKey.meanNew[f], 4) : '—'} σ={touched ? fmt(activeKey.stdNew[f], 4) : '—'}
                        </div>
                        <div>
                          m={fmt(activeKey.m[f], 5)} · Z={fmt(activeKey.zMax[f], 3)}
                        </div>
                        <div style={{ marginTop: 4, color: 'var(--text)' }}>
                          {touched
                            ? `|Δμ| + Z|Δσ| + g = ${fmt(activeKey.lhs[f] + activeKey.guard[f], 6)} ${safe ? '<' : '≥'} m·σ_new = ${fmt(activeKey.rhs[f], 6)}`
                            : 'key unchanged in latest repair'}
                        </div>
                      </div>
                    </div>
                  );
                })}
              </div>
            </div>
          )}

          <div className="table-wrap">
            <table className="data-table">
              <thead>
                <tr>
                  <th>Key (node | service)</th>
                  <th>Status</th>
                  <th className="right">Rows</th>
                  <th className="right">Last ver</th>
                  <th className="right">m (CPU)</th>
                  <th className="right">m (Mem)</th>
                  <th className="right">m (Lat)</th>
                  <th className="right">Flips</th>
                </tr>
              </thead>
              <tbody>
                {detail.keys.slice(0, 24).map((k, idx) => (
                  <tr
                    key={k.keyId}
                    onClick={() => setSelectedKeyIdx(idx)}
                    style={{
                      cursor: 'pointer',
                      background: idx === selectedKeyIdx ? 'var(--accent-tint)' : undefined,
                    }}
                  >
                    <td className="num">{k.keyName}</td>
                    <td>
                      <span className={badgeClass(k.status)}>{statusLabel(k.status)}</span>
                    </td>
                    <td className="right num">{k.rowCount}</td>
                    <td className="right num">v{k.versionUsed}</td>
                    <td className="right num">{fmt(k.m[0], 5)}</td>
                    <td className="right num">{fmt(k.m[1], 5)}</td>
                    <td className="right num">{fmt(k.m[2], 5)}</td>
                    <td className="right num">{k.flips}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </section>
      )}
    </>
  );
}
