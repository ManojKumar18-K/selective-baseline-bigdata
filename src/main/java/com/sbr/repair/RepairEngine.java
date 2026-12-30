package com.sbr.repair;

import com.sbr.cert.BinaryCertFormat;
import com.sbr.cert.BinaryCertWriter;
import com.sbr.cert.CertificateStore;
import com.sbr.cert.CertificateVerifier;
import com.sbr.core.BaselineSnapshot;
import com.sbr.core.BaselineVersionManager;
import com.sbr.core.KeyDictionary;
import com.sbr.engine.BatchScorer;
import com.sbr.engine.MicroBatch;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Orchestrates micro-batch scoring with safe-range recording, immutable baseline
 * admission, late-confirmation removal (reverse Chan), and selective repair.
 */
public final class RepairEngine implements AutoCloseable {

    public static final class ConfirmationEvent {
        public final long eventIndex;
        public final int keyId;
        public final double cpu;
        public final double mem;
        public final double latency;

        public ConfirmationEvent(long eventIndex, int keyId, double cpu, double mem, double latency) {
            this.eventIndex = eventIndex;
            this.keyId = keyId;
            this.cpu = cpu;
            this.mem = mem;
            this.latency = latency;
        }
    }

    public static final class FlaggedEvent {
        public final long batchId;
        public final long eventIndex;
        public final long timestamp;
        public final int keyId;
        public final String keyName;
        public final double cpu;
        public final double mem;
        public final double latency;
        public final int statusCode;
        public final double score;
        public final long baselineVersionId;

        public FlaggedEvent(long batchId, long eventIndex, long timestamp, int keyId, String keyName,
                            double cpu, double mem, double latency, int statusCode, double score,
                            long baselineVersionId) {
            this.batchId = batchId;
            this.eventIndex = eventIndex;
            this.timestamp = timestamp;
            this.keyId = keyId;
            this.keyName = keyName;
            this.cpu = cpu;
            this.mem = mem;
            this.latency = latency;
            this.statusCode = statusCode;
            this.score = score;
            this.baselineVersionId = baselineVersionId;
        }
    }

    public static final class RepairReport {
        public final SafeRangeTest.Strategy strategy;
        public final int confirmationsReceived;
        public final int admittedRemoved;
        public final int touchedKeys;
        public final int batchesChecked;
        public final int batchesNotTouched;
        public final int batchesProvenUnchanged;
        public final int batchesRescored;
        public final int batchesFlipped;
        public final int pairsChecked;
        public final int pairsSkipped;
        public final int pairsRescored;
        public final int rowsTotal;
        public final int rowsRescored;
        public final int rowsSkippedMatching;
        public final int decisionFlips;
        public final long repairTimeNanos;
        public final long baselineVersionId;
        public final Map<Integer, BaselineSnapshot.DeltaAccumulator> removedDeltas;

        public RepairReport(SafeRangeTest.Strategy strategy,
                            int confirmationsReceived,
                            int admittedRemoved,
                            int touchedKeys,
                            int batchesChecked,
                            int batchesNotTouched,
                            int batchesProvenUnchanged,
                            int batchesRescored,
                            int batchesFlipped,
                            int pairsChecked,
                            int pairsSkipped,
                            int pairsRescored,
                            int rowsTotal,
                            int rowsRescored,
                            int rowsSkippedMatching,
                            int decisionFlips,
                            long repairTimeNanos,
                            long baselineVersionId,
                            Map<Integer, BaselineSnapshot.DeltaAccumulator> removedDeltas) {
            this.strategy = strategy;
            this.confirmationsReceived = confirmationsReceived;
            this.admittedRemoved = admittedRemoved;
            this.touchedKeys = touchedKeys;
            this.batchesChecked = batchesChecked;
            this.batchesNotTouched = batchesNotTouched;
            this.batchesProvenUnchanged = batchesProvenUnchanged;
            this.batchesRescored = batchesRescored;
            this.batchesFlipped = batchesFlipped;
            this.pairsChecked = pairsChecked;
            this.pairsSkipped = pairsSkipped;
            this.pairsRescored = pairsRescored;
            this.rowsTotal = rowsTotal;
            this.rowsRescored = rowsRescored;
            this.rowsSkippedMatching = rowsSkippedMatching;
            this.decisionFlips = decisionFlips;
            this.repairTimeNanos = repairTimeNanos;
            this.baselineVersionId = baselineVersionId;
            this.removedDeltas = removedDeltas;
        }

        public double touchedSkipPct() {
            return pairsChecked > 0 ? (pairsSkipped * 100.0 / pairsChecked) : 0.0;
        }

        public double matchingRowSkipPct() {
            int denom = rowsSkippedMatching + rowsRescored;
            return denom > 0 ? (rowsSkippedMatching * 100.0 / denom) : 0.0;
        }

        public double overallRowSkipPct() {
            return rowsTotal > 0 ? (1.0 - (double) rowsRescored / rowsTotal) * 100.0 : 0.0;
        }
    }

    private final KeyDictionary dictionary;
    private final BaselineVersionManager versionManager;
    private final BatchScorer scorer;
    private final int maxRetainedBatches;
    private final boolean recordMargins;
    private final boolean enableBuckets;
    private final boolean enableFlagInvariant;

    private final Deque<MicroBatch> retained = new ArrayDeque<>();
    private final Map<Long, ConfirmationEvent> admittedByEventIndex = new HashMap<>();
    private final Set<Long> removedEventIndices = new HashSet<>();
    private final Deque<FlaggedEvent> recentFlagged = new ArrayDeque<>();
    private final AtomicLong totalEventsScored = new AtomicLong(0L);
    private final AtomicLong totalFlagged = new AtomicLong(0L);
    private final AtomicLong totalRepairs = new AtomicLong(0L);
    private final AtomicLong totalFlips = new AtomicLong(0L);
    private final List<Double> recentBatchLatenciesMs = new ArrayList<>();

    // Optional compact binary Repair Certificate recording (off by default for core benchmarks)
    private CertificateStore certificateStore;
    private byte[] treesModelHashBytes;
    private byte[] onnxModelHashBytes;
    private BinaryCertWriter certWriter;
    private java.security.MessageDigest batchSha;
    private byte[] scoreHashScratch = new byte[256 * 9];
    private byte[] lastCertificateBytes;
    private byte[] lastCertificateHashBytes;
    private long lastCertificateSeq;
    private long lastScoreHashNanos;
    private long lastCertSerializeHashNanos;

    public void attachCertificateStore(CertificateStore store, byte[] treesModelHashBytes, byte[] onnxModelHashBytes) {
        this.certificateStore = store;
        this.treesModelHashBytes = treesModelHashBytes;
        this.onnxModelHashBytes = onnxModelHashBytes;
        this.certWriter = new BinaryCertWriter();
        this.batchSha = BinaryCertFormat.newSha256();
    }

    public byte[] lastCertificateBytes() {
        return lastCertificateBytes;
    }

    public byte[] lastCertificateHashBytes() {
        return lastCertificateHashBytes;
    }

    public long lastCertificateSeq() {
        return lastCertificateSeq;
    }

    public long lastScoreHashNanos() {
        return lastScoreHashNanos;
    }

    public long lastCertSerializeHashNanos() {
        return lastCertSerializeHashNanos;
    }

    public CertificateStore certificateStore() {
        return certificateStore;
    }

    public RepairEngine(KeyDictionary dictionary,
                        BaselineVersionManager versionManager,
                        BatchScorer scorer,
                        int maxRetainedBatches,
                        boolean recordMargins) {
        this(dictionary, versionManager, scorer, maxRetainedBatches, recordMargins, false);
    }

    public RepairEngine(KeyDictionary dictionary,
                        BaselineVersionManager versionManager,
                        BatchScorer scorer,
                        int maxRetainedBatches,
                        boolean recordMargins,
                        boolean enableBuckets) {
        this(dictionary, versionManager, scorer, maxRetainedBatches, recordMargins, enableBuckets, false);
    }

    public RepairEngine(KeyDictionary dictionary,
                        BaselineVersionManager versionManager,
                        BatchScorer scorer,
                        int maxRetainedBatches,
                        boolean recordMargins,
                        boolean enableBuckets,
                        boolean enableFlagInvariant) {
        this.dictionary = dictionary;
        this.versionManager = versionManager;
        this.scorer = scorer;
        this.maxRetainedBatches = maxRetainedBatches;
        this.recordMargins = recordMargins;
        this.enableBuckets = enableBuckets && recordMargins;
        this.enableFlagInvariant = enableFlagInvariant && recordMargins;
    }

    public synchronized MicroBatch ingestAndScore(long batchId,
                                                  int size,
                                                  long[] eventIndex,
                                                  long[] timestamp,
                                                  int[] keyId,
                                                  double[] cpu,
                                                  double[] mem,
                                                  double[] latency,
                                                  int[] statusCode,
                                                  byte[] isAnomaly) {
        long t0 = System.nanoTime();
        BaselineSnapshot snap = versionManager.currentRetained();
        MicroBatch batch = new MicroBatch(
                batchId, snap, size, eventIndex, timestamp, keyId, cpu, mem, latency, statusCode, isAnomaly);

        Map<Integer, BaselineSnapshot.DeltaAccumulator> admitDeltas = new HashMap<>();
        double[] mTmp = new double[3];
        double[] mlTmp = new double[3];
        double[] mrTmp = new double[3];
        double[] zMinTmp = new double[3];
        double[] zTmp = new double[3];
        double[] zSigMaxTmp = new double[3];

        for (MicroBatch.KeyMarginState ks : batch.keyStates) {
            int k = ks.keyId;
            double mu0 = snap.mean(k, 0), mu1 = snap.mean(k, 1), mu2 = snap.mean(k, 2);
            double sd0 = snap.std(k, 0), sd1 = snap.std(k, 1), sd2 = snap.std(k, 2);
            double inv0 = snap.invStd(k, 0), inv1 = snap.invStd(k, 1), inv2 = snap.invStd(k, 2);

            BatchScorer.resetDirectionalMargins(mTmp, mlTmp, mrTmp, zMinTmp, zTmp, zSigMaxTmp);
            int[] bucketGlobalRows = enableBuckets ? new int[ks.rowCount] : null;
            double[][] rowMLeft = enableBuckets ? new double[ks.rowCount][3] : null;
            double[][] rowMRight = enableBuckets ? new double[ks.rowCount][3] : null;
            double[][] rowZ = enableBuckets ? new double[ks.rowCount][3] : null;
            double[] rMl = enableBuckets ? new double[3] : null;
            double[] rMr = enableBuckets ? new double[3] : null;
            double[] rM = enableBuckets ? new double[3] : null;
            double[] rZMin = enableBuckets ? new double[3] : null;
            double[] rZAbs = enableBuckets ? new double[3] : null;
            double[] rZSigMax = enableBuckets ? new double[3] : null;

            for (int r = 0; r < ks.rowCount; r++) {
                int idx = batch.keyRowIndices[ks.rowStart + r];
                float z0 = sd0 > 0.0 ? (float) ((batch.cpu[idx] - mu0) * inv0) : 0.0f;
                float z1 = sd1 > 0.0 ? (float) ((batch.mem[idx] - mu1) * inv1) : 0.0f;
                float z2 = sd2 > 0.0 ? (float) ((batch.latency[idx] - mu2) * inv2) : 0.0f;
                float isErr = batch.statusCode[idx] >= 400 ? 1.0f : 0.0f;

                double score;
                if (enableFlagInvariant && !enableBuckets) {
                    // FlagInvariantTreeState constructor below scores all trees & writes batch.scores/flags directly.
                    score = 0.0;
                } else if (enableBuckets) {
                    BatchScorer.resetDirectionalMargins(rM, rMl, rMr, rZMin, rZAbs, rZSigMax);
                    score = scorer.scoreRowDirectional(z0, z1, z2, isErr, rM, rMl, rMr, rZMin, rZAbs, rZSigMax, true);
                    bucketGlobalRows[r] = idx;
                    rowMLeft[r][0] = rMl[0]; rowMLeft[r][1] = rMl[1]; rowMLeft[r][2] = rMl[2];
                    rowMRight[r][0] = rMr[0]; rowMRight[r][1] = rMr[1]; rowMRight[r][2] = rMr[2];
                    rowZ[r][0] = z0; rowZ[r][1] = z1; rowZ[r][2] = z2;
                    for (int f = 0; f < 3; f++) {
                        if (rM[f] < mTmp[f]) mTmp[f] = rM[f];
                        if (rMl[f] < mlTmp[f]) mlTmp[f] = rMl[f];
                        if (rMr[f] < mrTmp[f]) mrTmp[f] = rMr[f];
                        if (rZMin[f] < zMinTmp[f]) zMinTmp[f] = rZMin[f];
                        if (rZAbs[f] > zTmp[f]) zTmp[f] = rZAbs[f];
                        if (rZSigMax[f] > zSigMaxTmp[f]) zSigMaxTmp[f] = rZSigMax[f];
                    }
                } else {
                    score = recordMargins
                            ? scorer.scoreRowDirectional(z0, z1, z2, isErr, mTmp, mlTmp, mrTmp, zMinTmp, zTmp, zSigMaxTmp, true)
                            : scorer.scoreRow(z0, z1, z2, isErr, null, null, false);
                }
                boolean flagged = score < 0.0;
                batch.scores[idx] = score;
                batch.flags[idx] = flagged;

                if (flagged) {
                    batch.admitted[idx] = false;
                    totalFlagged.incrementAndGet();
                    addFlagged(new FlaggedEvent(
                            batchId, batch.eventIndex[idx], batch.timestamp[idx], k, dictionary.nameOf(k),
                            batch.cpu[idx], batch.mem[idx], batch.latency[idx], batch.statusCode[idx], score,
                            snap.versionId()));
                } else {
                    batch.admitted[idx] = true;
                    ConfirmationEvent ref = new ConfirmationEvent(
                            batch.eventIndex[idx], k, batch.cpu[idx], batch.mem[idx], batch.latency[idx]);
                    admittedByEventIndex.put(batch.eventIndex[idx], ref);
                    admitDeltas.computeIfAbsent(k, BaselineSnapshot.DeltaAccumulator::new)
                            .add(batch.cpu[idx], batch.mem[idx], batch.latency[idx]);
                }
            }

            System.arraycopy(mTmp, 0, ks.m, 0, 3);
            System.arraycopy(mlTmp, 0, ks.mLeft, 0, 3);
            System.arraycopy(mrTmp, 0, ks.mRight, 0, 3);
            System.arraycopy(zMinTmp, 0, ks.zMin, 0, 3);
            System.arraycopy(zTmp, 0, ks.zMax, 0, 3);
            System.arraycopy(zSigMaxTmp, 0, ks.zSignedMax, 0, 3);
            ks.meanUsed[0] = mu0; ks.meanUsed[1] = mu1; ks.meanUsed[2] = mu2;
            ks.stdUsed[0] = sd0; ks.stdUsed[1] = sd1; ks.stdUsed[2] = sd2;
            ks.versionUsed = snap.versionId();
            if (enableBuckets) {
                ks.bucketIndex = MarginBucketIndex.buildFromRows(
                        bucketGlobalRows, rowMLeft, rowMRight, rowZ, mu0, mu1, mu2, sd0, sd1, sd2, snap.versionId());
            }
            if (enableFlagInvariant) {
                int[] sliceRows = new int[ks.rowCount];
                System.arraycopy(batch.keyRowIndices, ks.rowStart, sliceRows, 0, ks.rowCount);
                ks.flagInvariantState = new FlagInvariantTreeState(
                        scorer.treeModel(), sliceRows,
                        batch.cpu, batch.mem, batch.latency, batch.statusCode,
                        mu0, mu1, mu2, sd0, sd1, sd2,
                        batch.scores, batch.flags);
            }
        }

        if (!admitDeltas.isEmpty()) {
            BaselineSnapshot updated = snap.applyAdmit(versionManager.allocateVersionId(), admitDeltas.values());
            versionManager.publish(updated);
        }

        retained.addLast(batch);
        while (retained.size() > maxRetainedBatches) {
            MicroBatch evicted = retained.removeFirst();
            evicted.close();
            versionManager.reapFreed();
        }

        double ms = (System.nanoTime() - t0) / 1e6;
        recentBatchLatenciesMs.add(ms);
        if (recentBatchLatenciesMs.size() > 256) {
            recentBatchLatenciesMs.remove(0);
        }
        totalEventsScored.addAndGet(size);
        return batch;
    }

    public synchronized RepairReport applyLateConfirmations(List<ConfirmationEvent> confirmations,
                                                            SafeRangeTest.Strategy strategy) {
        long t0 = System.nanoTime();
        Map<Integer, BaselineSnapshot.DeltaAccumulator> removals = new LinkedHashMap<>();
        int admittedRemoved = 0;

        for (ConfirmationEvent ev : confirmations) {
            if (removedEventIndices.contains(ev.eventIndex)) {
                continue;
            }
            ConfirmationEvent adm = admittedByEventIndex.remove(ev.eventIndex);
            if (adm == null) {
                continue; // Event was flagged or already evicted/not admitted; do not remove.
            }
            removedEventIndices.add(ev.eventIndex);
            admittedRemoved++;
            removals.computeIfAbsent(adm.keyId, BaselineSnapshot.DeltaAccumulator::new)
                    .add(adm.cpu, adm.mem, adm.latency);
        }

        long oldBaselineVersion;
        BaselineSnapshot nextSnap;
        boolean certSupported = strategy == SafeRangeTest.Strategy.FULL_REPLAY
                || strategy == SafeRangeTest.Strategy.MATCHING_KEYS
                || strategy == SafeRangeTest.Strategy.SAFE_RANGE;
        boolean recordCert = certificateStore != null && certSupported && !removals.isEmpty();
        long scoreHashAccNanos = 0L;
        if (removals.isEmpty()) {
            nextSnap = versionManager.currentRetained();
            oldBaselineVersion = nextSnap.versionId();
        } else {
            BaselineSnapshot cur = versionManager.currentRetained();
            oldBaselineVersion = cur.versionId();
            try {
                nextSnap = cur.applyRemove(versionManager.allocateVersionId(), removals.values());
                if (recordCert) {
                    long nextSeq = certificateStore.nextSequence();
                    certWriter.begin(nextSeq, certificateStore.lastHashBytes(), System.currentTimeMillis(),
                            treesModelHashBytes, onnxModelHashBytes,
                            BinaryCertFormat.strategyCode(strategy.name()),
                            oldBaselineVersion, nextSnap.versionId());
                    List<Integer> sortedKeys = new ArrayList<>(removals.keySet());
                    Collections.sort(sortedKeys);
                    for (int k : sortedKeys) {
                        BaselineSnapshot.DeltaAccumulator d = removals.get(k);
                        certWriter.addCorrection(
                                k,
                                cur.count(k),
                                cur.mean(k, 0), cur.mean(k, 1), cur.mean(k, 2),
                                cur.m2(k, 0), cur.m2(k, 1), cur.m2(k, 2),
                                d.n,
                                d.mean[0], d.mean[1], d.mean[2],
                                d.m2[0], d.m2[1], d.m2[2],
                                nextSnap.count(k),
                                nextSnap.mean(k, 0), nextSnap.mean(k, 1), nextSnap.mean(k, 2),
                                nextSnap.m2(k, 0), nextSnap.m2(k, 1), nextSnap.m2(k, 2));
                    }
                }
            } finally {
                versionManager.releaseSnapshot(cur);
            }
            versionManager.publish(nextSnap);
            nextSnap = versionManager.currentRetained();
        }

        try {
            Set<Integer> touchedKeys = removals.keySet();
            int batchesChecked = 0;
            int batchesNotTouched = 0;
            int batchesProvenUnchanged = 0;
            int batchesRescored = 0;
            int batchesFlipped = 0;
            int pairsChecked = 0;
            int pairsSkipped = 0;
            int pairsRescored = 0;
            int rowsTotal = 0;
            int rowsRescored = 0;
            int rowsSkippedMatching = 0;
            int decisionFlips = 0;

            double[] mTmp = new double[3];
            double[] mlTmp = new double[3];
            double[] mrTmp = new double[3];
            double[] zMinTmp = new double[3];
            double[] zTmp = new double[3];
            double[] zSigMaxTmp = new double[3];

            for (MicroBatch batch : retained) {
                batchesChecked++;
                boolean touchedAny = false;
                boolean rescoredAny = false;
                int batchFlipsNow = 0;

                for (MicroBatch.KeyMarginState ks : batch.keyStates) {
                    rowsTotal += ks.rowCount;
                    boolean keyTouched = touchedKeys.contains(ks.keyId);
                    if (strategy != SafeRangeTest.Strategy.FULL_REPLAY && !keyTouched) {
                        ks.lastStatus = MicroBatch.CellStatus.NOT_TOUCHED;
                        ks.lastFlips = 0;
                        continue;
                    }

                    touchedAny = true;
                    pairsChecked++;
                    double mu0 = nextSnap.mean(ks.keyId, 0);
                    double mu1 = nextSnap.mean(ks.keyId, 1);
                    double mu2 = nextSnap.mean(ks.keyId, 2);
                    double sd0 = nextSnap.std(ks.keyId, 0);
                    double sd1 = nextSnap.std(ks.keyId, 1);
                    double sd2 = nextSnap.std(ks.keyId, 2);

                    // Phase 2: Margin-bucketed sub-slice repair (rescore ONLY unsafe buckets; keep skipped bucket anchors intact!)
                    if (strategy == SafeRangeTest.Strategy.BUCKETED_SAFE_RANGE && ks.bucketIndex != null) {
                        double inv0 = nextSnap.invStd(ks.keyId, 0);
                        double inv1 = nextSnap.invStd(ks.keyId, 1);
                        double inv2 = nextSnap.invStd(ks.keyId, 2);
                        int bucketRescoredRows = 0;
                        int bucketSkippedRows = 0;
                        int keyFlips = 0;
                        for (MarginBucketIndex.Bucket bk : ks.bucketIndex.buckets) {
                            if (bk.size() == 0) {
                                continue;
                            }
                            if (bk.isSafeFor(mu0, mu1, mu2, sd0, sd1, sd2)) {
                                bucketSkippedRows += bk.size();
                                continue; // Keep bucket's old (mLeft, mRight, zMin, zSignedMax, meanUsed, stdUsed) anchor!
                            }
                            bucketRescoredRows += bk.size();
                            double[] bM = new double[3];
                            double[] bMl = new double[3];
                            double[] bMr = new double[3];
                            double[] bZMin = new double[3];
                            double[] bZAbs = new double[3];
                            double[] bZSigMax = new double[3];
                            BatchScorer.resetDirectionalMargins(bM, bMl, bMr, bZMin, bZAbs, bZSigMax);
                            for (int idx : bk.rowIndices) {
                                float z0 = sd0 > 0.0 ? (float) ((batch.cpu[idx] - mu0) * inv0) : 0.0f;
                                float z1 = sd1 > 0.0 ? (float) ((batch.mem[idx] - mu1) * inv1) : 0.0f;
                                float z2 = sd2 > 0.0 ? (float) ((batch.latency[idx] - mu2) * inv2) : 0.0f;
                                float isErr = batch.statusCode[idx] >= 400 ? 1.0f : 0.0f;
                                double newScore = scorer.scoreRowDirectional(
                                        z0, z1, z2, isErr, bM, bMl, bMr, bZMin, bZAbs, bZSigMax, true);
                                boolean newFlag = newScore < 0.0;
                                if (newFlag != batch.flags[idx]) {
                                    keyFlips++;
                                    batchFlipsNow++;
                                    decisionFlips++;
                                }
                                batch.scores[idx] = newScore;
                                batch.flags[idx] = newFlag;
                            }
                            System.arraycopy(bMl, 0, bk.mLeft, 0, 3);
                            System.arraycopy(bMr, 0, bk.mRight, 0, 3);
                            System.arraycopy(bZMin, 0, bk.zMin, 0, 3);
                            System.arraycopy(bZSigMax, 0, bk.zSignedMax, 0, 3);
                            bk.meanUsed[0] = mu0; bk.meanUsed[1] = mu1; bk.meanUsed[2] = mu2;
                            bk.stdUsed[0] = sd0; bk.stdUsed[1] = sd1; bk.stdUsed[2] = sd2;
                            bk.versionUsed = nextSnap.versionId();
                        }
                        rowsSkippedMatching += bucketSkippedRows;
                        rowsRescored += bucketRescoredRows;
                        if (bucketRescoredRows == 0) {
                            pairsSkipped++;
                            ks.lastStatus = MicroBatch.CellStatus.PROVEN_UNCHANGED;
                            ks.lastFlips = 0;
                        } else {
                            pairsRescored++;
                            rescoredAny = true;
                            ks.lastFlips = keyFlips;
                            ks.lastStatus = keyFlips > 0
                                    ? MicroBatch.CellStatus.DECISION_FLIPPED
                                    : MicroBatch.CellStatus.RESCORED;
                        }
                        continue;
                    }

                    // Phase 3: Flag-invariant partial tree rescoring (rescore ONLY suspect trees!)
                    if (strategy == SafeRangeTest.Strategy.FLAG_INVARIANT_PARTIAL && ks.flagInvariantState != null) {
                        FlagInvariantTreeState.RepairStats fs = ks.flagInvariantState.repairFlags(
                                batch.cpu, batch.mem, batch.latency, batch.statusCode,
                                mu0, mu1, mu2, sd0, sd1, sd2,
                                batch.scores, batch.flags);
                        batchFlipsNow += fs.rowsFlagFlipped;
                        decisionFlips += fs.rowsFlagFlipped;
                        if (fs.treesRescored == 0) {
                            pairsSkipped++;
                            rowsSkippedMatching += ks.rowCount;
                            ks.lastStatus = fs.rowsFlagFlipped > 0
                                    ? MicroBatch.CellStatus.DECISION_FLIPPED
                                    : MicroBatch.CellStatus.PROVEN_UNCHANGED;
                        } else {
                            pairsRescored++;
                            rescoredAny = true;
                            // Track fractional row work proportional to trees actually rescored
                            int equivRows = (int) Math.ceil((double) ks.rowCount * fs.treesRescored / fs.totalTrees);
                            rowsRescored += equivRows;
                            rowsSkippedMatching += Math.max(0, ks.rowCount - equivRows);
                            ks.lastStatus = fs.rowsFlagFlipped > 0
                                    ? MicroBatch.CellStatus.DECISION_FLIPPED
                                    : MicroBatch.CellStatus.RESCORED;
                        }
                        ks.lastFlips = fs.rowsFlagFlipped;
                        continue;
                    }

                    boolean skip = (strategy == SafeRangeTest.Strategy.SAFE_RANGE
                            && SafeRangeTest.evaluate(ks, mu0, mu1, mu2, sd0, sd1, sd2))
                            || ((strategy == SafeRangeTest.Strategy.DIRECTIONAL_SAFE_RANGE
                            || strategy == SafeRangeTest.Strategy.BUCKETED_SAFE_RANGE
                            || strategy == SafeRangeTest.Strategy.FLAG_INVARIANT_PARTIAL)
                            && SafeRangeTest.evaluateDirectional(ks, mu0, mu1, mu2, sd0, sd1, sd2));

                    // Capture primitive pre-rescore fields with zero object/string allocations
                    double pm0 = 0, pm1 = 0, pm2 = 0;
                    double pz0 = 0, pz1 = 0, pz2 = 0;
                    double pmu0 = 0, pmu1 = 0, pmu2 = 0;
                    double psd0 = 0, psd1 = 0, psd2 = 0;
                    double pg0 = 0, pg1 = 0, pg2 = 0;
                    if (recordCert) {
                        pm0 = ks.m[0]; pm1 = ks.m[1]; pm2 = ks.m[2];
                        pz0 = ks.zMax[0]; pz1 = ks.zMax[1]; pz2 = ks.zMax[2];
                        pmu0 = ks.meanUsed[0]; pmu1 = ks.meanUsed[1]; pmu2 = ks.meanUsed[2];
                        psd0 = ks.stdUsed[0]; psd1 = ks.stdUsed[1]; psd2 = ks.stdUsed[2];
                        if (strategy == SafeRangeTest.Strategy.SAFE_RANGE) {
                            pg0 = ks.lastGuard[0]; pg1 = ks.lastGuard[1]; pg2 = ks.lastGuard[2];
                        }
                    }

                    if (skip) {
                        pairsSkipped++;
                        rowsSkippedMatching += ks.rowCount;
                        ks.lastStatus = MicroBatch.CellStatus.PROVEN_UNCHANGED;
                        ks.lastFlips = 0;
                        if (recordCert) {
                            certWriter.addEntry(batch.batchId, ks.keyId, ks.rowCount,
                                    pm0, pm1, pm2, pz0, pz1, pz2,
                                    pmu0, pmu1, pmu2, psd0, psd1, psd2,
                                    mu0, mu1, mu2, sd0, sd1, sd2,
                                    pg0, pg1, pg2, BinaryCertFormat.DECISION_SKIPPED);
                        }
                        continue;
                    }

                    pairsRescored++;
                    rowsRescored += ks.rowCount;
                    rescoredAny = true;

                    double inv0 = nextSnap.invStd(ks.keyId, 0);
                    double inv1 = nextSnap.invStd(ks.keyId, 1);
                    double inv2 = nextSnap.invStd(ks.keyId, 2);

                    BatchScorer.resetDirectionalMargins(mTmp, mlTmp, mrTmp, zMinTmp, zTmp, zSigMaxTmp);
                    int keyFlips = 0;
                    for (int r = 0; r < ks.rowCount; r++) {
                        int idx = batch.keyRowIndices[ks.rowStart + r];
                        float z0 = sd0 > 0.0 ? (float) ((batch.cpu[idx] - mu0) * inv0) : 0.0f;
                        float z1 = sd1 > 0.0 ? (float) ((batch.mem[idx] - mu1) * inv1) : 0.0f;
                        float z2 = sd2 > 0.0 ? (float) ((batch.latency[idx] - mu2) * inv2) : 0.0f;
                        float isErr = batch.statusCode[idx] >= 400 ? 1.0f : 0.0f;

                        double newScore = recordMargins
                                ? scorer.scoreRowDirectional(z0, z1, z2, isErr, mTmp, mlTmp, mrTmp, zMinTmp, zTmp, zSigMaxTmp, true)
                                : scorer.scoreRow(z0, z1, z2, isErr, null, null, false);
                        boolean newFlag = newScore < 0.0;
                        if (newFlag != batch.flags[idx]) {
                            keyFlips++;
                            batchFlipsNow++;
                            decisionFlips++;
                        }
                        batch.scores[idx] = newScore;
                        batch.flags[idx] = newFlag;
                    }

                    if (recordMargins) {
                        System.arraycopy(mTmp, 0, ks.m, 0, 3);
                        System.arraycopy(mlTmp, 0, ks.mLeft, 0, 3);
                        System.arraycopy(mrTmp, 0, ks.mRight, 0, 3);
                        System.arraycopy(zMinTmp, 0, ks.zMin, 0, 3);
                        System.arraycopy(zTmp, 0, ks.zMax, 0, 3);
                        System.arraycopy(zSigMaxTmp, 0, ks.zSignedMax, 0, 3);
                    }
                    ks.meanUsed[0] = mu0; ks.meanUsed[1] = mu1; ks.meanUsed[2] = mu2;
                    ks.stdUsed[0] = sd0; ks.stdUsed[1] = sd1; ks.stdUsed[2] = sd2;
                    ks.versionUsed = nextSnap.versionId();
                    ks.lastFlips = keyFlips;
                    ks.lastStatus = keyFlips > 0
                            ? MicroBatch.CellStatus.DECISION_FLIPPED
                            : MicroBatch.CellStatus.RESCORED;
                    if (recordCert) {
                        certWriter.addEntry(batch.batchId, ks.keyId, ks.rowCount,
                                pm0, pm1, pm2, pz0, pz1, pz2,
                                pmu0, pmu1, pmu2, psd0, psd1, psd2,
                                mu0, mu1, mu2, sd0, sd1, sd2,
                                pg0, pg1, pg2, BinaryCertFormat.DECISION_RESCORED);
                    }
                }

                // Hash this batch's scores ONCE per batch in bulk (instead of once per key!)
                if (recordCert && touchedAny) {
                    long hs0 = System.nanoTime();
                    if (scoreHashScratch.length < batch.size * 9) {
                        scoreHashScratch = new byte[batch.size * 9];
                    }
                    byte[] digest = BinaryCertFormat.hashBatchScoresBulk(
                            batch.scores, batch.flags, batch.size, scoreHashScratch, batchSha);
                    certWriter.addBatchDigest(batch.batchId, digest);
                    scoreHashAccNanos += System.nanoTime() - hs0;
                }

                if (!touchedAny) {
                    batch.setBatchStatus(MicroBatch.CellStatus.NOT_TOUCHED, 0);
                    batchesNotTouched++;
                } else if (!rescoredAny) {
                    batch.setBatchStatus(MicroBatch.CellStatus.PROVEN_UNCHANGED, 0);
                    batchesProvenUnchanged++;
                } else if (batchFlipsNow > 0) {
                    batch.setBatchStatus(MicroBatch.CellStatus.DECISION_FLIPPED, batchFlipsNow);
                    batchesRescored++;
                    batchesFlipped++;
                } else {
                    batch.setBatchStatus(MicroBatch.CellStatus.RESCORED, 0);
                    batchesRescored++;
                }
            }

            if (!removals.isEmpty()) {
                totalRepairs.incrementAndGet();
                totalFlips.addAndGet(decisionFlips);
                if (recordCert) {
                    long sh0 = System.nanoTime();
                    byte[] bin = certWriter.finish();
                    byte[] hash32 = java.util.Arrays.copyOf(certWriter.lastHashBytes(), BinaryCertFormat.HASH_SIZE);
                    lastCertSerializeHashNanos = System.nanoTime() - sh0;
                    lastScoreHashNanos = scoreHashAccNanos;
                    long seq = certificateStore.nextSequence();
                    try {
                        certificateStore.appendBinary(seq, bin, hash32);
                        lastCertificateBytes = bin;
                        lastCertificateHashBytes = hash32;
                        lastCertificateSeq = seq;
                    } catch (IOException e) {
                        throw new IllegalStateException("Failed to persist binary repair certificate", e);
                    }
                }
            }

            long elapsed = System.nanoTime() - t0;
            return new RepairReport(
                    strategy, confirmations.size(), admittedRemoved, touchedKeys.size(),
                    batchesChecked, batchesNotTouched, batchesProvenUnchanged, batchesRescored, batchesFlipped,
                    pairsChecked, pairsSkipped, pairsRescored,
                    rowsTotal, rowsRescored, rowsSkippedMatching,
                    decisionFlips, elapsed, nextSnap.versionId(), removals
            );
        } finally {
            versionManager.releaseSnapshot(nextSnap);
        }
    }

    private void addFlagged(FlaggedEvent ev) {
        recentFlagged.addFirst(ev);
        while (recentFlagged.size() > 80) {
            recentFlagged.removeLast();
        }
    }

    public synchronized List<MicroBatch> retainedBatches() {
        return List.copyOf(retained);
    }

    public synchronized Map<Long, CertificateVerifier.RetainedBatchView> retainedBatchViews() {
        Map<Long, CertificateVerifier.RetainedBatchView> map = new LinkedHashMap<>();
        for (MicroBatch b : retained) {
            int nKeys = b.keyStates.length;
            int[] starts = new int[nKeys];
            int[] counts = new int[nKeys];
            for (int i = 0; i < nKeys; i++) {
                starts[i] = b.keyStates[i].rowStart;
                counts[i] = b.keyStates[i].rowCount;
            }
            map.put(b.batchId, new CertificateVerifier.RetainedBatchView(
                    b.batchId, b.size, b.keyId, b.cpu, b.mem, b.latency, b.statusCode,
                    b.scores, b.flags, b.uniqueKeyIds, starts, counts, b.keyRowIndices));
        }
        return map;
    }

    public synchronized List<FlaggedEvent> recentFlaggedEvents() {
        return List.copyOf(recentFlagged);
    }

    public synchronized double avgBatchLatencyMs() {
        if (recentBatchLatenciesMs.isEmpty()) return 0.0;
        double s = 0.0;
        for (double v : recentBatchLatenciesMs) s += v;
        return s / recentBatchLatenciesMs.size();
    }

    public synchronized double p99BatchLatencyMs() {
        if (recentBatchLatenciesMs.isEmpty()) return 0.0;
        List<Double> copy = new ArrayList<>(recentBatchLatenciesMs);
        Collections.sort(copy);
        int idx = Math.min(copy.size() - 1, (int) Math.ceil(copy.size() * 0.99) - 1);
        return copy.get(Math.max(0, idx));
    }

    public long totalEventsScored() {
        return totalEventsScored.get();
    }

    public long totalFlagged() {
        return totalFlagged.get();
    }

    public long totalRepairs() {
        return totalRepairs.get();
    }

    public long totalFlips() {
        return totalFlips.get();
    }

    public KeyDictionary dictionary() {
        return dictionary;
    }

    public BaselineVersionManager versionManager() {
        return versionManager;
    }

    @Override
    public synchronized void close() {
        for (MicroBatch b : retained) {
            b.close();
        }
        retained.clear();
        versionManager.reapFreed();
    }
}
