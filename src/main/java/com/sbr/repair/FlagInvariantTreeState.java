package com.sbr.repair;

import com.sbr.model.IsolationForestModel;

import java.util.Arrays;

/**
 * Phase 3: Decision-Preserving ("Flag-Invariant") Safe-Range Repair with Partial Tree Rescoring.
 *
 * Instead of requiring ALL T trees to have identical split paths (all-or-nothing),
 * each (batch, key) slice tracks per-tree directional margins (mLeft[t][f], mRight[t][f]),
 * per-tree signed z-intervals [zMin[t][f], zSignedMax[t][f]], per-tree anchored baseline
 * (meanUsed[t][f], stdUsed[t][f]), and per-(row, tree) adjusted path lengths depth[r][t].
 *
 * When a key's baseline shifts to (muNew, sdNew):
 *   1. Identify safe trees S (exact depth unchanged!) vs suspect trees U.
 *   2. For each row, compute exact guaranteed depth bounds [D_lo, D_hi] by substituting
 *      [minPossibleDepth[t], maxPossibleDepth[t]] for every suspect tree t in U.
 *   3. If score(D_lo) > 0 (provably normal) or score(D_hi) < 0 (provably anomalous) for
 *      every row, ZERO trees are rescored — the anomaly flags are provably unchanged!
 *   4. Otherwise, rescore ONLY the suspect trees U (largest maxDepthSwing first) and
 *      update ONLY those trees' anchors, keeping all safe trees anchored to their own
 *      last-scored baseline (sound across arbitrarily many sequential repairs).
 */
public final class FlagInvariantTreeState {

    public static final class RepairStats {
        public final int totalTrees;
        public final int safeTrees;
        public final int suspectTrees;
        public final int treesRescored;
        public final int rowsSkippedByFlagBound;
        public final int rowsFlagFlipped;
        public final boolean fullyProvenFlagUnchanged;

        public RepairStats(int totalTrees, int safeTrees, int suspectTrees, int treesRescored,
                           int rowsSkippedByFlagBound, int rowsFlagFlipped,
                           boolean fullyProvenFlagUnchanged) {
            this.totalTrees = totalTrees;
            this.safeTrees = safeTrees;
            this.suspectTrees = suspectTrees;
            this.treesRescored = treesRescored;
            this.rowsSkippedByFlagBound = rowsSkippedByFlagBound;
            this.rowsFlagFlipped = rowsFlagFlipped;
            this.fullyProvenFlagUnchanged = fullyProvenFlagUnchanged;
        }
    }

    private final IsolationForestModel model;
    private final int nRows;
    private final int nTrees;
    private final int[] globalRowIndices;
    private final double[] avgPathLengthTable;

    // Per-tree anchored metadata (index: [tree][feature])
    private final double[][] mLeft;
    private final double[][] mRight;
    private final double[][] zMin;
    private final double[][] zSignedMax;
    private final double[][] meanUsed;
    private final double[][] stdUsed;

    // Per-(row, tree) cached adjusted path lengths (depth + c(n_leaf))
    private final double[][] treeDepths;
    private final boolean[] curFlags;

    // Pre-sorted tree evaluation order (largest maxDepthSwing first to tighten bounds fast)
    private final int[] treeOrderBySwing;

    public FlagInvariantTreeState(IsolationForestModel model,
                                  int[] globalRowIndices,
                                  double[] cpu, double[] mem, double[] lat, int[] statusCode,
                                  double mu0, double mu1, double mu2,
                                  double sd0, double sd1, double sd2,
                                  double[] outScores, boolean[] outFlags) {
        this.model = model;
        this.globalRowIndices = globalRowIndices;
        this.nRows = globalRowIndices.length;
        this.nTrees = model.getEstimatorsCount();

        int maxS = model.getMaxSamples();
        this.avgPathLengthTable = new double[maxS + 1];
        for (int n = 0; n <= maxS; n++) {
            avgPathLengthTable[n] = IsolationForestModel.averagePathLength(n);
        }

        this.mLeft = new double[nTrees][3];
        this.mRight = new double[nTrees][3];
        this.zMin = new double[nTrees][3];
        this.zSignedMax = new double[nTrees][3];
        this.meanUsed = new double[nTrees][3];
        this.stdUsed = new double[nTrees][3];
        this.treeDepths = new double[nRows][nTrees];
        this.curFlags = new boolean[nRows];

        Integer[] order = new Integer[nTrees];
        IsolationForestModel.Tree[] trees = model.getTrees();
        for (int t = 0; t < nTrees; t++) order[t] = t;
        Arrays.sort(order, (a, b) -> Double.compare(trees[b].maxDepthSwing, trees[a].maxDepthSwing));
        this.treeOrderBySwing = new int[nTrees];
        for (int i = 0; i < nTrees; i++) treeOrderBySwing[i] = order[i];

        double inv0 = sd0 > 0.0 ? 1.0 / sd0 : 0.0;
        double inv1 = sd1 > 0.0 ? 1.0 / sd1 : 0.0;
        double inv2 = sd2 > 0.0 ? 1.0 / sd2 : 0.0;

        for (int t = 0; t < nTrees; t++) {
            scoreTreeAllRows(t, cpu, mem, lat, statusCode, mu0, mu1, mu2, sd0, sd1, sd2, inv0, inv1, inv2);
        }

        for (int r = 0; r < nRows; r++) {
            double totalD = 0.0;
            for (int t = 0; t < nTrees; t++) totalD += treeDepths[r][t];
            double s = scoreFromTotalDepth(totalD);
            boolean f = s < 0.0;
            curFlags[r] = f;
            int idx = globalRowIndices[r];
            outScores[idx] = s;
            outFlags[idx] = f;
        }
    }

    private void scoreTreeAllRows(int t,
                                  double[] cpu, double[] mem, double[] lat, int[] statusCode,
                                  double mu0, double mu1, double mu2,
                                  double sd0, double sd1, double sd2,
                                  double inv0, double inv1, double inv2) {
        Arrays.fill(mLeft[t], Double.POSITIVE_INFINITY);
        Arrays.fill(mRight[t], Double.POSITIVE_INFINITY);
        Arrays.fill(zMin[t], Double.POSITIVE_INFINITY);
        Arrays.fill(zSignedMax[t], Double.NEGATIVE_INFINITY);

        IsolationForestModel.Tree tree = model.getTrees()[t];
        int[] left = tree.childrenLeft;
        int[] right = tree.childrenRight;
        int[] feat = tree.feature;
        double[] thresh = tree.threshold;
        int[] nSamples = tree.nNodeSamples;

        for (int r = 0; r < nRows; r++) {
            int idx = globalRowIndices[r];
            float z0 = sd0 > 0.0 ? (float) ((cpu[idx] - mu0) * inv0) : 0.0f;
            float z1 = sd1 > 0.0 ? (float) ((mem[idx] - mu1) * inv1) : 0.0f;
            float z2 = sd2 > 0.0 ? (float) ((lat[idx] - mu2) * inv2) : 0.0f;
            float isErr = statusCode[idx] >= 400 ? 1.0f : 0.0f;

            if (z0 < zMin[t][0]) zMin[t][0] = z0;
            if (z1 < zMin[t][1]) zMin[t][1] = z1;
            if (z2 < zMin[t][2]) zMin[t][2] = z2;
            if (z0 > zSignedMax[t][0]) zSignedMax[t][0] = z0;
            if (z1 > zSignedMax[t][1]) zSignedMax[t][1] = z1;
            if (z2 > zSignedMax[t][2]) zSignedMax[t][2] = z2;

            int node = 0;
            int depth = 0;
            while (left[node] != -1) {
                int f = feat[node];
                double val = f == 0 ? z0 : (f == 1 ? z1 : (f == 2 ? z2 : isErr));
                double th = thresh[node];
                boolean goLeft = val <= th;
                if (f < 3) {
                    if (goLeft) {
                        double dL = th - val;
                        if (dL < mLeft[t][f]) mLeft[t][f] = dL;
                    } else {
                        double dR = val - th;
                        if (dR < mRight[t][f]) mRight[t][f] = dR;
                    }
                }
                node = goLeft ? left[node] : right[node];
                depth++;
            }
            int ls = nSamples[node];
            double adj = ls < avgPathLengthTable.length
                    ? avgPathLengthTable[ls]
                    : IsolationForestModel.averagePathLength(ls);
            treeDepths[r][t] = depth + adj;
        }

        meanUsed[t][0] = mu0; meanUsed[t][1] = mu1; meanUsed[t][2] = mu2;
        stdUsed[t][0] = sd0; stdUsed[t][1] = sd1; stdUsed[t][2] = sd2;
    }

    /**
     * Incrementally repairs anomaly flags under a new baseline (muNew, sdNew).
     * Guarantees ZERO flag mismatches vs full replay of all T trees while skipping
     * provably unaffected trees and stopping early as soon as every row's flag is decided.
     */
    public RepairStats repairFlags(double[] cpu, double[] mem, double[] lat, int[] statusCode,
                                   double mu0, double mu1, double mu2,
                                   double sd0, double sd1, double sd2,
                                   double[] outScores, boolean[] outFlags) {
        if (nRows == 0) {
            return new RepairStats(nTrees, nTrees, 0, 0, 0, 0, true);
        }
        IsolationForestModel.Tree[] trees = model.getTrees();

        // Step 1: Partition trees into safe (exact depth unchanged) vs suspect (might flip)
        boolean[] isSafe = new boolean[nTrees];
        int safeCount = 0;
        int suspectCount = 0;
        double[] rowSafeDepth = new double[nRows];
        double suspectMinSum = 0.0;
        double suspectMaxSum = 0.0;

        for (int t = 0; t < nTrees; t++) {
            boolean ok = SafeRangeTest.isDirectionalFeatureSafe(
                    meanUsed[t][0], stdUsed[t][0], mu0, sd0, mLeft[t][0], mRight[t][0], zMin[t][0], zSignedMax[t][0])
                    && SafeRangeTest.isDirectionalFeatureSafe(
                    meanUsed[t][1], stdUsed[t][1], mu1, sd1, mLeft[t][1], mRight[t][1], zMin[t][1], zSignedMax[t][1])
                    && SafeRangeTest.isDirectionalFeatureSafe(
                    meanUsed[t][2], stdUsed[t][2], mu2, sd2, mLeft[t][2], mRight[t][2], zMin[t][2], zSignedMax[t][2]);
            isSafe[t] = ok;
            if (ok) {
                safeCount++;
                for (int r = 0; r < nRows; r++) rowSafeDepth[r] += treeDepths[r][t];
            } else {
                suspectCount++;
                suspectMinSum += trees[t].minPossibleDepth;
                suspectMaxSum += trees[t].maxPossibleDepth;
            }
        }

        if (suspectCount == 0) {
            return new RepairStats(nTrees, safeCount, 0, 0, nRows, 0, true);
        }

        // Step 2: Check whether worst-case bounds over ALL suspect trees already prove every flag unchanged
        int undecided = 0;
        boolean[] decided = new boolean[nRows];
        int flips = 0;
        final double guardScore = 1e-12;

        for (int r = 0; r < nRows; r++) {
            double sLo = scoreFromTotalDepth(rowSafeDepth[r] + suspectMinSum);
            double sHi = scoreFromTotalDepth(rowSafeDepth[r] + suspectMaxSum);
            if (sLo > guardScore) {
                decided[r] = true;
                if (curFlags[r]) {
                    flips++;
                    curFlags[r] = false;
                    outFlags[globalRowIndices[r]] = false;
                }
            } else if (sHi < -guardScore) {
                decided[r] = true;
                if (!curFlags[r]) {
                    flips++;
                    curFlags[r] = true;
                    outFlags[globalRowIndices[r]] = true;
                }
            } else {
                undecided++;
            }
        }

        if (undecided == 0) {
            // Safe trees stay anchored to their own baseline; suspect trees keep their OLD anchor too!
            return new RepairStats(nTrees, safeCount, suspectCount, 0, nRows, flips, true);
        }

        // Step 3: Rescore ONLY suspect trees (largest maxDepthSwing first) until all rows are decided
        double inv0 = sd0 > 0.0 ? 1.0 / sd0 : 0.0;
        double inv1 = sd1 > 0.0 ? 1.0 / sd1 : 0.0;
        double inv2 = sd2 > 0.0 ? 1.0 / sd2 : 0.0;
        int treesRescored = 0;
        double remMin = suspectMinSum;
        double remMax = suspectMaxSum;

        for (int t : treeOrderBySwing) {
            if (isSafe[t]) continue;
            scoreTreeAllRows(t, cpu, mem, lat, statusCode, mu0, mu1, mu2, sd0, sd1, sd2, inv0, inv1, inv2);
            treesRescored++;
            remMin -= trees[t].minPossibleDepth;
            remMax -= trees[t].maxPossibleDepth;

            undecided = 0;
            for (int r = 0; r < nRows; r++) {
                rowSafeDepth[r] += treeDepths[r][t];
                if (decided[r]) continue;
                double sLo = scoreFromTotalDepth(rowSafeDepth[r] + remMin);
                double sHi = scoreFromTotalDepth(rowSafeDepth[r] + remMax);
                if (sLo > guardScore) {
                    decided[r] = true;
                    if (curFlags[r]) {
                        flips++;
                        curFlags[r] = false;
                        outFlags[globalRowIndices[r]] = false;
                    }
                } else if (sHi < -guardScore) {
                    decided[r] = true;
                    if (!curFlags[r]) {
                        flips++;
                        curFlags[r] = true;
                        outFlags[globalRowIndices[r]] = true;
                    }
                } else {
                    undecided++;
                }
            }
            if (undecided == 0) {
                break;
            }
        }

        // If every suspect tree was rescored, rowSafeDepth[r] is the EXACT new total depth -> update scores too!
        if (treesRescored == suspectCount) {
            for (int r = 0; r < nRows; r++) {
                double exact = scoreFromTotalDepth(rowSafeDepth[r]);
                boolean exactFlag = exact < 0.0;
                int idx = globalRowIndices[r];
                if (exactFlag != curFlags[r]) {
                    flips++;
                    curFlags[r] = exactFlag;
                }
                outScores[idx] = exact;
                outFlags[idx] = exactFlag;
            }
        }

        return new RepairStats(nTrees, safeCount, suspectCount, treesRescored, 0, flips, false);
    }

    private double scoreFromTotalDepth(double totalDepth) {
        double meanDepth = totalDepth / nTrees;
        double scoreSample = -Math.pow(2.0, -meanDepth / model.getAvgPathLengthMaxSamples());
        return scoreSample - model.getOffset();
    }

    public int rowCount() {
        return nRows;
    }

    public int treeCount() {
        return nTrees;
    }
}
