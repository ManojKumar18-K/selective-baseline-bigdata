export function AboutView() {
  return (
    <>
      <section className="section-stack">
        <h1 className="page-heading">About this system</h1>
        <div className="tinted-grid">
          <article className="tinted-card lavender">
            <div>
              <h2 className="tinted-title">The problem</h2>
              <p className="tinted-desc" style={{ marginTop: 10 }}>
                Subtle or early-drift cloud anomalies slip past live scoring and poison per-key baselines, hiding later incidents. When late confirmations arrive, naive full replay rescores the entire retained window.
              </p>
            </div>
          </article>

          <article className="tinted-card mist">
            <div>
              <h2 className="tinted-title">Safe-range repair</h2>
              <p className="tinted-desc" style={{ marginTop: 10 }}>
                Every tree path records the minimum margin <strong>m</strong> to its nearest split threshold and max <strong>|z|</strong>. Slices where baseline shifts stay inside <strong>m · σ_new</strong> are provably unchanged and skipped — zero mismatches vs full replay.
              </p>
            </div>
          </article>

          <article className="tinted-card lime">
            <div>
              <h2 className="tinted-title">Binary certificates</h2>
              <p className="tinted-desc" style={{ marginTop: 10 }}>
                Each repair writes a compact SHA-256 hash-chained <strong>SBRC-v1</strong> binary certificate (191 B/entry) with full reverse-Chan before/after stats and bulk per-batch score hashes, verified independently in standard or audit mode.
              </p>
            </div>
          </article>
        </div>
      </section>

      <section className="surface-card">
        <div className="table-header-bar">
          <h2 className="table-header-title">Architecture pipeline</h2>
          <span className="table-header-sub">Java 25 · Arrow · Parquet · ONNX · Vector API</span>
        </div>
        <div style={{ padding: '22px 28px', display: 'grid', gap: 12, fontSize: 15, color: 'var(--text)' }}>
          <div><strong>1. Decode once:</strong> 1M historical + 200K stream Parquet rows decoded once into off-heap Apache Arrow vectors (no intermediate copies after decoding).</div>
          <div><strong>2. Lock-free ingest:</strong> Single-producer / single-consumer memory-mapped ring buffer (FFM <code>MemorySegment</code>, 64-byte cache-line slots, acquire/release ordering).</div>
          <div><strong>3. Immutable baselines:</strong> Per-key <code>(count, mean, M2)</code> snapshots with atomic ref-counting; freed only when no retained batch or reader holds them.</div>
          <div><strong>4. Stream-batch join &amp; score:</strong> Four join strategies (<code>HashMap</code>, <code>Primitive[]</code>, off-heap scalar, Vector API SIMD) feeding ONNX Runtime or the flat tree walker.</div>
          <div><strong>5. Repair &amp; attest:</strong> Exact reverse-Chan removal + safe-range test + <code>SBRC-v1</code> binary certificate verified across two local TCP socket nodes exchanging deltas only (never raw events).</div>
        </div>
      </section>

      <section className="surface-card">
        <div className="table-header-bar">
          <h2 className="table-header-title">Real measured results</h2>
          <span className="table-header-sub">Windows 11 · JDK 25.0.3 · 12 CPUs · 16,384 retained events</span>
        </div>
        <div className="table-wrap">
          <table className="clean-table">
            <thead>
              <tr>
                <th>Metric</th>
                <th className="right">Measured value</th>
                <th>Notes</th>
              </tr>
            </thead>
            <tbody>
              <tr>
                <td>Java tree vs Python sklearn parity</td>
                <td className="right num">2.22e-16</td>
                <td>Max abs diff on 5,003 rows, 0 label mismatches</td>
              </tr>
              <tr>
                <td>Java ONNX vs Python ONNX parity</td>
                <td className="right num">0.00e+00</td>
                <td>Bit-for-bit identical, 0 label mismatches</td>
              </tr>
              <tr>
                <td>Property test mismatches</td>
                <td className="right num">0</td>
                <td>&gt;30,000 checks across sequential repairs &amp; zero-variance keys</td>
              </tr>
              <tr>
                <td>Margin recording overhead</td>
                <td className="right num">+4.12%</td>
                <td>+466 ns/event at 100 trees, batch=256</td>
              </tr>
              <tr>
                <td>Repair (SAFE_RANGE, certs ON vs FULL_REPLAY)</td>
                <td className="right num">87.4 vs 160.2 ms</td>
                <td>1.83× faster (binary SBRC-v1, median of 10 warmed runs)</td>
              </tr>
              <tr>
                <td>Standard certificate verify (PASS)</td>
                <td className="right num">6.18 ms</td>
                <td>25.9× faster than FULL_REPLAY (1.32 MB cert)</td>
              </tr>
              <tr>
                <td>Safe-range touched-pair skip (25 / 100 trees)</td>
                <td className="right num">63.8% / 27.5%</td>
                <td>Batch=256, 2% contamination</td>
              </tr>
              <tr>
                <td>Fastest join (JMH, batch=1024)</td>
                <td className="right num">192.5M ev/s</td>
                <td>Heap primitive[] (0.0 B/event GC alloc)</td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>

      <section className="surface-card">
        <div className="table-header-bar">
          <h2 className="table-header-title">How it works (plain English)</h2>
          <span className="table-header-sub">Start from zero</span>
        </div>
        <div style={{ padding: '22px 28px', display: 'grid', gap: 10, fontSize: 15, color: 'var(--text)' }}>
          <div><strong>1. Input:</strong> Live server readings (<code>node_id</code>, <code>service_id</code>, CPU, memory, latency, HTTP status code) plus delayed confirmations saying an earlier row was actually bad.</div>
          <div><strong>2. Normal mood (Baseline):</strong> For each service, we track its usual average and spread — without retraining the frozen Isolation Forest model.</div>
          <div><strong>3. Trays (Micro-batches):</strong> Events are grouped into 256-row trays and scored together. Alarm rows (<code>score &lt; 0</code>) are kept out; normal-looking rows update the baseline.</div>
          <div><strong>4. Late fix (Selective repair):</strong> When a sneaky anomaly is confirmed later, we subtract it back out and use the Safe-Range Test to skip every tray whose answer cannot possibly change.</div>
        </div>
      </section>

      <section className="surface-card">
        <div className="table-header-bar">
          <h2 className="table-header-title">Six extension phases</h2>
          <span className="table-header-sub">Before -&gt; After upgrades</span>
        </div>
        <div className="table-wrap">
          <table className="clean-table">
            <thead>
              <tr>
                <th>Phase</th>
                <th>Before (original)</th>
                <th>After (new upgrade)</th>
              </tr>
            </thead>
            <tbody>
              <tr>
                <td><strong>1. Directional margins</strong></td>
                <td>Single unsigned distance <code>m</code> forgot which side of a split was close</td>
                <td>Separate <code>mLeft</code> / <code>mRight</code> over signed <code>[zMin, zSignedMax]</code></td>
              </tr>
              <tr>
                <td><strong>2. Margin buckets</strong></td>
                <td>One borderline row forced rescoring all rows for that key</td>
                <td>4 log-spaced margin buckets with independent anchors</td>
              </tr>
              <tr>
                <td><strong>3. Partial trees</strong></td>
                <td>One suspect split rescored all 100–200 trees</td>
                <td>Per-tree min/max depth bounds; rescores only suspect trees (77.9% skipped)</td>
              </tr>
              <tr>
                <td><strong>4. Interval reverse Chan</strong></td>
                <td>Negative/drifted <code>M2R</code> silently clamped to <code>0</code></td>
                <td>Neumaier shifted sums + monotonic error intervals + <code>needsRebuild()</code></td>
              </tr>
              <tr>
                <td><strong>5. Spot-check audit</strong></td>
                <td>Standard verify (blind to forged margins) vs full audit (182 ms)</td>
                <td>Hash-seeded Fiat-Shamir <code>SPOT_AUDITED</code> with exact catch probability</td>
              </tr>
              <tr>
                <td><strong>6. Broadcast SIMD join</strong></td>
                <td>Per-row scalar gathers from off-heap memory</td>
                <td>Loads <code>(mean, invStd)</code> once per contiguous key run via <code>DoubleVector.broadcast()</code></td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>

      <section className="surface-card">
        <div className="table-header-bar">
          <h2 className="table-header-title">Honest limitations</h2>
        </div>
        <div style={{ padding: '22px 28px', display: 'grid', gap: 10, fontSize: 15, color: 'var(--text-muted)' }}>
          <div>• <strong>Not zero-copy from Parquet:</strong> Parquet pages are decoded once into off-heap Arrow buffers; no-copy applies after decoding.</div>
          <div>• <strong>Safe-range collapses on large batches:</strong> At batch=4096, 100 trees, touched-pair skip drops to 0.33% (91.7 ms vs 89.4 ms plain key filtering).</div>
          <div>• <strong>SIMD gather overhead:</strong> Off-heap Vector API SIMD (130.6M ev/s) beats HashMap (117.2M) but trails heap primitive arrays (192.5M) due to random-key scalar gathers.</div>
          <div>• <strong>Certificate trust limit:</strong> SHA-256 hashes prove records were not edited or truncated, not that <code>m</code> and <code>Z</code> were recorded honestly; only <em>Audit</em> mode (full rescore) checks that. Two colluding nodes can still forge history.</div>
          <div>• <strong>Scope:</strong> Iceberg-style JSON snapshot manifests over local Parquet (not full Apache Iceberg); two local TCP processes without Raft consensus.</div>
        </div>
      </section>
    </>
  );
}
