package com.sbr.cert;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Standalone Repair Certificate verifier for compact canonical binary (.sbrc) certificates.
 * Intentionally does NOT import SafeRangeTest or RepairEngine.
 * Independently verifies binary framing, SHA-256 chain, both model hashes, reverse-Chan
 * merges, guard margins, safe-range inequalities, bulk per-batch score hashes (newest
 * certificate per batch only), evicted batches (NOT_CHECKABLE), crash recovery (RECOVERY_NEEDED),
 * and full independent AUDIT rescoring of raw retained batches.
 */
public final class CertificateVerifier {

    public enum OverallStatus {
        PASS,
        SPOT_AUDITED,
        AUDITED,
        NOT_CHECKABLE,
        RECOVERY_NEEDED,
        FAIL
    }

    public static final class RetainedBatchView {
        public final long batchId;
        public final int size;
        public final int[] keyId;
        public final double[] cpu;
        public final double[] mem;
        public final double[] latency;
        public final int[] statusCode;
        public final double[] scores;
        public final boolean[] flags;
        public final int[] uniqueKeyIds;
        public final int[] keyRowStart;
        public final int[] keyRowCount;
        public final int[] keyRowIndices;

        public RetainedBatchView(long batchId,
                                 int size,
                                 int[] keyId,
                                 double[] cpu,
                                 double[] mem,
                                 double[] latency,
                                 int[] statusCode,
                                 double[] scores,
                                 boolean[] flags,
                                 int[] uniqueKeyIds,
                                 int[] keyRowStart,
                                 int[] keyRowCount,
                                 int[] keyRowIndices) {
            this.batchId = batchId;
            this.size = size;
            this.keyId = keyId;
            this.cpu = cpu;
            this.mem = mem;
            this.latency = latency;
            this.statusCode = statusCode;
            this.scores = scores;
            this.flags = flags;
            this.uniqueKeyIds = uniqueKeyIds;
            this.keyRowStart = keyRowStart;
            this.keyRowCount = keyRowCount;
            this.keyRowIndices = keyRowIndices;
        }

        public int findKeySlot(int targetKeyId) {
            return Arrays.binarySearch(uniqueKeyIds, targetKeyId);
        }
    }

    public static final class BatchVerificationResult {
        public final long batchId;
        public final OverallStatus status;
        public final int checkedKeys;
        public final int notCheckableKeys;
        public final int failedKeys;
        public final String reason;

        public BatchVerificationResult(long batchId, OverallStatus status, int checkedKeys,
                                       int notCheckableKeys, int failedKeys, String reason) {
            this.batchId = batchId;
            this.status = status;
            this.checkedKeys = checkedKeys;
            this.notCheckableKeys = notCheckableKeys;
            this.failedKeys = failedKeys;
            this.reason = reason;
        }
    }

    public static final class VerificationReport {
        public final OverallStatus status;
        public final String mode;
        public final boolean chainValid;
        public final boolean tailAnchorValid;
        public final boolean modelHashesValid;
        public final int certificatesChecked;
        public final int entriesChecked;
        public final int spotSampledEntries;
        public final int spotPoolEntries;
        public final double spotDetectionProb10PctForgery;
        public final int notCheckableCount;
        public final String latestCertificateHash;
        public final long latestSequence;
        public final long verifyTimeNanos;
        public final List<String> failures;
        public final List<String> recoveryNotes;
        public final Map<Long, BatchVerificationResult> perBatch;

        public VerificationReport(OverallStatus status,
                                  String mode,
                                  boolean chainValid,
                                  boolean tailAnchorValid,
                                  boolean modelHashesValid,
                                  int certificatesChecked,
                                  int entriesChecked,
                                  int notCheckableCount,
                                  String latestCertificateHash,
                                  long latestSequence,
                                  long verifyTimeNanos,
                                  List<String> failures,
                                  List<String> recoveryNotes,
                                  Map<Long, BatchVerificationResult> perBatch) {
            this(status, mode, chainValid, tailAnchorValid, modelHashesValid,
                    certificatesChecked, entriesChecked, 0, 0, 0.0, notCheckableCount,
                    latestCertificateHash, latestSequence, verifyTimeNanos,
                    failures, recoveryNotes, perBatch);
        }

        public VerificationReport(OverallStatus status,
                                  String mode,
                                  boolean chainValid,
                                  boolean tailAnchorValid,
                                  boolean modelHashesValid,
                                  int certificatesChecked,
                                  int entriesChecked,
                                  int spotSampledEntries,
                                  int spotPoolEntries,
                                  double spotDetectionProb10PctForgery,
                                  int notCheckableCount,
                                  String latestCertificateHash,
                                  long latestSequence,
                                  long verifyTimeNanos,
                                  List<String> failures,
                                  List<String> recoveryNotes,
                                  Map<Long, BatchVerificationResult> perBatch) {
            this.status = status;
            this.mode = mode;
            this.chainValid = chainValid;
            this.tailAnchorValid = tailAnchorValid;
            this.modelHashesValid = modelHashesValid;
            this.certificatesChecked = certificatesChecked;
            this.entriesChecked = entriesChecked;
            this.spotSampledEntries = spotSampledEntries;
            this.spotPoolEntries = spotPoolEntries;
            this.spotDetectionProb10PctForgery = spotDetectionProb10PctForgery;
            this.notCheckableCount = notCheckableCount;
            this.latestCertificateHash = latestCertificateHash;
            this.latestSequence = latestSequence;
            this.verifyTimeNanos = verifyTimeNanos;
            this.failures = failures;
            this.recoveryNotes = recoveryNotes;
            this.perBatch = perBatch;
        }
    }

    private static final double EULER = 0.5772156649015329;

    private static final class AuditForest {
        final int nEstimators;
        final double offset;
        final double cMax;
        final double[] cTable;
        final int[][] left;
        final int[][] right;
        final int[][] feat;
        final double[][] thresh;
        final int[][] nSamples;

        AuditForest(Path treesPath) throws IOException {
            JsonNode root = new ObjectMapper().readTree(treesPath.toFile());
            this.nEstimators = root.get("n_estimators").asInt();
            int maxSamples = root.get("max_samples").asInt();
            this.offset = root.get("offset").asDouble();
            this.cMax = root.get("avg_path_length_max_samples").asDouble();
            this.cTable = new double[maxSamples + 1];
            for (int n = 0; n <= maxSamples; n++) cTable[n] = calcC(n);
            JsonNode arr = root.get("trees");
            int nt = arr.size();
            left = new int[nt][];
            right = new int[nt][];
            feat = new int[nt][];
            thresh = new double[nt][];
            nSamples = new int[nt][];
            for (int i = 0; i < nt; i++) {
                JsonNode t = arr.get(i);
                int nc = t.get("node_count").asInt();
                left[i] = ints(t.get("children_left"), nc);
                right[i] = ints(t.get("children_right"), nc);
                feat[i] = ints(t.get("feature"), nc);
                thresh[i] = doubles(t.get("threshold"), nc);
                nSamples[i] = ints(t.get("n_node_samples"), nc);
            }
        }

        private static double calcC(int n) {
            if (n <= 1) return 0.0;
            if (n == 2) return 1.0;
            return 2.0 * (Math.log(n - 1.0) + EULER) - (2.0 * (n - 1.0)) / n;
        }

        private static int[] ints(JsonNode n, int len) {
            int[] out = new int[len];
            for (int i = 0; i < len; i++) out[i] = n.get(i).asInt();
            return out;
        }

        private static double[] doubles(JsonNode n, int len) {
            double[] out = new double[len];
            for (int i = 0; i < len; i++) out[i] = n.get(i).asDouble();
            return out;
        }

        double scoreRow(float z0, float z1, float z2, float isErr, double[] mMin, double[] zMax) {
            double a0 = Math.abs((double) z0), a1 = Math.abs((double) z1), a2 = Math.abs((double) z2);
            if (a0 > zMax[0]) zMax[0] = a0;
            if (a1 > zMax[1]) zMax[1] = a1;
            if (a2 > zMax[2]) zMax[2] = a2;

            double totalDepth = 0.0;
            for (int ti = 0; ti < left.length; ti++) {
                int node = 0, depth = 0;
                int[] l = left[ti], r = right[ti], f = feat[ti];
                double[] th = thresh[ti];
                while (l[node] != -1) {
                    int fi = f[node];
                    double val = fi == 0 ? z0 : (fi == 1 ? z1 : (fi == 2 ? z2 : isErr));
                    double t = th[node];
                    if (fi < 3) {
                        double d = Math.abs(val - t);
                        if (d < mMin[fi]) mMin[fi] = d;
                    }
                    node = val <= t ? l[node] : r[node];
                    depth++;
                }
                int ns = nSamples[ti][node];
                totalDepth += depth + (ns < cTable.length ? cTable[ns] : calcC(ns));
            }
            return -Math.pow(2.0, -(totalDepth / nEstimators) / cMax) - offset;
        }
    }

    private static final class ParsedCorr {
        final long countAfter;
        final double[] meanAfter = new double[3];
        final double[] stdAfter = new double[3];
        final long nB;
        final double[] meanB = new double[3];
        final double[] m2B = new double[3];

        ParsedCorr(long countAfter, long nB) {
            this.countAfter = countAfter;
            this.nB = nB;
        }
    }

    private CertificateVerifier() {
    }

    public static byte[] hashFileBytes(Path path) throws IOException {
        MessageDigest sha = BinaryCertFormat.newSha256();
        sha.update(Files.readAllBytes(path));
        return sha.digest();
    }

    public static String hashFile(Path path) throws IOException {
        return BinaryCertFormat.toHex(hashFileBytes(path));
    }

    /** Peer check for a single compact binary certificate (no raw batches available). */
    public static String verifySingleBinaryForPeer(
            byte[] certBytes,
            byte[] expectedTreesHash,
            byte[] expectedOnnxHash,
            long expectedPrevSeq,
            byte[] expectedPrevHash,
            int messageKeyId,
            long messageNb,
            double[] messageMeanB,
            double[] messageM2B) {
        if (certBytes == null) {
            return "ERR_CERT_MISSING";
        }
        MessageDigest sha = BinaryCertFormat.newSha256();
        BinaryCertFormat.HeaderInfo h = new BinaryCertFormat.HeaderInfo();
        String fmtErr = BinaryCertFormat.parseAndValidate(certBytes, h, sha);
        if (fmtErr != null) {
            return fmtErr;
        }
        if (!Arrays.equals(expectedTreesHash, h.treesHash)) {
            return "ERR_CERT_TREES_MODEL_MISMATCH";
        }
        if (!Arrays.equals(expectedOnnxHash, h.onnxHash)) {
            return "ERR_CERT_ONNX_MODEL_MISMATCH";
        }

        boolean sameAcceptedCert = expectedPrevSeq > 0L
                && h.sequenceNumber == expectedPrevSeq
                && Arrays.equals(expectedPrevHash, h.certHash);
        if (!sameAcceptedCert) {
            if (expectedPrevSeq == 0L) {
                if (!Arrays.equals(BinaryCertFormat.GENESIS_BYTES, h.prevHash)) {
                    return "ERR_CERT_CHAIN_BROKEN: expected GENESIS on first peer certificate";
                }
            } else {
                if (!Arrays.equals(expectedPrevHash, h.prevHash)) {
                    return "ERR_CERT_ANCHOR_MISMATCH: prevCertificateHash does not match stored peer anchor";
                }
                if (h.sequenceNumber <= expectedPrevSeq) {
                    return "ERR_CERT_ROLLBACK: certificate sequence " + h.sequenceNumber + " <= anchor " + expectedPrevSeq;
                }
            }
        }

        ByteBuffer bb = ByteBuffer.wrap(certBytes).order(ByteOrder.BIG_ENDIAN);
        Map<Integer, ParsedCorr> corrs = new HashMap<>(h.correctionCount * 2);
        String cErr = verifyCorrections(bb, h, corrs);
        if (cErr != null) return cErr;

        ParsedCorr mc = corrs.get(messageKeyId);
        if (mc == null || mc.nB != messageNb
                || !close(mc.meanB[0], messageMeanB[0], 1e-12)
                || !close(mc.meanB[1], messageMeanB[1], 1e-12)
                || !close(mc.meanB[2], messageMeanB[2], 1e-12)
                || !close(mc.m2B[0], messageM2B[0], 1e-10)
                || !close(mc.m2B[1], messageM2B[1], 1e-10)
                || !close(mc.m2B[2], messageM2B[2], 1e-10)) {
            return "ERR_CERT_CORRECTION_MISMATCH: message delta not matched by certificate";
        }

        return verifyEntriesInternal(bb, h, corrs);
    }

    /**
     * Phase 5: Fiat-Shamir-style hash-seeded spot-check audit.
     * Runs all standard checks, then deterministically samples k checkable skipped slices
     * seeded from the certificate chain's own SHA-256 head hash and independently rescores
     * them from raw retained rows. Reports explicit SPOT_AUDITED (probabilistic, never AUDITED)
     * plus exact hypergeometric detection probability against a 10% forgery rate.
     */
    public static VerificationReport verifyStoreSpotCheck(
            CertificateStore store,
            Path treesPath,
            Path onnxPath,
            Map<Long, RetainedBatchView> retainedBatches,
            double sampleFraction,
            int minSamples) throws IOException {
        long t0 = System.nanoTime();
        VerificationReport std = verifyStore(store, treesPath, onnxPath, retainedBatches, false);
        if (std.status != OverallStatus.PASS) {
            return new VerificationReport(
                    std.status, "spot", std.chainValid, std.tailAnchorValid, std.modelHashesValid,
                    std.certificatesChecked, std.entriesChecked, 0, 0, 0.0, std.notCheckableCount,
                    std.latestCertificateHash, std.latestSequence, System.nanoTime() - t0,
                    std.failures, std.recoveryNotes, std.perBatch);
        }

        List<Path> files = store.listCertificateFiles();
        MessageDigest sha = BinaryCertFormat.newSha256();
        BinaryCertFormat.HeaderInfo h = new BinaryCertFormat.HeaderInfo();
        record BatchKey(long batchId, int keyId) {}
        record EntryRef(long batchId, int keyId, byte[] certData, int offset, byte decision) {}
        Map<BatchKey, EntryRef> newest = new LinkedHashMap<>();

        for (Path file : files) {
            byte[] data = Files.readAllBytes(file);
            if (BinaryCertFormat.parseAndValidate(data, h, sha) != null) {
                continue;
            }
            ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN);
            int ep = h.entriesOffset;
            for (int i = 0; i < h.entryCount; i++) {
                long bid = bb.getLong(ep);
                int kid = bb.getInt(ep + 8);
                byte dec = data[ep + BinaryCertFormat.ENTRY_SIZE - 1];
                newest.put(new BatchKey(bid, kid), new EntryRef(bid, kid, data, ep, dec));
                ep += BinaryCertFormat.ENTRY_SIZE;
            }
        }

        // Prefer checkable SKIPPED_SAFE_RANGE entries (the primary margin-forgery attack target).
        List<EntryRef> skippedPool = new ArrayList<>();
        List<EntryRef> allPool = new ArrayList<>();
        for (EntryRef ref : newest.values()) {
            if (!retainedBatches.containsKey(ref.batchId)) continue;
            allPool.add(ref);
            if (ref.decision == BinaryCertFormat.DECISION_SKIPPED) {
                skippedPool.add(ref);
            }
        }
        List<EntryRef> pool = skippedPool.isEmpty() ? allPool : skippedPool;
        int n = pool.size();
        if (n == 0) {
            return new VerificationReport(
                    OverallStatus.NOT_CHECKABLE, "spot", std.chainValid, std.tailAnchorValid, std.modelHashesValid,
                    std.certificatesChecked, std.entriesChecked, 0, 0, 0.0, std.notCheckableCount,
                    std.latestCertificateHash, std.latestSequence, System.nanoTime() - t0,
                    std.failures, List.of("No retained entries eligible for spot audit"), std.perBatch);
        }

        double clampedFrac = Math.max(0.0, Math.min(1.0, sampleFraction));
        int k = Math.min(n, Math.max(Math.max(1, minSamples), (int) Math.ceil(n * clampedFrac)));

        // Deterministic Fiat-Shamir PRNG seeded straight from the SHA-256 chain head hash
        byte[] headBytes = BinaryCertFormat.fromHex(std.latestCertificateHash);
        long seed = 0L;
        for (int i = 0; i < Math.min(8, headBytes.length); i++) {
            seed = (seed << 8) | (headBytes[i] & 0xFFL);
        }
        EntryRef[] arr = pool.toArray(new EntryRef[0]);
        long state = seed;
        for (int i = 0; i < k; i++) {
            state = splitMix64(state);
            int j = i + (int) Long.remainderUnsigned(state, n - i);
            EntryRef tmp = arr[i];
            arr[i] = arr[j];
            arr[j] = tmp;
        }

        AuditForest forest = new AuditForest(treesPath);
        List<String> failures = new ArrayList<>(std.failures);
        Map<Long, BatchVerificationResult> perBatch = new LinkedHashMap<>(std.perBatch);

        for (int i = 0; i < k; i++) {
            EntryRef ref = arr[i];
            RetainedBatchView bv = retainedBatches.get(ref.batchId);
            int slot = bv.findKeySlot(ref.keyId);
            if (slot < 0) {
                failures.add("SPOT_AUDIT_FAIL: batch=" + ref.batchId + " keyId=" + ref.keyId + " ERR_KEY_MISSING_IN_BATCH");
                continue;
            }
            String err = auditEntryBinary(forest, bv, bv.keyRowStart[slot], bv.keyRowCount[slot], ref.certData, ref.offset);
            if (err != null) {
                failures.add("SPOT_AUDIT_FAIL: batch=" + ref.batchId + " keyId=" + ref.keyId + " " + err);
                BatchVerificationResult prev = perBatch.get(ref.batchId);
                perBatch.put(ref.batchId, new BatchVerificationResult(
                        ref.batchId, OverallStatus.FAIL,
                        prev != null ? prev.checkedKeys : 1,
                        prev != null ? prev.notCheckableKeys : 0,
                        (prev != null ? prev.failedKeys : 0) + 1,
                        err));
            }
        }

        double detProb = hypergeometricDetectionProb(n, Math.max(1, (int) Math.ceil(n * 0.10)), k);
        OverallStatus status = failures.isEmpty() ? OverallStatus.SPOT_AUDITED : OverallStatus.FAIL;
        List<String> notes = new ArrayList<>(std.recoveryNotes);
        notes.add(String.format(java.util.Locale.ROOT,
                "Spot-checked %d/%d %s entries (probabilistic; P(catch 10%% forged) = %.1f%%)",
                k, n, skippedPool.isEmpty() ? "checkable" : "skipped", detProb * 100.0));

        return new VerificationReport(
                status, "spot", std.chainValid, std.tailAnchorValid, std.modelHashesValid,
                std.certificatesChecked, std.entriesChecked, k, n, detProb, std.notCheckableCount,
                std.latestCertificateHash, std.latestSequence, System.nanoTime() - t0,
                failures, notes, perBatch);
    }

    private static long splitMix64(long z) {
        z += 0x9e3779b97f4a7c15L;
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }

    /** Exact P(at least 1 forged entry caught) when sampling k of N without replacement with F forged. */
    private static double hypergeometricDetectionProb(int total, int forged, int samples) {
        if (forged <= 0 || samples <= 0 || total <= 0) return 0.0;
        if (samples > total - forged) return 1.0;
        double miss = 1.0;
        for (int i = 0; i < samples; i++) {
            miss *= (double) (total - forged - i) / (double) (total - i);
        }
        return 1.0 - miss;
    }

    public static VerificationReport verifyStore(
            CertificateStore store,
            Path treesPath,
            Path onnxPath,
            Map<Long, RetainedBatchView> retainedBatches,
            boolean auditMode) throws IOException {
        return verifyStore(store, hashFileBytes(treesPath), hashFileBytes(onnxPath),
                auditMode ? treesPath : null, retainedBatches, auditMode);
    }

    public static VerificationReport verifyStore(
            CertificateStore store,
            byte[] expectedTreesHash,
            byte[] expectedOnnxHash,
            Path treesPathForAudit,
            Map<Long, RetainedBatchView> retainedBatches,
            boolean auditMode) throws IOException {
        long t0 = System.nanoTime();
        String mode = auditMode ? "audit" : "standard";
        List<String> failures = new ArrayList<>();
        List<String> recoveryNotes = new ArrayList<>();
        Map<Long, BatchVerificationResult> perBatch = new LinkedHashMap<>();

        boolean chainValid = true;
        boolean tailAnchorValid = true;
        boolean modelHashesValid = true;
        boolean recoveryNeeded = false;

        CertificateStore.HeadAnchor anchor = store.readAnchor();
        List<Path> files = store.listCertificateFiles();
        if (files.isEmpty()) {
            if (anchor != null && anchor.sequenceNumber > 0) {
                tailAnchorValid = false;
                failures.add("ERR_TAIL_DELETED: anchor expects seq " + anchor.sequenceNumber + " but no certificates exist");
                return new VerificationReport(OverallStatus.FAIL, mode, false, false, true,
                        0, 0, 0, null, 0L, System.nanoTime() - t0, failures, recoveryNotes, perBatch);
            }
            return new VerificationReport(OverallStatus.NOT_CHECKABLE, mode, true, true, true,
                    0, 0, 0, null, 0L, System.nanoTime() - t0, failures,
                    List.of("No certificates written yet"), perBatch);
        }

        MessageDigest sha = BinaryCertFormat.newSha256();
        long expectedSeq = 1L;
        byte[] expectedPrev = Arrays.copyOf(BinaryCertFormat.GENESIS_BYTES, BinaryCertFormat.HASH_SIZE);
        byte[] latestHash = null;
        long latestSeq = 0L;
        int certsChecked = 0;

        // Track ONLY the newest batch digest and newest per-(batch, key) entry offset!
        Map<Long, byte[]> newestBatchDigest = new LinkedHashMap<>();
        record BatchKey(long batchId, int keyId) {}
        record EntryRef(byte[] certData, int offset) {}
        Map<BatchKey, EntryRef> newestEntryByBatchKey = new LinkedHashMap<>();

        BinaryCertFormat.HeaderInfo h = new BinaryCertFormat.HeaderInfo();
        for (Path file : files) {
            byte[] data = Files.readAllBytes(file);
            certsChecked++;

            String parseErr = BinaryCertFormat.parseAndValidate(data, h, sha);
            if (parseErr != null) {
                chainValid = false;
                failures.add(file.getFileName() + " " + parseErr);
                continue;
            }

            boolean beyondAnchor = anchor == null || h.sequenceNumber > anchor.sequenceNumber;
            if (h.sequenceNumber != expectedSeq) {
                chainValid = false;
                failures.add("ERR_CERT_SEQUENCE_GAP: expected seq " + expectedSeq + " got " + h.sequenceNumber);
            }
            if (!Arrays.equals(expectedPrev, h.prevHash)) {
                chainValid = false;
                failures.add("ERR_CERT_CHAIN_BROKEN at seq " + h.sequenceNumber);
            }
            if (!Arrays.equals(expectedTreesHash, h.treesHash)) {
                modelHashesValid = false;
                failures.add("ERR_CERT_TREES_MODEL_MISMATCH at seq " + h.sequenceNumber);
            }
            if (!Arrays.equals(expectedOnnxHash, h.onnxHash)) {
                modelHashesValid = false;
                failures.add("ERR_CERT_ONNX_MODEL_MISMATCH at seq " + h.sequenceNumber);
            }

            if (beyondAnchor) {
                if (chainValid) {
                    recoveryNeeded = true;
                    recoveryNotes.add("RECOVERY_NEEDED: valid cert-" + h.sequenceNumber
                            + ".sbrc exists ahead of anchor seq " + (anchor == null ? 0 : anchor.sequenceNumber));
                } else {
                    tailAnchorValid = false;
                }
            }

            ByteBuffer bb = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN);
            Map<Integer, ParsedCorr> corrs = new HashMap<>(h.correctionCount * 2);
            String cErr = verifyCorrections(bb, h, corrs);
            if (cErr != null) {
                failures.add("seq=" + h.sequenceNumber + " " + cErr);
            }

            // Record newest bulk digest per batch
            bb.position(h.batchDigestsOffset);
            for (int i = 0; i < h.batchDigestCount; i++) {
                long bid = bb.getLong();
                byte[] dig = new byte[BinaryCertFormat.HASH_SIZE];
                bb.get(dig);
                newestBatchDigest.put(bid, dig);
            }

            // Verify every entry's guard, inequality & decision, and track newest entry ref for audit
            String eErr = verifyEntriesInternal(bb, h, corrs);
            if (eErr != null) {
                failures.add("seq=" + h.sequenceNumber + " " + eErr);
            }
            int ep = h.entriesOffset;
            for (int i = 0; i < h.entryCount; i++) {
                long bid = bb.getLong(ep);
                int kid = bb.getInt(ep + 8);
                newestEntryByBatchKey.put(new BatchKey(bid, kid), new EntryRef(data, ep));
                ep += BinaryCertFormat.ENTRY_SIZE;
            }

            expectedSeq = h.sequenceNumber + 1L;
            expectedPrev = Arrays.copyOf(h.certHash, BinaryCertFormat.HASH_SIZE);
            latestHash = expectedPrev;
            latestSeq = h.sequenceNumber;
        }

        if (anchor != null) {
            byte[] anchorBytes = BinaryCertFormat.fromHex(anchor.latestHash);
            if (latestSeq < anchor.sequenceNumber) {
                tailAnchorValid = false;
                failures.add("ERR_TAIL_DELETED: latest.sha256 expects seq " + anchor.sequenceNumber
                        + " but highest certificate is seq " + latestSeq);
            } else if (latestSeq == anchor.sequenceNumber && !Arrays.equals(anchorBytes, latestHash)) {
                tailAnchorValid = false;
                failures.add("ERR_TAIL_ANCHOR_MISMATCH: latest.sha256 disagrees with cert-" + latestSeq + ".sbrc");
            }
        } else if (latestSeq > 0L && chainValid) {
            recoveryNeeded = true;
            recoveryNotes.add("RECOVERY_NEEDED: latest.sha256 missing for valid certificate chain up to seq " + latestSeq);
        }

        // Check bulk batch score hashes against live retained batches (newest cert per batch ONLY!)
        byte[] scratch = new byte[256 * 9];
        Map<Long, int[]> batchCounters = new LinkedHashMap<>(); // [checked, notCheckable, failed]
        Map<Long, String> batchReasons = new LinkedHashMap<>();
        int notCheckableTotal = 0;

        for (var be : newestBatchDigest.entrySet()) {
            long bid = be.getKey();
            byte[] expectedDigest = be.getValue();
            int[] cnt = batchCounters.computeIfAbsent(bid, k -> new int[3]);
            RetainedBatchView bv = retainedBatches.get(bid);
            if (bv == null) {
                cnt[1]++;
                notCheckableTotal++;
                batchReasons.putIfAbsent(bid, "Batch evicted from retention window");
                continue;
            }
            if (scratch.length < bv.size * 9) {
                scratch = new byte[bv.size * 9];
            }
            byte[] actual = BinaryCertFormat.hashBatchScoresBulk(bv.scores, bv.flags, bv.size, scratch, sha);
            if (!Arrays.equals(expectedDigest, actual)) {
                cnt[2]++;
                failures.add("ERR_SCORE_HASH_MISMATCH: batch=" + bid);
                batchReasons.put(bid, "Stored batch scores/flags hash mismatch");
            }
        }

        AuditForest auditForest = auditMode ? new AuditForest(treesPathForAudit) : null;
        int entriesChecked = 0;
        for (var entry : newestEntryByBatchKey.entrySet()) {
            BatchKey bk = entry.getKey();
            EntryRef ref = entry.getValue();
            entriesChecked++;
            int[] cnt = batchCounters.computeIfAbsent(bk.batchId, k -> new int[3]);
            cnt[0]++;

            RetainedBatchView bv = retainedBatches.get(bk.batchId);
            if (bv == null) {
                continue; // already counted in batchCounters via newestBatchDigest
            }
            if (auditMode && auditForest != null) {
                int slot = bv.findKeySlot(bk.keyId);
                if (slot < 0) {
                    cnt[2]++;
                    failures.add("ERR_KEY_MISSING_IN_BATCH: batch=" + bk.batchId + " keyId=" + bk.keyId);
                    continue;
                }
                String aErr = auditEntryBinary(auditForest, bv, bv.keyRowStart[slot], bv.keyRowCount[slot], ref.certData, ref.offset);
                if (aErr != null) {
                    cnt[2]++;
                    failures.add("AUDIT_FAIL: batch=" + bk.batchId + " keyId=" + bk.keyId + " " + aErr);
                    batchReasons.put(bk.batchId, aErr);
                }
            }
        }

        // Propagate any batch-level failure parsed from failures list into perBatch
        for (String f : failures) {
            int idx = f.indexOf("batch=");
            if (idx >= 0) {
                int end = idx + 6;
                while (end < f.length() && Character.isDigit(f.charAt(end))) end++;
                if (end > idx + 6) {
                    long bid = Long.parseLong(f.substring(idx + 6, end));
                    int[] c = batchCounters.computeIfAbsent(bid, k -> new int[3]);
                    if (c[2] == 0) c[2] = 1;
                    batchReasons.putIfAbsent(bid, f);
                }
            }
        }

        for (var be : batchCounters.entrySet()) {
            long bid = be.getKey();
            int[] c = be.getValue();
            OverallStatus bs = c[2] > 0 ? OverallStatus.FAIL
                    : c[1] > 0 ? OverallStatus.NOT_CHECKABLE
                    : auditMode ? OverallStatus.AUDITED : OverallStatus.PASS;
            perBatch.put(bid, new BatchVerificationResult(bid, bs, c[0], c[1], c[2],
                    batchReasons.getOrDefault(bid, bs == OverallStatus.AUDITED ? "Independently rescored & matched" : "Consistent with certificate")));
        }

        OverallStatus overall;
        if (!failures.isEmpty() || !chainValid || !tailAnchorValid || !modelHashesValid) {
            overall = OverallStatus.FAIL;
        } else if (recoveryNeeded) {
            overall = OverallStatus.RECOVERY_NEEDED;
        } else if (notCheckableTotal > 0) {
            overall = OverallStatus.NOT_CHECKABLE;
        } else {
            overall = auditMode ? OverallStatus.AUDITED : OverallStatus.PASS;
        }

        return new VerificationReport(
                overall, mode, chainValid, tailAnchorValid, modelHashesValid,
                certsChecked, entriesChecked, notCheckableTotal,
                latestHash != null ? BinaryCertFormat.toHex(latestHash) : null,
                latestSeq, System.nanoTime() - t0,
                failures, recoveryNotes, perBatch);
    }

    private static String verifyCorrections(ByteBuffer bb, BinaryCertFormat.HeaderInfo h, Map<Integer, ParsedCorr> out) {
        bb.position(h.correctionsOffset);
        double[] mA = new double[3], m2A = new double[3];
        double[] mB = new double[3], m2B = new double[3];
        double[] mR = new double[3], m2R = new double[3];
        for (int i = 0; i < h.correctionCount; i++) {
            int kid = bb.getInt();
            long nA = bb.getLong();
            mA[0] = bb.getDouble(); mA[1] = bb.getDouble(); mA[2] = bb.getDouble();
            m2A[0] = bb.getDouble(); m2A[1] = bb.getDouble(); m2A[2] = bb.getDouble();
            long nB = bb.getLong();
            mB[0] = bb.getDouble(); mB[1] = bb.getDouble(); mB[2] = bb.getDouble();
            m2B[0] = bb.getDouble(); m2B[1] = bb.getDouble(); m2B[2] = bb.getDouble();
            long countAfter = bb.getLong();
            mR[0] = bb.getDouble(); mR[1] = bb.getDouble(); mR[2] = bb.getDouble();
            m2R[0] = bb.getDouble(); m2R[1] = bb.getDouble(); m2R[2] = bb.getDouble();

            long nR = nA - nB;
            if (nB < 0 || nR < 0) return "ERR_CHAN_NEGATIVE_COUNT keyId=" + kid;
            if (nR != countAfter) return "ERR_CHAN_COUNT_MISMATCH keyId=" + kid;

            ParsedCorr pc = new ParsedCorr(countAfter, nB);
            for (int f = 0; f < 3; f++) {
                double expMean = nR == 0 ? 0.0 : (nA * mA[f] - nB * mB[f]) / nR;
                double expM2;
                if (nR < 2) {
                    expM2 = 0.0;
                } else {
                    double d = mB[f] - expMean;
                    double raw = m2A[f] - m2B[f] - (d * d) * ((double) nR * nB / nA);
                    expM2 = (raw <= 0.0 || !Double.isFinite(raw)) ? 0.0 : raw;
                }
                if (!close(expMean, mR[f], 1e-11)) return "ERR_CHAN_MEAN_MISMATCH keyId=" + kid + " feat=" + f;
                if (!close(expM2, m2R[f], 1e-9)) return "ERR_CHAN_M2_MISMATCH keyId=" + kid + " feat=" + f;
                pc.meanB[f] = mB[f];
                pc.m2B[f] = m2B[f];
                pc.meanAfter[f] = mR[f];
                pc.stdAfter[f] = (nR >= 2 && m2R[f] > 0.0) ? Math.sqrt(m2R[f] / (nR - 1)) : 0.0;
            }
            out.put(kid, pc);
        }
        return null;
    }

    private static String verifyEntriesInternal(ByteBuffer bb, BinaryCertFormat.HeaderInfo h, Map<Integer, ParsedCorr> corrs) {
        bb.position(h.entriesOffset);
        boolean isSafeRange = h.strategyCode == BinaryCertFormat.STRATEGY_SAFE_RANGE;
        double[] m = new double[3], z = new double[3];
        double[] muO = new double[3], sdO = new double[3];
        double[] muN = new double[3], sdN = new double[3];
        double[] g = new double[3];

        for (int i = 0; i < h.entryCount; i++) {
            long bid = bb.getLong();
            int kid = bb.getInt();
            bb.getInt(); // rowCount
            m[0] = bb.getDouble(); m[1] = bb.getDouble(); m[2] = bb.getDouble();
            z[0] = bb.getDouble(); z[1] = bb.getDouble(); z[2] = bb.getDouble();
            muO[0] = bb.getDouble(); muO[1] = bb.getDouble(); muO[2] = bb.getDouble();
            sdO[0] = bb.getDouble(); sdO[1] = bb.getDouble(); sdO[2] = bb.getDouble();
            muN[0] = bb.getDouble(); muN[1] = bb.getDouble(); muN[2] = bb.getDouble();
            sdN[0] = bb.getDouble(); sdN[1] = bb.getDouble(); sdN[2] = bb.getDouble();
            g[0] = bb.getDouble(); g[1] = bb.getDouble(); g[2] = bb.getDouble();
            byte decision = bb.get();

            ParsedCorr kc = corrs.get(kid);
            if (kc != null) {
                for (int f = 0; f < 3; f++) {
                    if (!close(kc.meanAfter[f], muN[f], 1e-11)) {
                        return "batch=" + bid + " keyId=" + kid + " ERR_CERT_MEAN_NEW_MISMATCH";
                    }
                    if (!close(kc.stdAfter[f], sdN[f], 1e-11)) {
                        return "batch=" + bid + " keyId=" + kid + " ERR_CERT_STD_NEW_MISMATCH";
                    }
                }
            }

            if (!isSafeRange) {
                if (decision != BinaryCertFormat.DECISION_RESCORED) {
                    return "batch=" + bid + " keyId=" + kid + " ERR_CERT_DECISION_MISMATCH";
                }
                continue;
            }

            boolean allSafe = true;
            for (int f = 0; f < 3; f++) {
                if (sdO[f] <= 0.0 || sdN[f] <= 0.0 || !Double.isFinite(sdO[f]) || !Double.isFinite(sdN[f])) {
                    if (!close(0.0, g[f], 1e-15)) return "batch=" + bid + " keyId=" + kid + " ERR_CERT_GUARD_MISMATCH";
                    allSafe = false;
                    continue;
                }
                if (Double.isInfinite(m[f])) {
                    if (!close(0.0, g[f], 1e-15)) return "batch=" + bid + " keyId=" + kid + " ERR_CERT_GUARD_MISMATCH";
                    continue;
                }
                if (m[f] <= 0.0) {
                    if (!close(0.0, g[f], 1e-15)) return "batch=" + bid + " keyId=" + kid + " ERR_CERT_GUARD_MISMATCH";
                    allSafe = false;
                    continue;
                }
                double zUpper = Math.max(1.0, z[f] + Math.min(m[f], 1e6));
                double scale = Math.max(1.0, Math.max(Math.max(Math.abs(muO[f]), Math.abs(muN[f])), Math.max(sdO[f], sdN[f])));
                double expG = 2e-6 * zUpper * sdN[f] + 1e-9 * scale;
                if (!close(expG, g[f], 1e-15)) {
                    return "batch=" + bid + " keyId=" + kid + " ERR_CERT_GUARD_MISMATCH";
                }
                double lhs = Math.abs(muN[f] - muO[f]) + z[f] * Math.abs(sdN[f] - sdO[f]);
                if (!((lhs + expG) < (m[f] * sdN[f]))) {
                    allSafe = false;
                }
            }
            byte expectedDecision = allSafe ? BinaryCertFormat.DECISION_SKIPPED : BinaryCertFormat.DECISION_RESCORED;
            if (expectedDecision != decision) {
                return "batch=" + bid + " keyId=" + kid + " ERR_CERT_DECISION_MISMATCH";
            }
        }
        return null;
    }

    private static String auditEntryBinary(AuditForest forest,
                                           RetainedBatchView bv,
                                           int start,
                                           int count,
                                           byte[] data,
                                           int off) {
        ByteBuffer bb = ByteBuffer.wrap(data, off, BinaryCertFormat.ENTRY_SIZE).order(ByteOrder.BIG_ENDIAN);
        bb.position(off + 16);
        double[] m = {bb.getDouble(), bb.getDouble(), bb.getDouble()};
        double[] z = {bb.getDouble(), bb.getDouble(), bb.getDouble()};
        double[] muO = {bb.getDouble(), bb.getDouble(), bb.getDouble()};
        double[] sdO = {bb.getDouble(), bb.getDouble(), bb.getDouble()};
        double[] muN = {bb.getDouble(), bb.getDouble(), bb.getDouble()};
        double[] sdN = {bb.getDouble(), bb.getDouble(), bb.getDouble()};

        double[] invO = {sdO[0] > 0 ? 1.0 / sdO[0] : 0.0, sdO[1] > 0 ? 1.0 / sdO[1] : 0.0, sdO[2] > 0 ? 1.0 / sdO[2] : 0.0};
        double[] invN = {sdN[0] > 0 ? 1.0 / sdN[0] : 0.0, sdN[1] > 0 ? 1.0 / sdN[1] : 0.0, sdN[2] > 0 ? 1.0 / sdN[2] : 0.0};

        double[] realM = {Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY};
        double[] realZ = new double[3];
        for (int r = 0; r < count; r++) {
            int idx = bv.keyRowIndices[start + r];
            float z0 = sdO[0] > 0 ? (float) ((bv.cpu[idx] - muO[0]) * invO[0]) : 0.0f;
            float z1 = sdO[1] > 0 ? (float) ((bv.mem[idx] - muO[1]) * invO[1]) : 0.0f;
            float z2 = sdO[2] > 0 ? (float) ((bv.latency[idx] - muO[2]) * invO[2]) : 0.0f;
            float err = bv.statusCode[idx] >= 400 ? 1.0f : 0.0f;
            forest.scoreRow(z0, z1, z2, err, realM, realZ);
        }
        for (int f = 0; f < 3; f++) {
            if (Double.isInfinite(realM[f]) != Double.isInfinite(m[f])
                    || (!Double.isInfinite(realM[f]) && !close(realM[f], m[f], 1e-12))) {
                return "AUDIT_MARGIN_MISMATCH feat=" + f + " realM=" + realM[f] + " certM=" + m[f];
            }
            if (!close(realZ[f], z[f], 1e-12)) {
                return "AUDIT_ZMAX_MISMATCH feat=" + f + " realZ=" + realZ[f] + " certZ=" + z[f];
            }
        }

        double[] dummyM = {Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY};
        double[] dummyZ = new double[3];
        for (int r = 0; r < count; r++) {
            int idx = bv.keyRowIndices[start + r];
            float z0 = sdN[0] > 0 ? (float) ((bv.cpu[idx] - muN[0]) * invN[0]) : 0.0f;
            float z1 = sdN[1] > 0 ? (float) ((bv.mem[idx] - muN[1]) * invN[1]) : 0.0f;
            float z2 = sdN[2] > 0 ? (float) ((bv.latency[idx] - muN[2]) * invN[2]) : 0.0f;
            float err = bv.statusCode[idx] >= 400 ? 1.0f : 0.0f;
            double realScore = forest.scoreRow(z0, z1, z2, err, dummyM, dummyZ);
            boolean realFlag = realScore < 0.0;
            if (Math.abs(realScore - bv.scores[idx]) > 1e-12 || realFlag != bv.flags[idx]) {
                return "AUDIT_SCORE_MISMATCH row=" + idx;
            }
        }
        return null;
    }

    private static boolean close(double a, double b, double tol) {
        if (Double.isNaN(a) && Double.isNaN(b)) return true;
        if (a == b) return true;
        double diff = Math.abs(a - b);
        return diff <= tol || diff <= tol * Math.max(Math.abs(a), Math.abs(b));
    }
}
