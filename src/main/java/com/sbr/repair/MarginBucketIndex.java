package com.sbr.repair;

import java.util.Arrays;

/**
 * Partitions a single (batch, key) slice into K=4 logarithmic margin buckets so one
 * borderline event with tiny margin m no longer forces rescoring every safe row in
 * the slice (fixes the batch=4096 safe-range collapse).
 *
 * Each bucket independently maintains its own directional margins (mLeft, mRight),
 * signed z-score interval [zMin, zSignedMax], and the (meanUsed, stdUsed) baseline
 * anchored to the LAST ACTUAL SCORING of that bucket.
 */
public final class MarginBucketIndex {

    public static final int NUM_BUCKETS = 4;
    // Bucket upper bounds on a row's minimum continuous margin:
    //   0: [0, 1e-3), 1: [1e-3, 1e-2), 2: [1e-2, 1e-1), 3: [1e-1, +inf)
    private static final double[] BOUNDARIES = {1e-3, 1e-2, 1e-1};

    public static final class Bucket {
        public int[] rowIndices;
        public final double[] mLeft = {Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY};
        public final double[] mRight = {Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY};
        public final double[] zMin = {Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY};
        public final double[] zSignedMax = {Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY};
        public final double[] meanUsed = new double[3];
        public final double[] stdUsed = new double[3];
        public long versionUsed;

        Bucket(int[] rowIndices) {
            this.rowIndices = rowIndices;
        }

        public int size() {
            return rowIndices.length;
        }

        public void resetMargins() {
            Arrays.fill(mLeft, Double.POSITIVE_INFINITY);
            Arrays.fill(mRight, Double.POSITIVE_INFINITY);
            Arrays.fill(zMin, Double.POSITIVE_INFINITY);
            Arrays.fill(zSignedMax, Double.NEGATIVE_INFINITY);
        }

        public boolean isSafeFor(double muNew0, double muNew1, double muNew2,
                                 double sdNew0, double sdNew1, double sdNew2) {
            if (rowIndices.length == 0) {
                return true;
            }
            return SafeRangeTest.isDirectionalFeatureSafe(
                    meanUsed[0], stdUsed[0], muNew0, sdNew0, mLeft[0], mRight[0], zMin[0], zSignedMax[0])
                    && SafeRangeTest.isDirectionalFeatureSafe(
                    meanUsed[1], stdUsed[1], muNew1, sdNew1, mLeft[1], mRight[1], zMin[1], zSignedMax[1])
                    && SafeRangeTest.isDirectionalFeatureSafe(
                    meanUsed[2], stdUsed[2], muNew2, sdNew2, mLeft[2], mRight[2], zMin[2], zSignedMax[2]);
        }
    }

    public final Bucket[] buckets = new Bucket[NUM_BUCKETS];

    private MarginBucketIndex() {
    }

    public static int bucketForMargin(double minRowMargin) {
        if (!Double.isFinite(minRowMargin)) {
            return NUM_BUCKETS - 1;
        }
        if (minRowMargin < BOUNDARIES[0]) return 0;
        if (minRowMargin < BOUNDARIES[1]) return 1;
        if (minRowMargin < BOUNDARIES[2]) return 2;
        return 3;
    }

    /**
     * Builds disjoint buckets from per-row directional margins computed during initial scoring.
     */
    public static MarginBucketIndex buildFromRows(int[] globalRowIndices,
                                                  double[][] rowMLeft,
                                                  double[][] rowMRight,
                                                  double[][] rowZ,
                                                  double mu0, double mu1, double mu2,
                                                  double sd0, double sd1, double sd2,
                                                  long versionUsed) {
        int n = globalRowIndices.length;
        int[] counts = new int[NUM_BUCKETS];
        int[] assign = new int[n];
        for (int i = 0; i < n; i++) {
            double rMin = Double.POSITIVE_INFINITY;
            for (int f = 0; f < 3; f++) {
                double ml = rowMLeft[i][f];
                double mr = rowMRight[i][f];
                if (ml < rMin) rMin = ml;
                if (mr < rMin) rMin = mr;
            }
            int b = bucketForMargin(rMin);
            assign[i] = b;
            counts[b]++;
        }

        MarginBucketIndex idx = new MarginBucketIndex();
        int[] cursors = new int[NUM_BUCKETS];
        for (int b = 0; b < NUM_BUCKETS; b++) {
            idx.buckets[b] = new Bucket(new int[counts[b]]);
            idx.buckets[b].meanUsed[0] = mu0;
            idx.buckets[b].meanUsed[1] = mu1;
            idx.buckets[b].meanUsed[2] = mu2;
            idx.buckets[b].stdUsed[0] = sd0;
            idx.buckets[b].stdUsed[1] = sd1;
            idx.buckets[b].stdUsed[2] = sd2;
            idx.buckets[b].versionUsed = versionUsed;
        }

        for (int i = 0; i < n; i++) {
            int b = assign[i];
            Bucket bk = idx.buckets[b];
            bk.rowIndices[cursors[b]++] = globalRowIndices[i];
            for (int f = 0; f < 3; f++) {
                double ml = rowMLeft[i][f];
                double mr = rowMRight[i][f];
                double z = rowZ[i][f];
                if (ml < bk.mLeft[f]) bk.mLeft[f] = ml;
                if (mr < bk.mRight[f]) bk.mRight[f] = mr;
                if (z < bk.zMin[f]) bk.zMin[f] = z;
                if (z > bk.zSignedMax[f]) bk.zSignedMax[f] = z;
            }
        }
        return idx;
    }

    public int nonEmptyBucketCount() {
        int c = 0;
        for (Bucket b : buckets) {
            if (b.rowIndices.length > 0) c++;
        }
        return c;
    }
}
