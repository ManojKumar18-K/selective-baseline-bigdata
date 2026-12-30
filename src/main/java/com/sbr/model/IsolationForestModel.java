package com.sbr.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Path;

public final class IsolationForestModel {

    private static final double EULER_MASCHERONI = 0.5772156649015329;

    public static final class Tree {
        public final int nodeCount;
        public final int[] childrenLeft;
        public final int[] childrenRight;
        public final int[] feature;
        public final double[] threshold;
        public final int[] nNodeSamples;
        // Phase 3: static worst-case adjusted path length bounds for this tree (over all leaves)
        public double minPossibleDepth;
        public double maxPossibleDepth;
        public double maxDepthSwing;

        Tree(int nodeCount,
             int[] childrenLeft,
             int[] childrenRight,
             int[] feature,
             double[] threshold,
             int[] nNodeSamples) {
            this.nodeCount = nodeCount;
            this.childrenLeft = childrenLeft;
            this.childrenRight = childrenRight;
            this.feature = feature;
            this.threshold = threshold;
            this.nNodeSamples = nNodeSamples;
        }
    }

    private final int nEstimators;
    private final int maxSamples;
    private final int nFeatures;
    private final int errorStatusThreshold;
    private final double offset;
    private final double avgPathLengthMaxSamples;
    private final Tree[] trees;
    private final double[] avgPathLengthTable;

    private IsolationForestModel(int nEstimators,
                                 int maxSamples,
                                 int nFeatures,
                                 int errorStatusThreshold,
                                 double offset,
                                 double avgPathLengthMaxSamples,
                                 Tree[] trees) {
        this.nEstimators = nEstimators;
        this.maxSamples = maxSamples;
        this.nFeatures = nFeatures;
        this.errorStatusThreshold = errorStatusThreshold;
        this.offset = offset;
        this.avgPathLengthMaxSamples = avgPathLengthMaxSamples;
        this.trees = trees;
        this.avgPathLengthTable = new double[maxSamples + 1];
        for (int n = 0; n <= maxSamples; n++) {
            this.avgPathLengthTable[n] = averagePathLength(n);
        }
        // Precompute exact per-tree [minPossibleDepth, maxPossibleDepth] for flag-invariant partial rescoring
        for (Tree tree : trees) {
            double[] bounds = computeTreeDepthBounds(tree, avgPathLengthTable);
            tree.minPossibleDepth = bounds[0];
            tree.maxPossibleDepth = bounds[1];
            tree.maxDepthSwing = bounds[1] - bounds[0];
        }
    }

    private static double[] computeTreeDepthBounds(Tree tree, double[] cTable) {
        double minD = Double.POSITIVE_INFINITY;
        double maxD = Double.NEGATIVE_INFINITY;
        int[] stackNode = new int[tree.nodeCount];
        int[] stackDepth = new int[tree.nodeCount];
        int top = 0;
        stackNode[top] = 0;
        stackDepth[top] = 0;
        top++;
        while (top > 0) {
            top--;
            int node = stackNode[top];
            int depth = stackDepth[top];
            int left = tree.childrenLeft[node];
            if (left == -1) {
                int ns = tree.nNodeSamples[node];
                double adj = ns < cTable.length ? cTable[ns] : averagePathLength(ns);
                double total = depth + adj;
                if (total < minD) minD = total;
                if (total > maxD) maxD = total;
            } else {
                stackNode[top] = left;
                stackDepth[top] = depth + 1;
                top++;
                stackNode[top] = tree.childrenRight[node];
                stackDepth[top] = depth + 1;
                top++;
            }
        }
        if (minD > maxD) {
            return new double[]{0.0, 0.0};
        }
        return new double[]{minD, maxD};
    }

    public static IsolationForestModel load(Path path) throws IOException {
        ObjectMapper mapper = new ObjectMapper();
        JsonNode root = mapper.readTree(path.toFile());

        int nEstimators = root.get("n_estimators").asInt();
        int maxSamples = root.get("max_samples").asInt();
        int nFeatures = root.get("n_features").asInt();
        int errorStatusThreshold = root.get("error_status_threshold").asInt();
        double offset = root.get("offset").asDouble();
        double cMax = root.get("avg_path_length_max_samples").asDouble();

        JsonNode treesNode = root.get("trees");
        Tree[] trees = new Tree[treesNode.size()];
        for (int i = 0; i < treesNode.size(); i++) {
            JsonNode t = treesNode.get(i);
            int nodeCount = t.get("node_count").asInt();
            trees[i] = new Tree(
                    nodeCount,
                    toIntArray(t.get("children_left"), nodeCount),
                    toIntArray(t.get("children_right"), nodeCount),
                    toIntArray(t.get("feature"), nodeCount),
                    toDoubleArray(t.get("threshold"), nodeCount),
                    toIntArray(t.get("n_node_samples"), nodeCount)
            );
        }

        return new IsolationForestModel(
                nEstimators, maxSamples, nFeatures, errorStatusThreshold, offset, cMax, trees);
    }

    private static int[] toIntArray(JsonNode node, int len) {
        int[] out = new int[len];
        for (int i = 0; i < len; i++) {
            out[i] = node.get(i).asInt();
        }
        return out;
    }

    private static double[] toDoubleArray(JsonNode node, int len) {
        double[] out = new double[len];
        for (int i = 0; i < len; i++) {
            out[i] = node.get(i).asDouble();
        }
        return out;
    }

    public static double averagePathLength(int n) {
        if (n <= 1) {
            return 0.0;
        }
        if (n == 2) {
            return 1.0;
        }
        return 2.0 * (Math.log(n - 1.0) + EULER_MASCHERONI) - (2.0 * (n - 1.0)) / n;
    }

    public double decisionFunction(float[] features) {
        double totalDepth = 0.0;
        for (Tree tree : trees) {
            int node = 0;
            int depth = 0;
            while (tree.childrenLeft[node] != -1) {
                int feat = tree.feature[node];
                // scikit-learn casts input features to float32 before comparing to float64 thresholds
                double val = features[feat];
                node = (val <= tree.threshold[node]) ? tree.childrenLeft[node] : tree.childrenRight[node];
                depth++;
            }
            int leafSamples = tree.nNodeSamples[node];
            double leafAdjustment = (leafSamples < avgPathLengthTable.length)
                    ? avgPathLengthTable[leafSamples]
                    : averagePathLength(leafSamples);
            totalDepth += depth + leafAdjustment;
        }
        double meanDepth = totalDepth / nEstimators;
        double scoreSample = -Math.pow(2.0, -meanDepth / avgPathLengthMaxSamples);
        return scoreSample - offset;
    }

    public boolean isAnomaly(float[] features) {
        return decisionFunction(features) < 0.0;
    }

    public int getEstimatorsCount() {
        return nEstimators;
    }

    public int getMaxSamples() {
        return maxSamples;
    }

    public int getFeatureCount() {
        return nFeatures;
    }

    public int getErrorStatusThreshold() {
        return errorStatusThreshold;
    }

    public double getOffset() {
        return offset;
    }

    public double getAvgPathLengthMaxSamples() {
        return avgPathLengthMaxSamples;
    }

    public Tree[] getTrees() {
        return trees;
    }
}
