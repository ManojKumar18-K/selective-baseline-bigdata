package com.sbr.core;

import com.sbr.repair.SafeRangeTest;

/**
 * Phase 4: Interval-Bounded Compensated Baseline (Certified Reverse Chan).
 *
 * Plain IEEE-754 reverse Chan removal (M2R = M2A - M2B - ...) can suffer catastrophic
 * cancellation after removing large spikes, silently turning M2R inaccurate or negative.
 *
 * This class tracks per-key shifted sums with Neumaier compensation AND conservative
 * rounding-error bounds accumulated over the FULL magnitude history (never subtracted!):
 *   - offset c[f] anchored on the first admitted observation (keeps shifted values small)
 *   - sum[f] = sum(x - c) with compensation sumComp[f], plus absSum[f] = sum(|x - c|) over all ops
 *   - sumSq[f] = sum((x - c)^2) with compensation sumSqComp[f], plus absSq[f] = sum((x - c)^2) over all ops
 *
 * From these we derive provably conservative intervals:
 *   [meanLo, meanHi]  and  [stdLo, stdHi]
 * plugged directly into SafeRangeTest.isIntervalDirectionalFeatureSafe(...).
 * When a key's relative interval width crosses rebuildThreshold, needsRebuild() returns true
 * so the caller can rebuild a clean exact snapshot for that key from retained/historical data.
 */
public final class CompensatedBaseline {

    public static final int N_CONT = 3;
    // Conservative Higham-style per-operation rounding factor in IEEE-754 binary64 (eps = 2^-52)
    private static final double UNIT_ROUNDOFF = 1.1102230246251565e-16; // 2^-53
    private static final double SAFETY_MULT = 16.0;

    public static final class Interval {
        public final double lo;
        public final double hi;

        public Interval(double lo, double hi) {
            this.lo = lo;
            this.hi = hi;
        }

        public double width() {
            return hi - lo;
        }

        public double mid() {
            return 0.5 * (lo + hi);
        }

        public double relativeWidth() {
            double denom = Math.max(1.0, Math.max(Math.abs(lo), Math.abs(hi)));
            return (hi - lo) / denom;
        }
    }

    public static final class KeyState {
        public long count;
        public long totalOps;
        public boolean anchored;
        public final double[] anchor = new double[N_CONT];
        // Neumaier compensated shifted sums
        public final double[] sum = new double[N_CONT];
        public final double[] sumComp = new double[N_CONT];
        public final double[] sumSq = new double[N_CONT];
        public final double[] sumSqComp = new double[N_CONT];
        // Monotonic magnitude accumulators (ONLY grow on both admit and remove!)
        public final double[] absSum = new double[N_CONT];
        public final double[] absSq = new double[N_CONT];

        public KeyState copy() {
            KeyState c = new KeyState();
            c.count = this.count;
            c.totalOps = this.totalOps;
            c.anchored = this.anchored;
            System.arraycopy(this.anchor, 0, c.anchor, 0, N_CONT);
            System.arraycopy(this.sum, 0, c.sum, 0, N_CONT);
            System.arraycopy(this.sumComp, 0, c.sumComp, 0, N_CONT);
            System.arraycopy(this.sumSq, 0, c.sumSq, 0, N_CONT);
            System.arraycopy(this.sumSqComp, 0, c.sumSqComp, 0, N_CONT);
            System.arraycopy(this.absSum, 0, c.absSum, 0, N_CONT);
            System.arraycopy(this.absSq, 0, c.absSq, 0, N_CONT);
            return c;
        }
    }

    private final KeyState[] states;

    public CompensatedBaseline(int keyCount) {
        this.states = new KeyState[keyCount];
        for (int k = 0; k < keyCount; k++) {
            this.states[k] = new KeyState();
        }
    }

    public KeyState state(int keyId) {
        return states[keyId];
    }

    public void admit(int keyId, double cpu, double mem, double lat) {
        KeyState s = states[keyId];
        double[] x = {cpu, mem, lat};
        if (!s.anchored) {
            s.anchored = true;
            s.anchor[0] = cpu;
            s.anchor[1] = mem;
            s.anchor[2] = lat;
        }
        s.count++;
        s.totalOps++;
        for (int f = 0; f < N_CONT; f++) {
            double d = x[f] - s.anchor[f];
            double d2 = d * d;
            neumaierAdd(s.sum, s.sumComp, f, d);
            neumaierAdd(s.sumSq, s.sumSqComp, f, d2);
            s.absSum[f] += Math.abs(d);
            s.absSq[f] += d2;
        }
    }

    public void remove(int keyId, double cpu, double mem, double lat) {
        KeyState s = states[keyId];
        if (s.count <= 0) {
            return;
        }
        double[] x = {cpu, mem, lat};
        s.count--;
        s.totalOps++;
        for (int f = 0; f < N_CONT; f++) {
            double d = x[f] - s.anchor[f];
            double d2 = d * d;
            neumaierAdd(s.sum, s.sumComp, f, -d);
            neumaierAdd(s.sumSq, s.sumSqComp, f, -d2);
            // Monotonic error tracking: subtracting a huge spike GROWS cancellation error bound!
            s.absSum[f] += Math.abs(d);
            s.absSq[f] += d2;
        }
        if (s.count == 0) {
            // Preserve totalOps and abs accumulators only if caller wants audit; clear values safely
            for (int f = 0; f < N_CONT; f++) {
                s.sum[f] = 0.0;
                s.sumComp[f] = 0.0;
                s.sumSq[f] = 0.0;
                s.sumSqComp[f] = 0.0;
            }
        }
    }

    /**
     * Exact reverse-Chan batch removal for a subset accumulator anchored at the key's offset.
     */
    public void removeValues(int keyId, double[] cpu, double[] mem, double[] lat, int count) {
        for (int i = 0; i < count; i++) {
            remove(keyId, cpu[i], mem[i], lat[i]);
        }
    }

    public Interval meanInterval(int keyId, int f) {
        KeyState s = states[keyId];
        if (s.count <= 0) {
            return new Interval(0.0, 0.0);
        }
        double S = s.sum[f] + s.sumComp[f];
        double errS = SAFETY_MULT * UNIT_ROUNDOFF * Math.max(1.0, (double) s.totalOps) * s.absSum[f];
        double muMid = s.anchor[f] + S / s.count;
        double errMu = errS / s.count + SAFETY_MULT * UNIT_ROUNDOFF * (Math.abs(s.anchor[f]) + Math.abs(muMid));
        double lo = Math.nextDown(muMid - errMu);
        double hi = Math.nextUp(muMid + errMu);
        return new Interval(lo, hi);
    }

    public Interval m2Interval(int keyId, int f) {
        KeyState s = states[keyId];
        if (s.count < 2) {
            return new Interval(0.0, 0.0);
        }
        double n = s.count;
        double S = s.sum[f] + s.sumComp[f];
        double Q = s.sumSq[f] + s.sumSqComp[f];
        double errS = SAFETY_MULT * UNIT_ROUNDOFF * Math.max(1.0, (double) s.totalOps) * s.absSum[f];
        double errQ = SAFETY_MULT * UNIT_ROUNDOFF * Math.max(1.0, (double) s.totalOps) * s.absSq[f];

        // S^2 / n bounds from [S - errS, S + errS]
        double sLo = S - errS;
        double sHi = S + errS;
        double s2Min;
        double s2Max = Math.max(sLo * sLo, sHi * sHi);
        if (sLo <= 0.0 && sHi >= 0.0) {
            s2Min = 0.0;
        } else {
            s2Min = Math.min(sLo * sLo, sHi * sHi);
        }

        double m2Lo = Math.max(0.0, Math.nextDown((Q - errQ) - s2Max / n));
        double m2Hi = Math.max(m2Lo, Math.nextUp((Q + errQ) - s2Min / n));
        return new Interval(m2Lo, m2Hi);
    }

    public Interval stdInterval(int keyId, int f) {
        KeyState s = states[keyId];
        if (s.count < 2) {
            return new Interval(0.0, 0.0);
        }
        Interval m2 = m2Interval(keyId, f);
        double denom = s.count - 1.0;
        double lo = m2.lo <= 0.0 ? 0.0 : Math.nextDown(Math.sqrt(m2.lo / denom));
        double hi = m2.hi <= 0.0 ? 0.0 : Math.nextUp(Math.sqrt(m2.hi / denom));
        if (lo < 0.0) lo = 0.0;
        return new Interval(lo, hi);
    }

    /**
     * Returns true when catastrophic cancellation has widened any continuous feature's
     * std interval beyond maxRelStdWidth (or collapsed stdLo to 0 while stdHi > 0),
     * signaling that a clean exact rebuild from raw rows is recommended for this key.
     */
    public boolean needsRebuild(int keyId, double maxRelStdWidth) {
        KeyState s = states[keyId];
        if (s.count < 2) {
            return false;
        }
        for (int f = 0; f < N_CONT; f++) {
            Interval st = stdInterval(keyId, f);
            if (st.hi > 0.0 && st.lo <= 0.0) {
                return true;
            }
            if (st.hi > 0.0 && (st.width() / st.hi) > maxRelStdWidth) {
                return true;
            }
        }
        return false;
    }

    /**
     * Evaluates the certified interval-bounded directional safe-range predicate for all 3 features.
     */
    public boolean isSliceSafeCertified(int keyId,
                                        double[] muOld, double[] sdOld,
                                        double[] mLeft, double[] mRight,
                                        double[] zMin, double[] zSignedMax) {
        for (int f = 0; f < N_CONT; f++) {
            Interval muI = meanInterval(keyId, f);
            Interval sdI = stdInterval(keyId, f);
            if (!SafeRangeTest.isIntervalDirectionalFeatureSafe(
                    muOld[f], sdOld[f], muI.lo, muI.hi, sdI.lo, sdI.hi,
                    mLeft[f], mRight[f], zMin[f], zSignedMax[f])) {
                return false;
            }
        }
        return true;
    }

    private static void neumaierAdd(double[] sum, double[] comp, int f, double x) {
        double s = sum[f];
        double t = s + x;
        if (Math.abs(s) >= Math.abs(x)) {
            comp[f] += (s - t) + x;
        } else {
            comp[f] += (x - t) + s;
        }
        sum[f] = t;
    }
}
