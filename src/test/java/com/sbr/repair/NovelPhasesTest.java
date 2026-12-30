package com.sbr.repair;

import com.sbr.cert.BinaryCertFormat;
import com.sbr.cert.CertificateStore;
import com.sbr.cert.CertificateVerifier;
import com.sbr.core.BaselineSnapshot;
import com.sbr.core.BaselineVersionManager;
import com.sbr.core.CompensatedBaseline;
import com.sbr.core.KeyDictionary;
import com.sbr.engine.BatchScorer;
import com.sbr.engine.JoinStrategy;
import com.sbr.engine.MicroBatch;
import com.sbr.engine.OffHeapBroadcastSimdJoin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit & randomized property tests covering all 6 novel extension phases:
 *   Phase 1: Directional safe-range margins (mLeft, mRight, zMin, zSignedMax)
 *   Phase 2: Margin-bucketed sub-slices (MarginBucketIndex)
 *   Phase 3: Flag-invariant partial tree rescoring (FlagInvariantTreeState)
 *   Phase 4: Interval-bounded compensated reverse Chan (CompensatedBaseline)
 *   Phase 5: Hash-seeded Fiat-Shamir spot-check audit (SPOT_AUDITED)
 *   Phase 6: Zero-gather CSR broadcast SIMD join (OffHeapBroadcastSimdJoin)
 */
class NovelPhasesTest {

    @Test
    void phase1DirectionalTestSkipsShiftAwayFromCloseLeftDoor() {
        // Left split is razor-close (mLeft = 1e-4), right split is far (mRight = 0.5).
        // Shifting mean UP (muOld=50 -> muNew=51) moves z DOWN, away from the left door!
        assertTrue(SafeRangeTest.isDirectionalFeatureSafe(
                50.0, 10.0, 51.0, 10.0,
                1e-4, 0.5,
                -1.0, 1.0));
        // Shifting mean DOWN (muOld=50 -> muNew=49) moves z UP into the close left door -> MUST rescore!
        assertFalse(SafeRangeTest.isDirectionalFeatureSafe(
                50.0, 10.0, 49.0, 10.0,
                1e-4, 0.5,
                -1.0, 1.0));
        // Zero variance always forces rescore
        assertFalse(SafeRangeTest.isDirectionalFeatureSafe(
                50.0, 0.0, 50.0, 10.0,
                10.0, 10.0,
                0.0, 0.0));
    }

    @Test
    void phase1To3MatchFullReplayAcrossSequentialRepairs() throws Exception {
        Random rng = new Random(991122L);
        try (BatchScorer scorer = new BatchScorer(Path.of("models/trees.json"), null)) {
            int nKeys = 4;
            KeyDictionary dict = new KeyDictionary();
            for (int k = 0; k < nKeys; k++) dict.getOrAdd("node-000", "svc-0" + k);

            BaselineSnapshot init = BaselineSnapshot.empty(0L, nKeys);
            List<BaselineSnapshot.DeltaAccumulator> deltas = new ArrayList<>();
            for (int k = 0; k < nKeys; k++) {
                BaselineSnapshot.DeltaAccumulator da = new BaselineSnapshot.DeltaAccumulator(k);
                for (int i = 0; i < 400; i++) {
                    da.add(40.0 + rng.nextGaussian() * 6.0,
                            50.0 + rng.nextGaussian() * 5.0,
                            80.0 + rng.nextGaussian() * 14.0);
                }
                deltas.add(da);
            }
            BaselineSnapshot v0 = init.applyAdmit(1L, deltas);
            init.close();

            try (BaselineVersionManager mFull = new BaselineVersionManager(v0.retain());
                 BaselineVersionManager mDir = new BaselineVersionManager(v0.retain());
                 BaselineVersionManager mBkt = new BaselineVersionManager(v0.retain());
                 BaselineVersionManager mFlag = new BaselineVersionManager(v0);
                 RepairEngine fullE = new RepairEngine(dict, mFull, scorer, 16, false, false, false);
                 RepairEngine dirE = new RepairEngine(dict, mDir, scorer, 16, true, false, false);
                 RepairEngine bktE = new RepairEngine(dict, mBkt, scorer, 16, true, true, false);
                 RepairEngine flagE = new RepairEngine(dict, mFlag, scorer, 16, true, false, true)) {

                List<RepairEngine.ConfirmationEvent> confs = new ArrayList<>();
                long evIdx = 0;
                for (int b = 0; b < 6; b++) {
                    int sz = 64;
                    long[] ei = new long[sz];
                    long[] ts = new long[sz];
                    int[] kid = new int[sz];
                    double[] cpu = new double[sz];
                    double[] mem = new double[sz];
                    double[] lat = new double[sz];
                    int[] st = new int[sz];
                    byte[] gt = new byte[sz];
                    for (int i = 0; i < sz; i++) {
                        int k = rng.nextInt(nKeys);
                        ei[i] = evIdx++;
                        ts[i] = evIdx * 10;
                        kid[i] = k;
                        cpu[i] = 40.0 + rng.nextGaussian() * 7.0;
                        mem[i] = 50.0 + rng.nextGaussian() * 6.0;
                        lat[i] = 80.0 + rng.nextGaussian() * 15.0;
                        st[i] = rng.nextDouble() < 0.05 ? 500 : 200;
                        confs.add(new RepairEngine.ConfirmationEvent(ei[i], k, cpu[i], mem[i], lat[i]));
                    }
                    fullE.ingestAndScore(b, sz, ei, ts, kid, cpu, mem, lat, st, gt);
                    dirE.ingestAndScore(b, sz, ei, ts, kid, cpu, mem, lat, st, gt);
                    bktE.ingestAndScore(b, sz, ei, ts, kid, cpu, mem, lat, st, gt);
                    flagE.ingestAndScore(b, sz, ei, ts, kid, cpu, mem, lat, st, gt);
                }

                java.util.Set<Integer> everTouched = new java.util.HashSet<>();
                for (int round = 0; round < 3; round++) {
                    List<RepairEngine.ConfirmationEvent> rc = confs.subList(round * 5, round * 5 + 5);
                    RepairEngine.RepairReport rf = fullE.applyLateConfirmations(rc, SafeRangeTest.Strategy.FULL_REPLAY);
                    dirE.applyLateConfirmations(rc, SafeRangeTest.Strategy.DIRECTIONAL_SAFE_RANGE);
                    bktE.applyLateConfirmations(rc, SafeRangeTest.Strategy.BUCKETED_SAFE_RANGE);
                    flagE.applyLateConfirmations(rc, SafeRangeTest.Strategy.FLAG_INVARIANT_PARTIAL);
                    everTouched.addAll(rf.removedDeltas.keySet());

                    List<MicroBatch> fb = fullE.retainedBatches();
                    List<MicroBatch> db = dirE.retainedBatches();
                    List<MicroBatch> bb = bktE.retainedBatches();
                    List<MicroBatch> flb = flagE.retainedBatches();
                    for (int bi = 0; bi < fb.size(); bi++) {
                        for (int i = 0; i < fb.get(bi).size; i++) {
                            if (!everTouched.contains(fb.get(bi).keyId[i])) continue;
                            assertEquals(fb.get(bi).scores[i], db.get(bi).scores[i], 1e-12, "Directional score mismatch");
                            assertEquals(fb.get(bi).flags[i], db.get(bi).flags[i], "Directional flag mismatch");
                            assertEquals(fb.get(bi).scores[i], bb.get(bi).scores[i], 1e-12, "Bucketed score mismatch");
                            assertEquals(fb.get(bi).flags[i], bb.get(bi).flags[i], "Bucketed flag mismatch");
                            assertEquals(fb.get(bi).flags[i], flb.get(bi).flags[i], "Flag-invariant flag mismatch");
                        }
                    }
                }
            }
        }
    }

    @Test
    void phase4CompensatedBaselineDetectsCancellationAndTriggersRebuild() {
        CompensatedBaseline cb = new CompensatedBaseline(1);
        for (int i = 0; i < 100; i++) {
            cb.admit(0, 50.0 + (i % 5), 60.0 + (i % 3), 100.0 + (i % 7));
        }
        assertFalse(cb.needsRebuild(0, 1e-6));

        // Inject and remove a massive spike that triggers IEEE-754 catastrophic cancellation
        cb.admit(0, 1e9, 60.0, 100.0);
        cb.remove(0, 1e9, 60.0, 100.0);

        assertTrue(cb.needsRebuild(0, 1e-6),
                "CompensatedBaseline must flag needsRebuild after catastrophic spike cancellation");
        // Interval-bounded safe-range MUST refuse to skip when stdLo collapses / interval explodes
        assertFalse(cb.isSliceSafeCertified(0,
                new double[]{52.0, 61.0, 103.0}, new double[]{1.5, 0.8, 2.0},
                new double[]{0.1, 0.1, 0.1}, new double[]{0.1, 0.1, 0.1},
                new double[]{-1.0, -1.0, -1.0}, new double[]{1.0, 1.0, 1.0}));
    }

    @Test
    void phase5SpotAuditReturnsSpotAuditedAndCatchesForgedSkippedMargin(@TempDir Path dir) throws Exception {
        Path trees = Path.of("models/trees.json");
        Path onnx = Path.of("models/anomaly_model.onnx");
        byte[] th = CertificateVerifier.hashFileBytes(trees);
        byte[] oh = CertificateVerifier.hashFileBytes(onnx);

        KeyDictionary dict = new KeyDictionary();
        for (int k = 0; k < 4; k++) dict.getOrAdd("node-000", "svc-0" + k);
        Random rng = new Random(42L);
        BaselineSnapshot empty = BaselineSnapshot.empty(0L, 4);
        List<BaselineSnapshot.DeltaAccumulator> deltas = new ArrayList<>();
        for (int k = 0; k < 4; k++) {
            BaselineSnapshot.DeltaAccumulator da = new BaselineSnapshot.DeltaAccumulator(k);
            for (int i = 0; i < 500; i++) da.add(40 + rng.nextGaussian() * 5, 50 + rng.nextGaussian() * 4, 80 + rng.nextGaussian() * 10);
            deltas.add(da);
        }
        BaselineSnapshot v0 = empty.applyAdmit(1L, deltas);
        empty.close();

        CertificateStore store = new CertificateStore(dir.resolve("certs"));
        try (BaselineVersionManager mgr = new BaselineVersionManager(v0);
             BatchScorer scorer = new BatchScorer(trees, onnx);
             RepairEngine eng = new RepairEngine(dict, mgr, scorer, 8, true)) {
            eng.attachCertificateStore(store, th, oh);
            List<RepairEngine.ConfirmationEvent> confs = new ArrayList<>();
            for (int b = 0; b < 4; b++) {
                int sz = 32;
                long[] ei = new long[sz], ts = new long[sz];
                int[] kid = new int[sz], st = new int[sz];
                double[] cpu = new double[sz], mem = new double[sz], lat = new double[sz];
                byte[] gt = new byte[sz];
                for (int i = 0; i < sz; i++) {
                    ei[i] = b * sz + i;
                    ts[i] = ei[i] * 10;
                    kid[i] = i % 4;
                    cpu[i] = 40 + rng.nextGaussian() * 5;
                    mem[i] = 50 + rng.nextGaussian() * 4;
                    lat[i] = 80 + rng.nextGaussian() * 10;
                    st[i] = 200;
                    if (b == 0 && i < 2) confs.add(new RepairEngine.ConfirmationEvent(ei[i], kid[i], cpu[i], mem[i], lat[i]));
                }
                eng.ingestAndScore(b, sz, ei, ts, kid, cpu, mem, lat, st, gt);
            }
            eng.applyLateConfirmations(confs, SafeRangeTest.Strategy.SAFE_RANGE);

            CertificateVerifier.VerificationReport rep = CertificateVerifier.verifyStoreSpotCheck(
                    store, trees, onnx, eng.retainedBatchViews(), 0.25, 2);
            assertEquals(CertificateVerifier.OverallStatus.SPOT_AUDITED, rep.status, "failures=" + rep.failures);
            assertTrue(rep.spotSampledEntries >= 1);
            assertTrue(rep.spotDetectionProb10PctForgery > 0.0 && rep.spotDetectionProb10PctForgery <= 1.0);

            // Forge 100% of entries' m to 999 -> spot check MUST catch it!
            byte[] data = Arrays.copyOf(eng.lastCertificateBytes(), eng.lastCertificateBytes().length);
            BinaryCertFormat.HeaderInfo h = new BinaryCertFormat.HeaderInfo();
            assertNull(BinaryCertFormat.parseAndValidate(data, h, BinaryCertFormat.newSha256()));
            ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN);
            int ep = h.entriesOffset;
            for (int i = 0; i < h.entryCount; i++) {
                double[] z = {bb.getDouble(ep + 16 + 24), bb.getDouble(ep + 16 + 32), bb.getDouble(ep + 16 + 40)};
                double[] muO = {bb.getDouble(ep + 16 + 48), bb.getDouble(ep + 16 + 56), bb.getDouble(ep + 16 + 64)};
                double[] sdO = {bb.getDouble(ep + 16 + 72), bb.getDouble(ep + 16 + 80), bb.getDouble(ep + 16 + 88)};
                double[] muN = {bb.getDouble(ep + 16 + 96), bb.getDouble(ep + 16 + 104), bb.getDouble(ep + 16 + 112)};
                double[] sdN = {bb.getDouble(ep + 16 + 120), bb.getDouble(ep + 16 + 128), bb.getDouble(ep + 16 + 136)};
                for (int f = 0; f < 3; f++) {
                    bb.putDouble(ep + 16 + f * 8, 999.0);
                    double zUp = Math.max(1.0, z[f] + Math.min(999.0, 1e6));
                    double sc = Math.max(1.0, Math.max(Math.max(Math.abs(muO[f]), Math.abs(muN[f])), Math.max(sdO[f], sdN[f])));
                    double g = 2e-6 * zUp * sdN[f] + 1e-9 * sc;
                    bb.putDouble(ep + 16 + 24 * 6 + f * 8, g);
                }
                data[ep + BinaryCertFormat.ENTRY_SIZE - 1] = BinaryCertFormat.DECISION_SKIPPED;
                ep += BinaryCertFormat.ENTRY_SIZE;
            }
            BinaryCertFormat.resign(data);
            store.writeCertBytesOnly(1L, data);
            store.writeAnchor(new CertificateStore.HeadAnchor(1L,
                    BinaryCertFormat.toHex(Arrays.copyOfRange(data, data.length - 32, data.length))));

            CertificateVerifier.VerificationReport bad = CertificateVerifier.verifyStoreSpotCheck(
                    store, trees, onnx, eng.retainedBatchViews(), 0.25, 2);
            assertEquals(CertificateVerifier.OverallStatus.FAIL, bad.status);
        }
    }

    @Test
    void phase6BroadcastSimdMatchesPrimitiveJoinAndHandlesZeroVariance() {
        BaselineSnapshot empty = BaselineSnapshot.empty(0L, 3);
        BaselineSnapshot.DeltaAccumulator k0 = new BaselineSnapshot.DeltaAccumulator(0);
        BaselineSnapshot.DeltaAccumulator k1 = new BaselineSnapshot.DeltaAccumulator(1);
        // k2 intentionally left empty (std == 0)
        for (int i = 0; i < 20; i++) {
            k0.add(30.0 + i, 50.0 + i * 0.5, 100.0 + i * 2.0);
            k1.add(70.0 - i, 40.0 + i, 60.0 + i * 3.0);
        }
        try (BaselineSnapshot snap = empty.applyAdmit(1L, List.of(k0, k1))) {
            empty.close();
            int n = 23; // exercises multiple runs + SIMD loops + scalar tails
            int[] keyIds = new int[n];
            double[] cpu = new double[n], mem = new double[n], lat = new double[n];
            int[] st = new int[n];
            for (int i = 0; i < n; i++) {
                keyIds[i] = i < 11 ? 0 : (i < 18 ? 1 : 2);
                cpu[i] = 35.0 + i;
                mem[i] = 52.0 + i * 0.3;
                lat[i] = 90.0 + i * 1.7;
                st[i] = i % 4 == 0 ? 503 : 200;
            }
            FloatBuffer ref = ByteBuffer.allocateDirect(n * 4 * Float.BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer();
            FloatBuffer got = ByteBuffer.allocateDirect(n * 4 * Float.BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer();
            new JoinStrategy.PrimitiveArrayJoin(snap).buildFeatures(keyIds, cpu, mem, lat, st, n, ref);
            new OffHeapBroadcastSimdJoin(snap).buildFeatures(keyIds, cpu, mem, lat, st, n, got);
            for (int i = 0; i < n * 4; i++) {
                assertEquals(ref.get(i), got.get(i), 1e-6f, "Mismatch at " + i);
            }
        }
    }
}
