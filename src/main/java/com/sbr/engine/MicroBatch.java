package com.sbr.engine;

import com.sbr.core.BaselineSnapshot;

import java.util.Arrays;

/**
 * Immutable sealed micro-batch holding raw telemetry events, dense key index,
 * a retained reference to its initial baseline version, and per-(batch, key)
 * safe-range metadata updated whenever a key slice is scored or rescored.
 */
public final class MicroBatch implements AutoCloseable {

    public enum CellStatus {
        NOT_TOUCHED,
        PROVEN_UNCHANGED,
        RESCORED,
        DECISION_FLIPPED
    }

    public static final class KeyMarginState {
        public final int keyId;
        public final int rowStart;
        public final int rowCount;
        public final double[] m = {Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY};
        public final double[] mLeft = {Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY};
        public final double[] mRight = {Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY};
        public final double[] zMin = {Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY};
        public final double[] zMax = new double[3];
        public final double[] zSignedMax = {Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY};
        public final double[] meanUsed = new double[3];
        public final double[] stdUsed = new double[3];
        public long versionUsed;
        public CellStatus lastStatus = CellStatus.NOT_TOUCHED;
        // Optional Phase 2 margin-bucketed sub-slice index (null unless bucketed margins enabled)
        public com.sbr.repair.MarginBucketIndex bucketIndex;
        // Optional Phase 3 per-tree flag-invariant state (null unless flag-invariant mode enabled)
        public com.sbr.repair.FlagInvariantTreeState flagInvariantState;

        // Diagnostics for the Repair Tape detail view (last safe-range check)
        public double[] lastMeanNew = new double[3];
        public double[] lastStdNew = new double[3];
        public double[] lastLhs = new double[3];
        public double[] lastGuard = new double[3];
        public double[] lastRhs = new double[3];
        public boolean[] lastFeatureSafe = new boolean[3];
        public int lastFlips = 0;

        KeyMarginState(int keyId, int rowStart, int rowCount) {
            this.keyId = keyId;
            this.rowStart = rowStart;
            this.rowCount = rowCount;
        }
    }

    public final long batchId;
    public final long initialBaselineVersionId;
    public final int size;
    public final long[] eventIndex;
    public final long[] timestamp;
    public final int[] keyId;
    public final double[] cpu;
    public final double[] mem;
    public final double[] latency;
    public final int[] statusCode;
    public final byte[] isAnomaly; // ground truth only; never a model input

    // CSR-like index mapping uniqueKeyIds[u] -> keyRowIndices[keyStart..keyStart+keyCount)
    public final int[] uniqueKeyIds;
    public final int[] keyRowIndices;
    public final KeyMarginState[] keyStates;

    public final double[] scores;
    public final boolean[] flags;
    public final boolean[] admitted;

    private BaselineSnapshot pinnedBaseline;
    private CellStatus batchStatus = CellStatus.NOT_TOUCHED;
    private int batchFlips = 0;

    public MicroBatch(long batchId,
                      BaselineSnapshot retainedBaseline,
                      int size,
                      long[] eventIndex,
                      long[] timestamp,
                      int[] keyId,
                      double[] cpu,
                      double[] mem,
                      double[] latency,
                      int[] statusCode,
                      byte[] isAnomaly) {
        this.batchId = batchId;
        this.pinnedBaseline = retainedBaseline;
        this.initialBaselineVersionId = retainedBaseline.versionId();
        this.size = size;
        this.eventIndex = Arrays.copyOf(eventIndex, size);
        this.timestamp = Arrays.copyOf(timestamp, size);
        this.keyId = Arrays.copyOf(keyId, size);
        this.cpu = Arrays.copyOf(cpu, size);
        this.mem = Arrays.copyOf(mem, size);
        this.latency = Arrays.copyOf(latency, size);
        this.statusCode = Arrays.copyOf(statusCode, size);
        this.isAnomaly = Arrays.copyOf(isAnomaly, size);
        this.scores = new double[size];
        this.flags = new boolean[size];
        this.admitted = new boolean[size];

        // Build sorted CSR index over unique keys present in this batch
        Integer[] order = new Integer[size];
        for (int i = 0; i < size; i++) {
            order[i] = i;
        }
        Arrays.sort(order, (a, b) -> {
            int cmp = Integer.compare(this.keyId[a], this.keyId[b]);
            return cmp != 0 ? cmp : Integer.compare(a, b);
        });

        this.keyRowIndices = new int[size];
        int uniqueCount = 0;
        for (int i = 0; i < size; i++) {
            keyRowIndices[i] = order[i];
            if (i == 0 || this.keyId[order[i]] != this.keyId[order[i - 1]]) {
                uniqueCount++;
            }
        }

        this.uniqueKeyIds = new int[uniqueCount];
        this.keyStates = new KeyMarginState[uniqueCount];
        int u = 0;
        int start = 0;
        while (start < size) {
            int k = this.keyId[keyRowIndices[start]];
            int end = start + 1;
            while (end < size && this.keyId[keyRowIndices[end]] == k) {
                end++;
            }
            uniqueKeyIds[u] = k;
            keyStates[u] = new KeyMarginState(k, start, end - start);
            u++;
            start = end;
        }
    }

    public int findKeySlot(int targetKeyId) {
        return Arrays.binarySearch(uniqueKeyIds, targetKeyId);
    }

    public BaselineSnapshot pinnedBaseline() {
        return pinnedBaseline;
    }

    public void replacePinnedBaseline(BaselineSnapshot nextRetained) {
        if (this.pinnedBaseline != null) {
            this.pinnedBaseline.release();
        }
        this.pinnedBaseline = nextRetained;
    }

    public CellStatus batchStatus() {
        return batchStatus;
    }

    public int batchFlips() {
        return batchFlips;
    }

    public void setBatchStatus(CellStatus status, int flips) {
        this.batchStatus = status;
        this.batchFlips = flips;
    }

    @Override
    public void close() {
        if (pinnedBaseline != null) {
            pinnedBaseline.release();
            pinnedBaseline = null;
        }
    }
}
