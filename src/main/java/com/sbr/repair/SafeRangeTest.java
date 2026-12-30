package com.sbr.repair;

import com.sbr.engine.MicroBatch;

public final class SafeRangeTest {

    public enum Strategy {
        FULL_REPLAY,
        MATCHING_KEYS,
        SAFE_RANGE,
        DIRECTIONAL_SAFE_RANGE,
        BUCKETED_SAFE_RANGE,
        FLAG_INVARIANT_PARTIAL
    }

    private SafeRangeTest() {
    }

    /**
     * Tests whether every continuous feature (cpu, mem, latency) in a (batch, key) slice
     * is provably unaffected by changing from (meanUsed, stdUsed) to (meanNew, stdNew).
     * Records per-feature diagnostics onto the KeyMarginState for UI inspection.
     */
    public static boolean evaluate(MicroBatch.KeyMarginState state,
                                   double meanNew0, double meanNew1, double meanNew2,
                                   double stdNew0, double stdNew1, double stdNew2) {
        double[] mNew = {meanNew0, meanNew1, meanNew2};
        double[] sNew = {stdNew0, stdNew1, stdNew2};
        boolean allSafe = true;

        for (int f = 0; f < 3; f++) {
            double muOld = state.meanUsed[f];
            double sdOld = state.stdUsed[f];
            double muNew = mNew[f];
            double sdNew = sNew[f];
            double mj = state.m[f];
            double zj = state.zMax[f];

            state.lastMeanNew[f] = muNew;
            state.lastStdNew[f] = sdNew;

            // Explicit zero-variance guard: always rescore.
            if (sdOld <= 0.0 || sdNew <= 0.0 || !Double.isFinite(sdOld) || !Double.isFinite(sdNew)) {
                state.lastLhs[f] = Double.NaN;
                state.lastGuard[f] = 0.0;
                state.lastRhs[f] = 0.0;
                state.lastFeatureSafe[f] = false;
                allSafe = false;
                continue;
            }

            // No tree split on this continuous feature along any path in this slice.
            if (Double.isInfinite(mj)) {
                state.lastLhs[f] = Math.abs(muNew - muOld) + zj * Math.abs(sdNew - sdOld);
                state.lastGuard[f] = 0.0;
                state.lastRhs[f] = Double.POSITIVE_INFINITY;
                state.lastFeatureSafe[f] = true;
                continue;
            }

            if (mj <= 0.0) {
                state.lastLhs[f] = Math.abs(muNew - muOld) + zj * Math.abs(sdNew - sdOld);
                state.lastGuard[f] = 0.0;
                state.lastRhs[f] = 0.0;
                state.lastFeatureSafe[f] = false;
                allSafe = false;
                continue;
            }

            double lhs = Math.abs(muNew - muOld) + zj * Math.abs(sdNew - sdOld);
            double zUpper = Math.max(1.0, zj + Math.min(mj, 1e6));
            double scale = Math.max(1.0, Math.max(Math.max(Math.abs(muOld), Math.abs(muNew)), Math.max(sdOld, sdNew)));
            double guard = 2e-6 * zUpper * sdNew + 1e-9 * scale;
            double rhs = mj * sdNew;
            boolean safe = (lhs + guard) < rhs;

            state.lastLhs[f] = lhs;
            state.lastGuard[f] = guard;
            state.lastRhs[f] = rhs;
            state.lastFeatureSafe[f] = safe;
            if (!safe) {
                allSafe = false;
            }
        }
        return allSafe;
    }

    /**
     * Directional (signed) safe-range check using left/right split margins and signed [zMin, zSignedMax].
     * For z_new - z_old = (a + b * z_old) / stdNew where a = muOld - muNew and b = stdOld - stdNew:
     *   - Left splits (z_old <= t) can only flip if z moves UP by >= mLeft.
     *   - Right splits (z_old > t) can only flip if z moves DOWN by >= mRight.
     * Because (a + b * z) is linear in z, its extrema over [zMin, zSignedMax] occur at the endpoints.
     */
    public static boolean evaluateDirectional(MicroBatch.KeyMarginState state,
                                              double meanNew0, double meanNew1, double meanNew2,
                                              double stdNew0, double stdNew1, double stdNew2) {
        double[] mNew = {meanNew0, meanNew1, meanNew2};
        double[] sNew = {stdNew0, stdNew1, stdNew2};
        boolean allSafe = true;

        for (int f = 0; f < 3; f++) {
            double muOld = state.meanUsed[f];
            double sdOld = state.stdUsed[f];
            double muNew = mNew[f];
            double sdNew = sNew[f];
            double ml = state.mLeft[f];
            double mr = state.mRight[f];
            double zLo = state.zMin[f];
            double zHi = state.zSignedMax[f];

            state.lastMeanNew[f] = muNew;
            state.lastStdNew[f] = sdNew;

            boolean safe = isDirectionalFeatureSafe(muOld, sdOld, muNew, sdNew, ml, mr, zLo, zHi);

            double upShift = 0.0;
            double downShift = 0.0;
            double worstGuard = 0.0;
            double worstRhs = Double.POSITIVE_INFINITY;
            if (sdOld > 0.0 && sdNew > 0.0 && Double.isFinite(sdOld) && Double.isFinite(sdNew) && zLo <= zHi) {
                double a = muOld - muNew;
                double b = sdOld - sdNew;
                double shiftLo = a + b * zLo;
                double shiftHi = a + b * zHi;
                upShift = Math.max(0.0, Math.max(shiftLo, shiftHi));
                downShift = Math.max(0.0, Math.max(-shiftLo, -shiftHi));
                double zAbs = Math.max(Math.abs(zLo), Math.abs(zHi));
                double scale = Math.max(1.0, Math.max(Math.max(Math.abs(muOld), Math.abs(muNew)), Math.max(sdOld, sdNew)));
                if (Double.isFinite(ml)) {
                    double zUp = Math.max(1.0, zAbs + Math.min(Math.max(0.0, ml), 1e6));
                    worstGuard = Math.max(worstGuard, 2e-6 * zUp * sdNew + 1e-9 * scale);
                    worstRhs = Math.min(worstRhs, ml * sdNew);
                }
                if (Double.isFinite(mr)) {
                    double zUp = Math.max(1.0, zAbs + Math.min(Math.max(0.0, mr), 1e6));
                    worstGuard = Math.max(worstGuard, 2e-6 * zUp * sdNew + 1e-9 * scale);
                    worstRhs = Math.min(worstRhs, mr * sdNew);
                }
            }
            state.lastLhs[f] = Math.max(upShift, downShift);
            state.lastGuard[f] = worstGuard;
            state.lastRhs[f] = worstRhs;
            state.lastFeatureSafe[f] = safe;
            if (!safe) {
                allSafe = false;
            }
        }
        return allSafe;
    }

    /**
     * Exact single-feature directional safe-range predicate reused across slice, bucket,
     * and per-tree checks. Returns true iff neither left nor right splits can possibly flip.
     */
    public static boolean isDirectionalFeatureSafe(double muOld, double sdOld,
                                                   double muNew, double sdNew,
                                                   double mLeft, double mRight,
                                                   double zMin, double zSignedMax) {
        if (sdOld <= 0.0 || sdNew <= 0.0 || !Double.isFinite(sdOld) || !Double.isFinite(sdNew)) {
            return false;
        }
        if (zMin > zSignedMax || !Double.isFinite(zMin) || !Double.isFinite(zSignedMax)) {
            return true; // no rows in slice/bucket
        }
        if (Double.isInfinite(mLeft) && Double.isInfinite(mRight)) {
            return true;
        }
        double a = muOld - muNew;
        double b = sdOld - sdNew;
        double shiftLo = a + b * zMin;
        double shiftHi = a + b * zSignedMax;
        double upShift = Math.max(0.0, Math.max(shiftLo, shiftHi));
        double downShift = Math.max(0.0, Math.max(-shiftLo, -shiftHi));

        double zAbs = Math.max(Math.abs(zMin), Math.abs(zSignedMax));
        double scale = Math.max(1.0, Math.max(Math.max(Math.abs(muOld), Math.abs(muNew)), Math.max(sdOld, sdNew)));

        if (!Double.isInfinite(mLeft)) {
            if (mLeft <= 0.0) return false;
            double zUpper = Math.max(1.0, zAbs + Math.min(mLeft, 1e6));
            double guard = 2e-6 * zUpper * sdNew + 1e-9 * scale;
            if (!((upShift + guard) < (mLeft * sdNew))) {
                return false;
            }
        }
        if (!Double.isInfinite(mRight)) {
            if (mRight <= 0.0) return false;
            double zUpper = Math.max(1.0, zAbs + Math.min(mRight, 1e6));
            double guard = 2e-6 * zUpper * sdNew + 1e-9 * scale;
            if (!((downShift + guard) < (mRight * sdNew))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Interval-bounded directional safe-range test for Phase 4 (certified reverse Chan).
     * Tests the worst-case corners of muNew in [muNewLo, muNewHi] and sdNew in [sdNewLo, sdNewHi]
     * against mLeft and mRight so IEEE-754 cancellation can never cause a false skip.
     */
    public static boolean isIntervalDirectionalFeatureSafe(double muOld, double sdOld,
                                                           double muNewLo, double muNewHi,
                                                           double sdNewLo, double sdNewHi,
                                                           double mLeft, double mRight,
                                                           double zMin, double zSignedMax) {
        if (sdOld <= 0.0 || sdNewLo <= 0.0 || !Double.isFinite(sdOld)
                || !Double.isFinite(sdNewLo) || !Double.isFinite(sdNewHi)
                || !Double.isFinite(muNewLo) || !Double.isFinite(muNewHi)) {
            return false;
        }
        if (zMin > zSignedMax || !Double.isFinite(zMin) || !Double.isFinite(zSignedMax)) {
            return true;
        }
        if (Double.isInfinite(mLeft) && Double.isInfinite(mRight)) {
            return true;
        }
        // Check all 4 corners of the (muNew, sdNew) uncertainty box (exact for monotone linear shift).
        double[] mus = {muNewLo, muNewHi};
        double[] sds = {sdNewLo, sdNewHi};
        for (double muN : mus) {
            for (double sdN : sds) {
                if (!isDirectionalFeatureSafe(muOld, sdOld, muN, sdN, mLeft, mRight, zMin, zSignedMax)) {
                    return false;
                }
            }
        }
        return true;
    }
}
