# Selective Baseline Repair

**A Zero-Copy Memory-Mapped Stream-Batch Join Architecture for Real-Time Cloud Infrastructure Anomaly Detection in Distributed Data Lakehouses with Lineage-Guided Selective Baseline Repair**

Local, reproducible research prototype targeting **Java 25**, **Foreign Function & Memory API**, **Vector API (`jdk.incubator.vector`)**, **Apache Arrow Java**, **Apache Parquet**, **ONNX Runtime Java**, **Python (`scikit-learn` + `skl2onnx`)**, and **React + TypeScript + Vite**.

> **Terminology precision:** Parquet files are decoded **once** into off-heap Apache Arrow vectors (`ParquetArrowLoader`). Downstream baseline construction and joins operate with **no intermediate copies after decoding** — this is **not** zero-copy from compressed Parquet on disk.

## Architecture

```mermaid
flowchart LR
    P["historical.parquet / stream.parquet"] --> L["ParquetArrowLoader<br/>(Decode once to off-heap Arrow)"]
    L --> R["MmapRingBuffer<br/>(SPSC, FFM MemorySegment,<br/>cache-line padded)"]
    R --> B["MicroBatch Sealer<br/>(retains BaselineSnapshot ref)"]
    B --> J["Stream-Batch Join<br/>(HashMap / Primitive[] /<br/>OffHeapScalar / OffHeapSimd)"]
    J --> T["Direct FloatBuffer<br/>(preallocated [z_cpu, z_mem, z_lat, is_err])"]
    T --> S["BatchScorer<br/>(ONNX Runtime / Flat Tree Walker<br/>+ margin recorder m, Z)"]
    S -->|"Non-flagged"| V["BaselineVersionManager<br/>(Immutable ref-counted snapshots)"]
    C["Delayed Confirmations<br/>(confirmations.jsonl)"] --> E["RepairEngine<br/>(Reverse Chan removal +<br/>Safe-Range Test)"]
    E -->|"Skip / Rescore"| B
    E --> V
    E --> N["DistributedNode A <-> B<br/>(Local TCP sockets, virtual threads,<br/>deltas only, never raw events)"]
    N --> M["Iceberg-style Snapshot Manifest<br/>(data/manifests/current.json)"]
    E --> UI["SbrServerMain + React UI<br/>(HTTP + SSE, IBM Plex bundled)"]
```

## Safe-Range Test (Core Research Contribution)

Trees split on `z <= threshold`. While scoring, every tree path for every row updates each continuous feature's minimum distance `m` to any threshold encountered on that path, and the slice's maximum absolute z-score `Z`, stored alongside the `(mean_old, std_old)` **actually used for the last scoring** of that `(batch, key)` slice.

When a late confirmation changes a key's baseline to `(mean_new, std_new)`, the slice is **provably unaffected** if, for every continuous feature (`cpu`, `mem`, `latency`):

```text
abs(mean_new - mean_old) + Z * abs(std_new - std_old) + guard < m * std_new
```

- Zero or non-positive variance (`std_old <= 0` or `std_new <= 0`) always forces rescoring.
- `guard = 2e-6 * max(1, Z + min(m, 1e6)) * std_new + 1e-9 * max(1, |mean_old|, |mean_new|, std_old, std_new)` conservatively covers `float64` arithmetic and `float32` input casting used by `scikit-learn` / ONNX.
- If a slice is skipped, its stored `(m, Z, mean_old, std_old)` remains anchored to the baseline used for its **last actual scoring**, preserving soundness across arbitrarily many sequential repairs.
- Exact reverse Chan removal: `nR = nA - nB`, `meanR = (nA * meanA - nB * meanB) / nR`, `M2R = M2A - M2B - (meanB - meanR)^2 * nR * nB / nA` (with explicit handling for `nR < 2`, `nR == 0`, and floating-point drift).

## Verified Environment & Pinned Versions

- **Host tested:** Windows 11 amd64, 12 CPUs, Java `25.0.3` (Temurin LTS), Maven `3.9.14`, Python `3.13.5`, Node `24.14.1`.
- **JVM flags required on Java 25:**
  ```text
  --add-modules jdk.incubator.vector --enable-native-access=ALL-UNNAMED --add-opens=java.base/java.nio=ALL-UNNAMED
  ```
- **Maven (`pom.xml`, verified against `repo1.maven.org`):** `arrow-vector` / `arrow-memory-unsafe` `20.0.0`, `parquet-hadoop` `1.18.2`, `hadoop-common` / `hadoop-mapreduce-client-core` `3.5.0`, `onnxruntime` `1.32.0`, `jackson-databind` `2.23.1`, `slf4j-simple` `2.0.20`, `jmh-core` / `jmh-generator-annprocess` `1.37`, `junit-jupiter` `5.14.5`.
- **Python (`python/requirements.txt`):** `numpy 2.5.5`, `pandas 3.1.2`, `pyarrow 27.0.0`, `scikit-learn 1.10.0`, `skl2onnx 1.21.0`, `onnx 1.24.0`, `onnxruntime 1.32.0`.

## Quickstart (PowerShell)

If your system `JAVA_HOME` points to another JDK, set it to JDK 25 in each shell session:

```powershell
$env:JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-25.0.3.9-hotspot"
Set-Location "C:\Users\barat\.gemini\antigravity\scratch\selective-baseline-repair"

# 1. Python environment, data (1M historical + 200K stream), and model export
python -m venv python\.venv
.\python\.venv\Scripts\python.exe -m pip install -r python\requirements.txt
.\python\.venv\Scripts\python.exe python\generate_data.py --seed 42 --historical-rows 1000000 --stream-rows 200000
.\python\.venv\Scripts\python.exe python\train_model.py --seed 42 --n-estimators 100 --max-samples 256 --contamination 0.01

# 2. Safe-range experiment (Phase 2)
.\python\.venv\Scripts\python.exe python\safe_range_experiment.py --retained-rows 32768

# 3. Compile & run all Java tests (Phases 1, 3, 4, 5)
mvn -B test

# 4. Run JMH + Repair benchmarks (Phase 6)
.\scripts\run_benchmarks.ps1

# 5. Build React UI & launch live operations console (Phase 7)
.\scripts\run_demo.ps1
# Open http://127.0.0.1:8085

# 6. Optional: run two separate OS processes exchanging deltas over TCP sockets
.\scripts\run_two_nodes.ps1
```

## Real Measured Results

### Score Parity (Phase 1, 5,003 reference rows)
- Java tree walker vs Python `sklearn`: `maxAbsDiff = 2.220e-16`, `meanAbsDiff = 2.772e-17`, `labelMismatches = 0`
- Java ONNX Runtime vs Python `onnxruntime`: `maxAbsDiff = 0.000e+00`, `labelMismatches = 0`
- Java ONNX Runtime vs Python `sklearn`: `maxAbsDiff = 2.309e-07`, `labelMismatches = 0`

### Safe-Range Recording Overhead (Phase 6, 16,384 events, 100 trees, batch=256)
- Without margin recording: `11,303 ns/event`
- With margin recording: `11,769 ns/event`
- Overhead: **`+466 ns/event (+4.12%)`**

### JMH Join Microbenchmarks (Phase 6, `avgt`, 3 warmup / 5 meas, 1 fork, GC profiler)
All four strategies achieved **`0.0 B/event`** normalized GC allocation after warmup on 4-lane `DoubleVector` (`Windows 11 amd64`, JDK `25.0.3`, 12 CPUs):

| Strategy | Batch=256 avg (µs) | Batch=1024 avg (µs) | Batch=4096 avg (µs) | Batch=1024 throughput (ev/s) |
|---|---:|---:|---:|---:|
| `primitiveArray` (heap) | **1.14** | **5.32** | **18.57** | **192,493,611** |
| `offHeapSimd` (Vector API) | 1.92 | 7.84 | 30.49 | 130,617,198 |
| `offHeapScalar` | 1.74 | 7.95 | 29.54 | 128,806,488 |
| `hashmapBaseline` | 2.12 | 8.74 | 36.46 | 117,177,286 |

> **Where SIMD loses:** `offHeapSimd` beats `hashmapBaseline` (`1.12x`–`1.20x`) and roughly ties `offHeapScalar`, but loses to heap `primitiveArray` (`~0.6x`–`0.7x`) because random `keyId` lookups require a scalar gather from off-heap `MemorySegment` into scratch lane arrays before each `DoubleVector` op.

### Repair Strategy Sweeps (Phase 6, 16,384 retained events, 400 keys, 2% contamination)

**Batch size sweep (`100` trees):**

| Batch Size | `FULL_REPLAY` (ms) | `MATCHING_KEYS` (ms) | `SAFE_RANGE` (ms) | Touched-Pair Skip (%) | Matching-Row Skip (%) | Overall Skip (%) |
|---:|---:|---:|---:|---:|---:|---:|
| 64 | 176.82 | 102.65 | **75.42** | **32.77%** | 31.07% | 60.40% |
| 256 | 151.58 | 98.87 | **76.94** | **27.52%** | 22.63% | 55.55% |
| 1024 | 154.77 | 91.32 | **85.66** | 11.84% | 6.00% | 46.00% |
| 4096 | 157.57 | **89.36** | 91.73 | **0.33%** | 0.14% | 42.63% |

**Tree count sweep (`batchSize = 256`):**

| Trees | `FULL_REPLAY` (ms) | `MATCHING_KEYS` (ms) | `SAFE_RANGE` (ms) | Touched-Pair Skip (%) |
|---:|---:|---:|---:|---:|
| 25 | 27.82 | 15.74 | **8.55** | **63.82%** |
| 50 | 72.98 | 37.74 | **26.95** | **45.82%** |
| 100 | 158.24 | 89.11 | **69.96** | **27.52%** |
| 200 | 360.38 | 254.08 | **204.37** | **11.47%** |

### Correctness Invariants Verified
- **Phase 2 Python experiment:** `0` score mismatches (`> 1e-12`) and `0` flag mismatches across 22 configs + 246 edge-case property checks.
- **Phase 5 Java randomized property test:** `0` mismatches across 40 trials × 3 sequential repair rounds (`> 30,000` checks), verifying every repaired key matches `FULL_REPLAY` and every row matches `MATCHING_KEYS`, including zero-variance keys.
- **Phase 3 & 4:** 500,000 SPSC `MmapRingBuffer` wraparounds, 1,000,000-row Parquet→Arrow decode (`997,026` normal rows), ref-counted snapshot reclamation, exact reverse Chan removal, all 4 join strategies matching, and ONNX matching the tree walker.
- **Phase 5 distributed nodes:** Out-of-order sequence buffering, idempotent duplicate ignoring, CRC32 checksum rejection, and atomic Iceberg-style manifest commits.

## Repair Certificates & Trust Model

Every repair appends an immutable, SHA-256 hash-chained certificate (`data/certificates/cert-<seq>.json`) and atomically advances `data/certificates/latest.sha256`. Certificates contain **aggregate statistics only — never raw events**.

- **Contents:** `treesModelHash` and `onnxModelHash` (both SHA-256, whichever scorer is used), `oldBaselineVersion`, `newBaselineVersion`, full per-key `(count, mean, M2)` **before and after** each correction (the verifier independently recomputes the reverse-Chan merge rather than trusting `meanNew`/`stdNew`), and per touched `(batch, key)` pre-rescore `m`, `Z`, `meanOld`, `stdOld`, `guard`, `decision` (`SKIPPED_SAFE_RANGE` or `RESCORED`), and `scoresHash`.
- **Newest-entry score check:** Later repairs can alter a batch's scores, so live retained scores/flags are compared **only** against each `(batch, key)`'s newest certificate entry. If a batch was evicted, the verifier reports **`NOT_CHECKABLE`**, never `PASS`.
- **Crash recovery:** If a valid certificate exists ahead of `latest.sha256` (simulating a crash between writing the certificate and swapping the anchor), verification explicitly reports **`RECOVERY_NEEDED`** — neither silent `PASS` nor false tampering — and `CertificateStore.recoverAnchor()` advances the anchor only after verifying the orphan's hash and chain link.
- **Cross-node anchoring:** Each node persists its peer's latest accepted `{sequenceNumber, latestHash}` (`peer-anchors.json`) and **always requires** `prevCertificateHash` (`GENESIS` on the first message, exact stored peer anchor thereafter), catching a peer that rewrites both its chain and local `latest.sha256`.
- **What hashes DO NOT prove (honest trust limit):**
  > SHA-256 certificate hashes and chain linking prove only that a record was not edited, reordered, or truncated after it was written. They **do not** prove that `m` and `Z` were recorded honestly during scoring — an attacker who inflates `m`, marks `SKIPPED_SAFE_RANGE`, and re-signs the hash passes standard mode (`PASS`). Only **`audit` mode** (which independently rescores retained raw batches and recomputes `m`, `Z`, and scores from scratch) catches that.
- **Peer verification limit:** Because a peer node has no raw batches, it checks only **internal consistency** (hashes, both model hashes, reverse-Chan math, guard, inequality, decision, and stored peer anchor) — not whether `m`, `Z`, or `scoresHash` are truthful. Two colluding or compromised nodes can still forge history.

### Measured Certificate Overhead — Pretty JSON vs Compact Binary `SBRC-v1` (`16,384` events, `64 × 256`, `100` trees, `6,937` entries)

**Why the initial single-shot JSON benchmark showed standard verify (`635.38 ms`) slower than audit (`491.34 ms`):** Jackson deserialization + reflection + `Double.parseDouble` ran **cold** on the first verify call. Warmed up, JSON standard verify dropped to `163.11 ms` (vs `435.73 ms` audit). Stage profiling of pretty JSON (`5,870,956 B`) showed `54.51 ms` serialization, `19.10 ms` file write, `13.38 ms` per-key score hashing (`12,155` calls), `13.05 ms` string SHA-256, and `1.62 ms` anchor update.

Replacing pretty JSON with the compact, versioned canonical binary format (`cert-<seq>.sbrc`, with on-demand human JSON export at `GET /api/certificates/export/{seq}.json`), bulk per-batch score hashing (`64` calls), and zero-allocation primitive buffers cut overhead to **`6.53 ms`** (warmed-up median across 4 warmup + 10 measured iterations, synchronous — no background thread hiding):

| Metric | Pretty JSON | Binary `SBRC-v1` (median) | Notes |
|---|---:|---:|---|
| Certificate size | `5,870,956 B` (`846.3 B/entry`) | **`1,324,786 B` (`191.0 B/entry`)** | `4.43×` smaller |
| Score hashing | `13.38 ms` | **`0.32 ms`** | bulk per batch |
| Serialize + cert SHA-256 | `67.56 ms` | **`1.31 ms`** | raw bytes, single pass |
| File write + atomic move | `19.10 ms` | **`3.11 ms`** | |
| Anchor update | `1.62 ms` | `2.48 ms` | |
| `FULL_REPLAY` | `169.65 ms` | **`160.22 ms`** (min `147.75` / max `183.18`) | |
| `SAFE_RANGE` (certs OFF) | `83.49 ms` | **`80.89 ms`** | default for core benchmarks |
| `SAFE_RANGE` (certs ON) | `578.97 ms` | **`87.42 ms`** (min `76.68` / max `98.19`) | **`1.83×` faster than `FULL_REPLAY`** (`+6.53 ms` overhead) |
| Standard verify (`PASS`) | `163.11 ms` warm | **`6.18 ms`** | **`25.9×` faster than `FULL_REPLAY`** |
| Audit verify (`AUDITED`) | `435.73 ms` warm | **`182.38 ms`** | **`1.14×` slower than `FULL_REPLAY`** (rescores raw rows twice: old `(m, Z)` + new scores) |

## Extension Phases (Multi-Level Selective Repair)

Six extensions were added on top of the original prototype (keeping `SAFE_RANGE` and `SBRC-v1` backwards-compatible):

1. **Directional Safe-Range Margins (`DIRECTIONAL_SAFE_RANGE`):** Tracks separate left (`mLeft`) and right (`mRight`) split margins over signed `[zMin, zSignedMax]` in `BatchScorer.scoreRowDirectional` / `SafeRangeTest.evaluateDirectional`.
2. **Margin-Bucketed Sub-Slices (`BUCKETED_SAFE_RANGE`):** Partitions each `(batch, key)` slice into 4 logarithmic margin buckets (`MarginBucketIndex`) with independent anchors so one borderline event does not invalidate safe rows.
3. **Flag-Invariant Partial Tree Rescoring (`FLAG_INVARIANT_PARTIAL`):** Precomputes static per-tree `[minPossibleDepth, maxPossibleDepth]` bounds in `IsolationForestModel` and rescores only suspect trees (`FlagInvariantTreeState`), stopping early once anomaly flags are guaranteed unchanged.
4. **Interval-Bounded Compensated Baseline (`CompensatedBaseline`):** Shifted Neumaier sums with monotonic magnitude error accumulators (`absSum`, `absSq`), directed rounding (`nextDown` / `nextUp`), 4-corner interval safe-range checks, and `needsRebuild()` for catastrophic cancellation detection.
5. **Hash-Seeded Spot-Check Audit (`SPOT_AUDITED`):** Fiat-Shamir-style sampling seeded by the certificate head SHA-256 hash (`CertificateVerifier.verifyStoreSpotCheck`, `POST /api/verify?mode=spot&rate=0.05`) reporting exact hypergeometric catch odds.
6. **Zero-Gather CSR Broadcast SIMD Join (`OffHeapBroadcastSimdJoin`):** Broadcasts `(mean, invStd)` once per contiguous key run via `DoubleVector.broadcast()`, eliminating random off-heap lane gathers.

### Extension Verification Results (`python/verify_novel_phases.py`)
Heavy stress test (`40` dense keys, `8,192` retained events, `2%` upward spike removal — `0` mismatches across all configs):

| Batch | Trees | Original `SAFE_RANGE` row skip | P1 Directional row skip | P2 Bucketed row skip | P3 Flag pair skip | P3 Tree work skipped | Mismatches |
|---:|---:|---:|---:|---:|---:|---:|---:|
| 256 | 25 | 0.03% | 0.30% | 9.00% | 33.87% | **74.79%** | 0 |
| 256 | 100 | 0.00% | 0.02% | 0.63% | 32.87% | **77.93%** | 0 |
| 256 | 200 | 0.00% | 0.02% | 0.22% | 30.93% | **76.85%** | 0 |
| 1024 | 100 | 0.00% | 0.00% | 0.22% | 0.00% | **24.45%** | 0 |
| 4096 | 100 | 0.00% | 0.00% | 0.13% | 0.00% | **4.17%** | 0 |

- **Phase 4 cancellation test (`±1e9` spike):** true `std = 1.759` → certified interval `[0.0, 60.52]` → `needs_rebuild = True`.
- **Phase 5 spot-check odds (`1,909` skipped entries, `10%` forged):** `1%` sample → `87.99%` catch probability; `5%` sample → `100.0%`.
- **Java test suite (`NovelPhasesTest.java`):** ready to run on JDK 25 via `mvn -B test`.

## Explicit Limitations

1. **Not zero-copy from Parquet:** Parquet pages are decoded once into off-heap Arrow buffers; zero intermediate copies applies after decoding.
2. **Safe-range collapses at large batches and many trees:** With `batchSize = 4096, nTrees = 100`, `m` shrinks so `84.3%` of margins fall below `1e-3`, dropping touched-pair skipping to `0.33%` — slightly **slower** (`91.73 ms`) than `MATCHING_KEYS` (`89.36 ms`).
3. **Scalar gather overhead in `OffHeapSimdJoin`:** Dense-key primitive heap arrays outperform off-heap `DoubleVector` on random-key telemetry lookups.
4. **Iceberg-style manifests, not full Apache Iceberg:** `SnapshotManifestStore` writes atomic JSON snapshot manifests over local Parquet files; real Iceberg REST/catalog integration is left as an optional future phase.
5. **Local 2-node TCP sockets, not consensus:** Nodes communicate idempotent, ordered per-source deltas over loopback TCP sockets without Raft/leader election or persistent WAL recovery.
6. **Single-machine Apache Flink comparison** is left as optional later work.
7. **Harmless dependency warnings:** `scikit-learn 1.10.0` emits an `enable_iterative_imputer` deprecation warning on import; Arrow `20.0.0` and JMH `1.37` emit `sun.misc.Unsafe` deprecation warnings on Java 25.

## License / Publishing
Local research prototype only. Not published to any public repository.
