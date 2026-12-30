package com.sbr.engine;

import com.sbr.core.BaselineSnapshot;
import jdk.incubator.vector.DoubleVector;
import jdk.incubator.vector.VectorSpecies;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.FloatBuffer;

/**
 * Phase 6: Zero-Gather Off-Heap Broadcast SIMD Join for CSR key-grouped micro-batches.
 *
 * Unlike OffHeapSimdJoin (which gathers baseline stats from off-heap MemorySegment per lane
 * for random keyIds), this strategy exploits contiguous key runs: it loads (mean, invStd)
 * ONCE per run and broadcasts them across all SIMD lanes via DoubleVector.broadcast().
 * Because invStd is stored as 0.0 whenever std <= 0.0, multiplying cleanly yields 0.0
 * without any branch or mask inside the inner vector loop.
 */
public final class OffHeapBroadcastSimdJoin implements JoinStrategy {

    private static final VectorSpecies<Double> SPECIES = DoubleVector.SPECIES_PREFERRED;
    private static final int LANES = SPECIES.length();

    private final BaselineSnapshot snapshot;
    private final double[] outBuf0 = new double[LANES];
    private final double[] outBuf1 = new double[LANES];
    private final double[] outBuf2 = new double[LANES];

    public OffHeapBroadcastSimdJoin(BaselineSnapshot snapshot) {
        this.snapshot = snapshot;
    }

    @Override
    public String name() {
        return "offheap_broadcast_simd";
    }

    public static int vectorLanes() {
        return LANES;
    }

    @Override
    public void buildFeatures(int[] keyIds,
                              double[] cpu,
                              double[] mem,
                              double[] latency,
                              int[] statusCode,
                              int count,
                              FloatBuffer outFeatures) {
        MemorySegment seg = snapshot.segment();
        long m0 = snapshot.offMean(0), m1 = snapshot.offMean(1), m2 = snapshot.offMean(2);
        long i0 = snapshot.offInvStd(0), i1 = snapshot.offInvStd(1), i2 = snapshot.offInvStd(2);

        int pos = 0;
        while (pos < count) {
            int k = keyIds[pos];
            int end = pos + 1;
            while (end < count && keyIds[end] == k) {
                end++;
            }
            emitKeyRun(seg, m0, m1, m2, i0, i1, i2, k, cpu, mem, latency, statusCode, pos, end, outFeatures);
            pos = end;
        }
    }

    /**
     * Direct zero-gather entry point for a contiguous single-key slice (e.g. a CSR bucket).
     */
    public void buildKeySliceFeatures(int keyId,
                                      double[] cpu,
                                      double[] mem,
                                      double[] latency,
                                      int[] statusCode,
                                      int start,
                                      int end,
                                      FloatBuffer outFeatures) {
        MemorySegment seg = snapshot.segment();
        emitKeyRun(seg,
                snapshot.offMean(0), snapshot.offMean(1), snapshot.offMean(2),
                snapshot.offInvStd(0), snapshot.offInvStd(1), snapshot.offInvStd(2),
                keyId, cpu, mem, latency, statusCode, start, end, outFeatures);
    }

    private void emitKeyRun(MemorySegment seg,
                            long m0, long m1, long m2,
                            long i0, long i1, long i2,
                            int keyId,
                            double[] cpu,
                            double[] mem,
                            double[] latency,
                            int[] statusCode,
                            int start,
                            int end,
                            FloatBuffer outFeatures) {
        long off = (long) keyId * 8L;
        double mu0 = seg.get(ValueLayout.JAVA_DOUBLE, m0 + off);
        double mu1 = seg.get(ValueLayout.JAVA_DOUBLE, m1 + off);
        double mu2 = seg.get(ValueLayout.JAVA_DOUBLE, m2 + off);
        // invStd is 0.0 whenever std <= 0.0 -> multiplying produces exact 0.0 with zero branches.
        double inv0 = seg.get(ValueLayout.JAVA_DOUBLE, i0 + off);
        double inv1 = seg.get(ValueLayout.JAVA_DOUBLE, i1 + off);
        double inv2 = seg.get(ValueLayout.JAVA_DOUBLE, i2 + off);

        int len = end - start;
        int i = start;
        if (len >= LANES) {
            DoubleVector vMu0 = DoubleVector.broadcast(SPECIES, mu0);
            DoubleVector vMu1 = DoubleVector.broadcast(SPECIES, mu1);
            DoubleVector vMu2 = DoubleVector.broadcast(SPECIES, mu2);
            DoubleVector vInv0 = DoubleVector.broadcast(SPECIES, inv0);
            DoubleVector vInv1 = DoubleVector.broadcast(SPECIES, inv1);
            DoubleVector vInv2 = DoubleVector.broadcast(SPECIES, inv2);

            int bound = start + SPECIES.loopBound(len);
            for (; i < bound; i += LANES) {
                if (inv0 > 0.0) {
                    DoubleVector.fromArray(SPECIES, cpu, i).sub(vMu0).mul(vInv0).intoArray(outBuf0, 0);
                } else {
                    java.util.Arrays.fill(outBuf0, 0.0);
                }
                if (inv1 > 0.0) {
                    DoubleVector.fromArray(SPECIES, mem, i).sub(vMu1).mul(vInv1).intoArray(outBuf1, 0);
                } else {
                    java.util.Arrays.fill(outBuf1, 0.0);
                }
                if (inv2 > 0.0) {
                    DoubleVector.fromArray(SPECIES, latency, i).sub(vMu2).mul(vInv2).intoArray(outBuf2, 0);
                } else {
                    java.util.Arrays.fill(outBuf2, 0.0);
                }

                for (int lane = 0; lane < LANES; lane++) {
                    int base = (i + lane) * 4;
                    outFeatures.put(base, (float) outBuf0[lane]);
                    outFeatures.put(base + 1, (float) outBuf1[lane]);
                    outFeatures.put(base + 2, (float) outBuf2[lane]);
                    outFeatures.put(base + 3, statusCode[i + lane] >= ERROR_STATUS_THRESHOLD ? 1.0f : 0.0f);
                }
            }
        }

        // Scalar tail
        for (; i < end; i++) {
            double z0 = inv0 > 0.0 ? (cpu[i] - mu0) * inv0 : 0.0;
            double z1 = inv1 > 0.0 ? (mem[i] - mu1) * inv1 : 0.0;
            double z2 = inv2 > 0.0 ? (latency[i] - mu2) * inv2 : 0.0;
            int base = i * 4;
            outFeatures.put(base, (float) z0);
            outFeatures.put(base + 1, (float) z1);
            outFeatures.put(base + 2, (float) z2);
            outFeatures.put(base + 3, statusCode[i] >= ERROR_STATUS_THRESHOLD ? 1.0f : 0.0f);
        }
    }
}
