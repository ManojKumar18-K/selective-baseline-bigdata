package com.sbr.engine;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import com.sbr.model.IsolationForestModel;

import java.nio.FloatBuffer;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;

/**
 * Scores preallocated direct FloatBuffer feature tensors using either ONNX Runtime Java
 * (in-process) or the flat-array IsolationForest tree walker (optionally recording safe-range margins).
 */
public final class BatchScorer implements AutoCloseable {

    private final IsolationForestModel treeModel;
    private final OrtEnvironment ortEnv;
    private final OrtSession ortSession;
    private final String onnxInputName;
    private final double[] avgPathLengthTable;

    public BatchScorer(Path treesPath, Path onnxPath) throws Exception {
        this.treeModel = IsolationForestModel.load(treesPath);
        int maxS = treeModel.getMaxSamples();
        this.avgPathLengthTable = new double[maxS + 1];
        for (int n = 0; n <= maxS; n++) {
            avgPathLengthTable[n] = IsolationForestModel.averagePathLength(n);
        }
        if (onnxPath != null) {
            this.ortEnv = OrtEnvironment.getEnvironment();
            OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
            this.ortSession = ortEnv.createSession(onnxPath.toString(), opts);
            this.onnxInputName = ortSession.getInputNames().iterator().next();
        } else {
            this.ortEnv = null;
            this.ortSession = null;
            this.onnxInputName = null;
        }
    }

    public IsolationForestModel treeModel() {
        return treeModel;
    }

    public void scoreOnnx(FloatBuffer directFeatures, int rowCount, double[] outScores, boolean[] outFlags)
            throws OrtException {
        if (ortSession == null) {
            throw new IllegalStateException("ONNX session not initialized");
        }
        directFeatures.position(0).limit(rowCount * 4);
        try (OnnxTensor tensor = OnnxTensor.createTensor(ortEnv, directFeatures, new long[]{rowCount, 4});
             OrtSession.Result result = ortSession.run(Collections.singletonMap(onnxInputName, tensor))) {
            float[][] scores = (float[][]) result.get(1).getValue();
            for (int i = 0; i < rowCount; i++) {
                double s = scores[i][0];
                outScores[i] = s;
                outFlags[i] = s < 0.0;
            }
        } finally {
            directFeatures.clear();
        }
    }

    /**
     * Scores a single row using the tree model and optionally updates min distance m[0..2]
     * and max |z| zMax[0..2] for the safe-range test.
     */
    public double scoreRow(float z0, float z1, float z2, float isErr,
                           double[] mMin, double[] zMax, boolean recordMargins) {
        if (recordMargins) {
            double a0 = Math.abs((double) z0);
            double a1 = Math.abs((double) z1);
            double a2 = Math.abs((double) z2);
            if (a0 > zMax[0]) zMax[0] = a0;
            if (a1 > zMax[1]) zMax[1] = a1;
            if (a2 > zMax[2]) zMax[2] = a2;
        }

        IsolationForestModel.Tree[] trees = treeModel.getTrees();
        double totalDepth = 0.0;
        for (IsolationForestModel.Tree tree : trees) {
            int node = 0;
            int depth = 0;
            int[] left = tree.childrenLeft;
            int[] right = tree.childrenRight;
            int[] feat = tree.feature;
            double[] thresh = tree.threshold;

            while (left[node] != -1) {
                int f = feat[node];
                double val = switch (f) {
                    case 0 -> z0;
                    case 1 -> z1;
                    case 2 -> z2;
                    default -> isErr;
                };
                double t = thresh[node];
                if (recordMargins && f < 3) {
                    double d = Math.abs(val - t);
                    if (d < mMin[f]) {
                        mMin[f] = d;
                    }
                }
                node = (val <= t) ? left[node] : right[node];
                depth++;
            }
            int leafSamples = tree.nNodeSamples[node];
            double adj = leafSamples < avgPathLengthTable.length
                    ? avgPathLengthTable[leafSamples]
                    : IsolationForestModel.averagePathLength(leafSamples);
            totalDepth += depth + adj;
        }
        double meanDepth = totalDepth / treeModel.getEstimatorsCount();
        double scoreSample = -Math.pow(2.0, -meanDepth / treeModel.getAvgPathLengthMaxSamples());
        return scoreSample - treeModel.getOffset();
    }

    public void scoreBufferNoMargins(FloatBuffer features, int rowCount, double[] outScores, boolean[] outFlags) {
        for (int i = 0; i < rowCount; i++) {
            int base = i * 4;
            double s = scoreRow(
                    features.get(base),
                    features.get(base + 1),
                    features.get(base + 2),
                    features.get(base + 3),
                    null, null, false);
            outScores[i] = s;
            outFlags[i] = s < 0.0;
        }
    }

    public static void resetMargins(double[] mMin, double[] zMax) {
        Arrays.fill(mMin, Double.POSITIVE_INFINITY);
        Arrays.fill(zMax, 0.0);
    }

    public static void resetDirectionalMargins(double[] mMin, double[] mLeft, double[] mRight,
                                               double[] zMin, double[] zMax, double[] zSignedMax) {
        Arrays.fill(mMin, Double.POSITIVE_INFINITY);
        Arrays.fill(mLeft, Double.POSITIVE_INFINITY);
        Arrays.fill(mRight, Double.POSITIVE_INFINITY);
        Arrays.fill(zMin, Double.POSITIVE_INFINITY);
        Arrays.fill(zMax, 0.0);
        Arrays.fill(zSignedMax, Double.NEGATIVE_INFINITY);
    }

    /**
     * Scores a single row while recording BOTH undirected margin m[f] and directional
     * margins mLeft[f] (for splits taken left: z <= t) and mRight[f] (for splits taken
     * right: z > t), plus the signed interval [zMin[f], zSignedMax[f]] and max |z| zMax[f].
     */
    public double scoreRowDirectional(float z0, float z1, float z2, float isErr,
                                      double[] mMin, double[] mLeft, double[] mRight,
                                      double[] zMin, double[] zMax, double[] zSignedMax,
                                      boolean recordMargins) {
        if (recordMargins) {
            double v0 = z0, v1 = z1, v2 = z2;
            double a0 = Math.abs(v0), a1 = Math.abs(v1), a2 = Math.abs(v2);
            if (a0 > zMax[0]) zMax[0] = a0;
            if (a1 > zMax[1]) zMax[1] = a1;
            if (a2 > zMax[2]) zMax[2] = a2;
            if (v0 < zMin[0]) zMin[0] = v0;
            if (v1 < zMin[1]) zMin[1] = v1;
            if (v2 < zMin[2]) zMin[2] = v2;
            if (v0 > zSignedMax[0]) zSignedMax[0] = v0;
            if (v1 > zSignedMax[1]) zSignedMax[1] = v1;
            if (v2 > zSignedMax[2]) zSignedMax[2] = v2;
        }

        IsolationForestModel.Tree[] trees = treeModel.getTrees();
        double totalDepth = 0.0;
        for (IsolationForestModel.Tree tree : trees) {
            int node = 0;
            int depth = 0;
            int[] left = tree.childrenLeft;
            int[] right = tree.childrenRight;
            int[] feat = tree.feature;
            double[] thresh = tree.threshold;

            while (left[node] != -1) {
                int f = feat[node];
                double val = switch (f) {
                    case 0 -> z0;
                    case 1 -> z1;
                    case 2 -> z2;
                    default -> isErr;
                };
                double t = thresh[node];
                boolean goLeft = (val <= t);
                if (recordMargins && f < 3) {
                    if (goLeft) {
                        double dLeft = t - val;
                        if (dLeft < mLeft[f]) mLeft[f] = dLeft;
                        if (dLeft < mMin[f]) mMin[f] = dLeft;
                    } else {
                        double dRight = val - t;
                        if (dRight < mRight[f]) mRight[f] = dRight;
                        if (dRight < mMin[f]) mMin[f] = dRight;
                    }
                }
                node = goLeft ? left[node] : right[node];
                depth++;
            }
            int leafSamples = tree.nNodeSamples[node];
            double adj = leafSamples < avgPathLengthTable.length
                    ? avgPathLengthTable[leafSamples]
                    : IsolationForestModel.averagePathLength(leafSamples);
            totalDepth += depth + adj;
        }
        double meanDepth = totalDepth / treeModel.getEstimatorsCount();
        double scoreSample = -Math.pow(2.0, -meanDepth / treeModel.getAvgPathLengthMaxSamples());
        return scoreSample - treeModel.getOffset();
    }

    @Override
    public void close() {
        if (ortSession != null) {
            try {
                ortSession.close();
            } catch (OrtException ignored) {
            }
        }
    }
}
