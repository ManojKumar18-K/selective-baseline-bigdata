package com.sbr.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sbr.cert.BinaryCertFormat;
import com.sbr.cert.CertificateStore;
import com.sbr.cert.CertificateVerifier;
import com.sbr.core.BaselineSnapshot;
import com.sbr.core.BaselineVersionManager;
import com.sbr.core.MmapRingBuffer;
import com.sbr.core.ParquetArrowLoader;
import com.sbr.dist.CorrectionMessage;
import com.sbr.dist.DistributedNode;
import com.sbr.engine.BatchScorer;
import com.sbr.engine.MicroBatch;
import com.sbr.repair.RepairEngine;
import com.sbr.repair.SafeRangeTest;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Embedded HTTP + SSE operations server exposing real engine metrics, retained batch tape,
 * interactive late-confirmation repair, two local TCP partition nodes, and benchmark artifacts.
 */
public final class SbrServerMain implements AutoCloseable {

    private static final int BATCH_SIZE = 256;
    private static final int MAX_RETAINED_BATCHES = 64;

    private final ObjectMapper mapper = new ObjectMapper();
    private final Path uiDistDir;
    private final Path benchDir;
    private final Path treesPath;
    private final Path onnxPath;
    private final byte[] treesModelHash;
    private final byte[] onnxModelHash;
    private final CertificateStore certStore;
    private final ParquetArrowLoader.LoadedTable hist;
    private final ParquetArrowLoader.LoadedTable stream;
    private final List<RepairEngine.ConfirmationEvent> allConfirmations;
    private final BatchScorer scorer;
    private final MmapRingBuffer ring;
    private final DistributedNode nodeA;
    private final DistributedNode nodeB;

    private BaselineSnapshot cleanInitialSnapshot;
    private BaselineVersionManager versionManager;
    private RepairEngine engine;
    private long nextBatchId = 0L;
    private int streamCursor = 0;
    private int confirmCursor = 0;
    private Map<String, Object> lastRepairSummary = Collections.emptyMap();
    private final AtomicLong totalIngestNanos = new AtomicLong(0L);
    private final AtomicInteger lastSseClients = new AtomicInteger(0);

    private final HttpServer server;
    private final List<HttpExchange> sseClients = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService sseScheduler = Executors.newSingleThreadScheduledExecutor();
    private final Object engineLock = new Object();

    public SbrServerMain(int httpPort, Path dataDir, Path modelsDir, Path benchDir, Path uiDistDir) throws Exception {
        this.uiDistDir = uiDistDir;
        this.benchDir = benchDir;
        this.treesPath = modelsDir.resolve("trees.json");
        this.onnxPath = modelsDir.resolve("anomaly_model.onnx");
        this.treesModelHash = CertificateVerifier.hashFileBytes(treesPath);
        this.onnxModelHash = CertificateVerifier.hashFileBytes(onnxPath);
        this.certStore = new CertificateStore(dataDir.resolve("certificates"));
        this.certStore.clear();
        this.hist = ParquetArrowLoader.load(dataDir.resolve("historical.parquet"), null);
        this.stream = ParquetArrowLoader.load(dataDir.resolve("stream.parquet"), hist.dictionary, 65_536);
        this.cleanInitialSnapshot = BaselineSnapshot.fromArrowNormalRows(0L, hist);
        this.scorer = new BatchScorer(treesPath, onnxPath);
        this.ring = MmapRingBuffer.create(dataDir.resolve("live-ring.mmap"), 4096, true);
        this.allConfirmations = loadConfirmations(dataDir.resolve("confirmations.jsonl"));

        // Wire two real local TCP partition nodes with cross-node certificate verification
        Path manifestsDir = dataDir.resolve("manifests");
        this.nodeA = new DistributedNode("node-A", 0, 2, 0, "127.0.0.1", 0,
                manifestsDir.resolve("node-a"), List.of("historical.parquet", "stream.parquet"), null);
        this.nodeB = new DistributedNode("node-B", 1, 2, 0, "127.0.0.1", nodeA.listenPort(),
                manifestsDir.resolve("node-b"), List.of("historical.parquet", "stream.parquet"), null);
        this.nodeA.enableCertificateVerification(treesModelHash, onnxModelHash);
        this.nodeB.enableCertificateVerification(treesModelHash, onnxModelHash);

        resetEngine();
        // Run one initial realistic SAFE_RANGE repair so the Repair Tape opens with real data!
        triggerRepair(SafeRangeTest.Strategy.SAFE_RANGE, 120);

        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", httpPort), 0);
        this.server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());

        server.createContext("/api/state", this::handleState);
        server.createContext("/api/batch/", this::handleBatchDetail);
        server.createContext("/api/repair", this::handleRepair);
        server.createContext("/api/verify", this::handleVerify);
        server.createContext("/api/certificates/recover", this::handleRecover);
        server.createContext("/api/certificates/export/", this::handleExportCertJson);
        server.createContext("/api/replay", this::handleReplay);
        server.createContext("/api/reset", this::handleReset);
        server.createContext("/api/benchmarks", this::handleBenchmarks);
        server.createContext("/api/benchmarks.csv", this::handleBenchmarksCsv);
        server.createContext("/api/events", this::handleSse);
        server.createContext("/", this::handleStatic);

        sseScheduler.scheduleAtFixedRate(this::broadcastStateQuietly, 1000, 1000, TimeUnit.MILLISECONDS);
    }

    private List<RepairEngine.ConfirmationEvent> loadConfirmations(Path path) throws IOException {
        List<RepairEngine.ConfirmationEvent> list = new ArrayList<>();
        if (!Files.exists(path)) return list;
        try (BufferedReader br = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            String line;
            while ((line = br.readLine()) != null) {
                JsonNode n = mapper.readTree(line);
                String key = n.get("node_id").asText() + "|" + n.get("service_id").asText();
                int k = hist.dictionary.lookup(key);
                if (k >= 0) {
                    list.add(new RepairEngine.ConfirmationEvent(
                            n.get("event_index").asLong(),
                            k,
                            n.get("cpu_usage").asDouble(),
                            n.get("mem_usage").asDouble(),
                            n.get("latency_ms").asDouble()));
                }
            }
        }
        return list;
    }

    private void resetEngine() {
        synchronized (engineLock) {
            if (engine != null) engine.close();
            if (versionManager != null) versionManager.close();
            versionManager = new BaselineVersionManager(cleanInitialSnapshot.retain());
            engine = new RepairEngine(hist.dictionary, versionManager, scorer, MAX_RETAINED_BATCHES, true);
            engine.attachCertificateStore(certStore, treesModelHash, onnxModelHash);
            try {
                certStore.clear();
            } catch (IOException ignored) {
            }
            nextBatchId = 0L;
            streamCursor = 0;
            confirmCursor = 0;
            totalIngestNanos.set(0L);
            lastRepairSummary = Collections.emptyMap();
            replayBatchesInternal(MAX_RETAINED_BATCHES);
        }
    }

    private int replayBatchesInternal(int count) {
        int pushed = 0;
        MmapRingBuffer.EventView view = new MmapRingBuffer.EventView();
        long[] evIdx = new long[BATCH_SIZE];
        long[] ts = new long[BATCH_SIZE];
        int[] kid = new int[BATCH_SIZE];
        double[] cpu = new double[BATCH_SIZE];
        double[] mem = new double[BATCH_SIZE];
        double[] lat = new double[BATCH_SIZE];
        int[] st = new int[BATCH_SIZE];
        byte[] gt = new byte[BATCH_SIZE];

        for (int b = 0; b < count; b++) {
            if (streamCursor + BATCH_SIZE > stream.rowCount) {
                break;
            }
            long t0 = System.nanoTime();
            for (int i = 0; i < BATCH_SIZE; i++) {
                int r = streamCursor + i;
                ring.tryPublish(
                        stream.timestamp.get(r), r, stream.keyId.get(r),
                        stream.cpu.get(r), stream.mem.get(r), stream.latency.get(r),
                        stream.statusCode.get(r), stream.isAnomaly.get(r));
            }
            for (int i = 0; i < BATCH_SIZE; i++) {
                ring.tryPoll(view);
                evIdx[i] = view.eventIndex;
                ts[i] = view.timestamp;
                kid[i] = view.keyId;
                cpu[i] = view.cpu;
                mem[i] = view.mem;
                lat[i] = view.latency;
                st[i] = view.statusCode;
                gt[i] = view.isAnomaly;
            }
            engine.ingestAndScore(nextBatchId++, BATCH_SIZE, evIdx, ts, kid, cpu, mem, lat, st, gt);
            totalIngestNanos.addAndGet(System.nanoTime() - t0);
            streamCursor += BATCH_SIZE;
            pushed++;
        }
        return pushed;
    }

    private Map<String, Object> triggerRepair(SafeRangeTest.Strategy strategy, int count) {
        synchronized (engineLock) {
            List<RepairEngine.ConfirmationEvent> batchConf = new ArrayList<>();
            int scanned = 0;
            // Pick confirmations that fall inside the retained stream window
            while (batchConf.size() < count && scanned < allConfirmations.size()) {
                RepairEngine.ConfirmationEvent ev = allConfirmations.get((confirmCursor + scanned) % allConfirmations.size());
                scanned++;
                if (ev.eventIndex < streamCursor) {
                    batchConf.add(ev);
                }
            }
            confirmCursor = (confirmCursor + Math.max(1, scanned / 4)) % Math.max(1, allConfirmations.size());

            RepairEngine.RepairReport rep = engine.applyLateConfirmations(batchConf, strategy);

            // Exchange compact per-key correction deltas + compact binary RepairCertificate (never raw events) between local nodes
            byte[] certBytes = engine.lastCertificateBytes();
            for (var e : rep.removedDeltas.entrySet()) {
                int k = e.getKey();
                BaselineSnapshot.DeltaAccumulator d = e.getValue();
                String keyName = hist.dictionary.nameOf(k);
                if (nodeA.ownsKey(k)) {
                    nodeA.applyLocalCorrection(keyName, d.n, d.mean, d.m2, certBytes);
                    CorrectionMessage msg = CorrectionMessage.createWithCertificate(
                            nodeA.currentSnapshotId(), nodeA.allocateOutgoingSequence(),
                            nodeA.nodeId(), nodeA.partitionId(), k, keyName, d.n, d.mean, d.m2, certBytes);
                    sendToPort(nodeB.listenPort(), msg);
                } else {
                    nodeB.applyLocalCorrection(keyName, d.n, d.mean, d.m2, certBytes);
                    CorrectionMessage msg = CorrectionMessage.createWithCertificate(
                            nodeB.currentSnapshotId(), nodeB.allocateOutgoingSequence(),
                            nodeB.nodeId(), nodeB.partitionId(), k, keyName, d.n, d.mean, d.m2, certBytes);
                    sendToPort(nodeA.listenPort(), msg);
                }
            }

            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("strategy", rep.strategy.name());
            summary.put("confirmationsReceived", rep.confirmationsReceived);
            summary.put("admittedRemoved", rep.admittedRemoved);
            summary.put("touchedKeys", rep.touchedKeys);
            summary.put("batchesChecked", rep.batchesChecked);
            summary.put("batchesNotTouched", rep.batchesNotTouched);
            summary.put("batchesProvenUnchanged", rep.batchesProvenUnchanged);
            summary.put("batchesRescored", rep.batchesRescored);
            summary.put("batchesFlipped", rep.batchesFlipped);
            summary.put("pairsChecked", rep.pairsChecked);
            summary.put("pairsSkipped", rep.pairsSkipped);
            summary.put("pairsRescored", rep.pairsRescored);
            summary.put("rowsTotal", rep.rowsTotal);
            summary.put("rowsRescored", rep.rowsRescored);
            summary.put("rowsSkippedMatching", rep.rowsSkippedMatching);
            summary.put("touchedSkipPct", rep.touchedSkipPct());
            summary.put("matchingRowSkipPct", rep.matchingRowSkipPct());
            summary.put("overallRowSkipPct", rep.overallRowSkipPct());
            summary.put("decisionFlips", rep.decisionFlips);
            summary.put("repairTimeMs", rep.repairTimeNanos / 1e6);
            summary.put("baselineVersionId", rep.baselineVersionId);
            byte[] lastHash = engine.lastCertificateHashBytes();
            summary.put("certificateSeq", engine.lastCertificateSeq());
            summary.put("certificateHash", lastHash != null ? BinaryCertFormat.toHex(lastHash) : "");
            summary.put("certificateBytes", certStore.lastWriteBytes());
            summary.put("certificateWriteMs", certStore.lastWriteNanos() / 1e6);
            summary.put("timestampMs", System.currentTimeMillis());
            this.lastRepairSummary = summary;
            return summary;
        }
    }

    private void sendToPort(int port, CorrectionMessage msg) {
        try (java.net.Socket s = new java.net.Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), 500);
            s.setSoTimeout(1000);
            String json = mapper.writeValueAsString(msg) + "\n";
            s.getOutputStream().write(json.getBytes(StandardCharsets.UTF_8));
            s.getOutputStream().flush();
            s.getInputStream().read();
        } catch (IOException ignored) {
        }
    }

    private Map<String, Object> buildStatePayload() {
        synchronized (engineLock) {
            var mem = ManagementFactory.getMemoryMXBean();
            long heapUsed = mem.getHeapMemoryUsage().getUsed();
            long heapMax = mem.getHeapMemoryUsage().getMax();
            long scored = engine.totalEventsScored();
            long nanos = totalIngestNanos.get();
            double eventsPerSec = nanos > 0 ? (scored * 1e9 / nanos) : 0.0;

            List<Map<String, Object>> tape = new ArrayList<>();
            for (MicroBatch b : engine.retainedBatches()) {
                Map<String, Object> cell = new LinkedHashMap<>();
                cell.put("batchId", b.batchId);
                cell.put("size", b.size);
                cell.put("keyCount", b.uniqueKeyIds.length);
                cell.put("initialVersion", b.initialBaselineVersionId);
                cell.put("status", b.batchStatus().name());
                cell.put("flips", b.batchFlips());
                int flaggedCount = 0;
                for (boolean f : b.flags) if (f) flaggedCount++;
                cell.put("flagged", flaggedCount);
                tape.add(cell);
            }

            List<Map<String, Object>> flaggedList = new ArrayList<>();
            int limit = 0;
            for (RepairEngine.FlaggedEvent ev : engine.recentFlaggedEvents()) {
                if (limit++ >= 40) break;
                Map<String, Object> fm = new LinkedHashMap<>();
                fm.put("batchId", ev.batchId);
                fm.put("eventIndex", ev.eventIndex);
                fm.put("timestamp", ev.timestamp);
                fm.put("keyName", ev.keyName);
                fm.put("cpu", ev.cpu);
                fm.put("mem", ev.mem);
                fm.put("latency", ev.latency);
                fm.put("statusCode", ev.statusCode);
                fm.put("score", ev.score);
                fm.put("baselineVersionId", ev.baselineVersionId);
                flaggedList.add(fm);
            }

            Map<String, Object> metrics = new LinkedHashMap<>();
            metrics.put("eventsScored", scored);
            metrics.put("eventsPerSec", eventsPerSec);
            metrics.put("avgBatchLatencyMs", engine.avgBatchLatencyMs());
            metrics.put("p99BatchLatencyMs", engine.p99BatchLatencyMs());
            metrics.put("heapUsedMb", heapUsed / (1024.0 * 1024.0));
            metrics.put("heapMaxMb", heapMax / (1024.0 * 1024.0));
            metrics.put("arrowOffHeapMb", (hist.offHeapBytes + stream.offHeapBytes) / (1024.0 * 1024.0));
            metrics.put("baselineOffHeapMb", versionManager.totalOffHeapBytes() / (1024.0 * 1024.0));
            metrics.put("ringOffHeapMb", ring.totalBytes() / (1024.0 * 1024.0));
            metrics.put("liveBaselineVersions", versionManager.liveVersionCount());
            metrics.put("freedBaselineVersions", versionManager.freedVersionCount());
            metrics.put("totalFlagged", engine.totalFlagged());
            metrics.put("totalRepairs", engine.totalRepairs());
            metrics.put("totalFlips", engine.totalFlips());
            metrics.put("uniqueKeys", hist.dictionary.size());
            metrics.put("streamCursor", streamCursor);
            metrics.put("streamTotal", stream.rowCount);
            metrics.put("batchSize", BATCH_SIZE);
            metrics.put("retainedCount", tape.size());
            metrics.put("sseClients", lastSseClients.get());

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("timestampMs", System.currentTimeMillis());
            payload.put("metrics", metrics);
            payload.put("tape", tape);
            payload.put("flagged", flaggedList);
            payload.put("lastRepair", lastRepairSummary);
            payload.put("nodes", List.of(nodeA.status(), nodeB.status()));
            return payload;
        }
    }

    private void handleState(HttpExchange ex) throws IOException {
        sendJson(ex, 200, buildStatePayload());
    }

    private void handleBatchDetail(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        String idStr = path.substring("/api/batch/".length());
        long batchId;
        try {
            batchId = Long.parseLong(idStr);
        } catch (NumberFormatException e) {
            sendJson(ex, 400, Map.of("error", "Invalid batchId: " + idStr));
            return;
        }

        synchronized (engineLock) {
            MicroBatch found = null;
            for (MicroBatch b : engine.retainedBatches()) {
                if (b.batchId == batchId) {
                    found = b;
                    break;
                }
            }
            if (found == null) {
                sendJson(ex, 404, Map.of("error", "Batch not found or evicted: " + batchId));
                return;
            }
            List<Map<String, Object>> keys = new ArrayList<>();
            for (MicroBatch.KeyMarginState ks : found.keyStates) {
                Map<String, Object> km = new LinkedHashMap<>();
                km.put("keyId", ks.keyId);
                km.put("keyName", hist.dictionary.nameOf(ks.keyId));
                km.put("rowCount", ks.rowCount);
                km.put("status", ks.lastStatus.name());
                km.put("versionUsed", ks.versionUsed);
                km.put("flips", ks.lastFlips);
                km.put("m", ks.m);
                km.put("zMax", ks.zMax);
                km.put("meanUsed", ks.meanUsed);
                km.put("stdUsed", ks.stdUsed);
                km.put("meanNew", ks.lastMeanNew);
                km.put("stdNew", ks.lastStdNew);
                km.put("lhs", ks.lastLhs);
                km.put("guard", ks.lastGuard);
                km.put("rhs", ks.lastRhs);
                km.put("featureSafe", ks.lastFeatureSafe);
                keys.add(km);
            }
            // Sort touched/flipped keys to top for immediate ops readability
            keys.sort((a, b) -> Integer.compare(statusRank((String) b.get("status")), statusRank((String) a.get("status"))));
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("batchId", found.batchId);
            resp.put("size", found.size);
            resp.put("initialBaselineVersionId", found.initialBaselineVersionId);
            resp.put("status", found.batchStatus().name());
            resp.put("flips", found.batchFlips());
            resp.put("keys", keys);
            sendJson(ex, 200, resp);
        }
    }

    private static int statusRank(String status) {
        return switch (status) {
            case "DECISION_FLIPPED" -> 3;
            case "RESCORED" -> 2;
            case "PROVEN_UNCHANGED" -> 1;
            default -> 0;
        };
    }

    private void handleRepair(HttpExchange ex) throws IOException {
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, Map.of("error", "POST required"));
            return;
        }
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        SafeRangeTest.Strategy strategy = SafeRangeTest.Strategy.SAFE_RANGE;
        int count = 120;
        if (!body.isBlank()) {
            JsonNode n = mapper.readTree(body);
            if (n.has("strategy")) {
                strategy = SafeRangeTest.Strategy.valueOf(n.get("strategy").asText());
            }
            if (n.has("count")) {
                count = Math.max(1, Math.min(2000, n.get("count").asInt()));
            }
        }
        Map<String, Object> summary = triggerRepair(strategy, count);
        broadcastStateQuietly();
        sendJson(ex, 200, summary);
    }

    private void handleVerify(HttpExchange ex) throws IOException {
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, Map.of("error", "POST required"));
            return;
        }
        String query = ex.getRequestURI().getQuery();
        boolean audit = query != null && query.contains("mode=audit");
        boolean spot = query != null && query.contains("mode=spot");
        double spotRate = 0.05;
        if (spot && query != null) {
            for (String part : query.split("&")) {
                if (part.startsWith("rate=")) {
                    try {
                        spotRate = Math.max(0.01, Math.min(1.0, Double.parseDouble(part.substring(5))));
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        }
        CertificateVerifier.VerificationReport report;
        synchronized (engineLock) {
            if (spot) {
                report = CertificateVerifier.verifyStoreSpotCheck(
                        certStore, treesPath, onnxPath, engine.retainedBatchViews(), spotRate, 8);
            } else {
                report = CertificateVerifier.verifyStore(
                        certStore, treesPath, onnxPath, engine.retainedBatchViews(), audit);
            }
        }
        List<Map<String, Object>> perBatchList = new ArrayList<>();
        for (CertificateVerifier.BatchVerificationResult br : report.perBatch.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("batchId", br.batchId);
            m.put("status", br.status.name());
            m.put("checkedKeys", br.checkedKeys);
            m.put("notCheckableKeys", br.notCheckableKeys);
            m.put("failedKeys", br.failedKeys);
            m.put("reason", br.reason);
            perBatchList.add(m);
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("status", report.status.name());
        resp.put("mode", report.mode);
        resp.put("chainValid", report.chainValid);
        resp.put("tailAnchorValid", report.tailAnchorValid);
        resp.put("modelHashesValid", report.modelHashesValid);
        resp.put("certificatesChecked", report.certificatesChecked);
        resp.put("entriesChecked", report.entriesChecked);
        resp.put("spotSampledEntries", report.spotSampledEntries);
        resp.put("spotPoolEntries", report.spotPoolEntries);
        resp.put("spotDetectionProb10PctForgery", report.spotDetectionProb10PctForgery);
        resp.put("notCheckableCount", report.notCheckableCount);
        resp.put("latestCertificateHash", report.latestCertificateHash);
        resp.put("latestSequence", report.latestSequence);
        resp.put("verifyTimeMs", report.verifyTimeNanos / 1e6);
        resp.put("failures", report.failures);
        resp.put("recoveryNotes", report.recoveryNotes);
        resp.put("perBatch", perBatchList);
        sendJson(ex, 200, resp);
    }

    private void handleRecover(HttpExchange ex) throws IOException {
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, Map.of("error", "POST required"));
            return;
        }
        CertificateStore.RecoveryResult res;
        synchronized (engineLock) {
            res = certStore.recoverAnchor();
        }
        sendJson(ex, 200, Map.of(
                "recovered", res.recovered,
                "fromSequence", res.fromSequence,
                "toSequence", res.toSequence,
                "reason", res.reason));
    }

    private void handleExportCertJson(HttpExchange ex) throws IOException {
        String p = ex.getRequestURI().getPath();
        String name = p.substring("/api/certificates/export/".length()).replace(".json", "");
        try {
            long seq = Long.parseLong(name);
            String json = certStore.exportHumanJson(seq, hist.dictionary);
            sendText(ex, 200, "application/json", json);
        } catch (Exception e) {
            sendJson(ex, 404, Map.of("error", String.valueOf(e.getMessage())));
        }
    }

    private void handleReplay(HttpExchange ex) throws IOException {
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, Map.of("error", "POST required"));
            return;
        }
        int pushed;
        synchronized (engineLock) {
            pushed = replayBatchesInternal(8);
        }
        broadcastStateQuietly();
        sendJson(ex, 200, Map.of("batchesIngested", pushed, "streamCursor", streamCursor));
    }

    private void handleReset(HttpExchange ex) throws IOException {
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, Map.of("error", "POST required"));
            return;
        }
        resetEngine();
        broadcastStateQuietly();
        sendJson(ex, 200, Map.of("status", "reset"));
    }

    private void handleBenchmarks(HttpExchange ex) throws IOException {
        Map<String, Object> out = new LinkedHashMap<>();
        Path joinF = benchDir.resolve("join_benchmarks.json");
        Path repF = benchDir.resolve("repair_benchmarks.json");
        Path ovF = benchDir.resolve("margin_overhead.json");
        out.put("join", Files.exists(joinF) ? mapper.readTree(joinF.toFile()) : null);
        out.put("repair", Files.exists(repF) ? mapper.readTree(repF.toFile()) : null);
        out.put("marginOverhead", Files.exists(ovF) ? mapper.readTree(ovF.toFile()) : null);
        sendJson(ex, 200, out);
    }

    private void handleBenchmarksCsv(HttpExchange ex) throws IOException {
        Path csvF = benchDir.resolve("benchmarks.csv");
        if (!Files.exists(csvF)) {
            sendText(ex, 404, "text/plain", "benchmarks.csv not found. Run Phase 6 benchmarks first.");
            return;
        }
        byte[] bytes = Files.readAllBytes(csvF);
        ex.getResponseHeaders().set("Content-Type", "text/csv; charset=utf-8");
        ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"benchmarks.csv\"");
        ex.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private void handleSse(HttpExchange ex) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.getResponseHeaders().set("Connection", "keep-alive");
        ex.sendResponseHeaders(200, 0);
        sseClients.add(ex);
        lastSseClients.set(sseClients.size());
        // Push initial frame immediately
        try {
            String json = mapper.writeValueAsString(buildStatePayload());
            byte[] frame = ("data: " + json + "\n\n").getBytes(StandardCharsets.UTF_8);
            OutputStream os = ex.getResponseBody();
            os.write(frame);
            os.flush();
        } catch (IOException e) {
            sseClients.remove(ex);
            lastSseClients.set(sseClients.size());
            ex.close();
        }
    }

    private void broadcastStateQuietly() {
        if (sseClients.isEmpty()) return;
        byte[] frame;
        try {
            String json = mapper.writeValueAsString(buildStatePayload());
            frame = ("data: " + json + "\n\n").getBytes(StandardCharsets.UTF_8);
        } catch (IOException e) {
            return;
        }
        for (HttpExchange client : sseClients) {
            try {
                OutputStream os = client.getResponseBody();
                os.write(frame);
                os.flush();
            } catch (IOException e) {
                sseClients.remove(client);
                lastSseClients.set(sseClients.size());
                client.close();
            }
        }
    }

    private void handleStatic(HttpExchange ex) throws IOException {
        String reqPath = ex.getRequestURI().getPath();
        if (reqPath.equals("/")) reqPath = "/index.html";
        Path candidate = uiDistDir.resolve(reqPath.substring(1)).normalize();
        if (!candidate.startsWith(uiDistDir) || !Files.exists(candidate) || Files.isDirectory(candidate)) {
            candidate = uiDistDir.resolve("index.html");
        }
        if (!Files.exists(candidate)) {
            sendText(ex, 404, "text/plain", "UI build not found at " + uiDistDir);
            return;
        }
        byte[] bytes = Files.readAllBytes(candidate);
        ex.getResponseHeaders().set("Content-Type", contentType(candidate.toString()));
        ex.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static String contentType(String name) {
        if (name.endsWith(".html")) return "text/html; charset=utf-8";
        if (name.endsWith(".js")) return "application/javascript; charset=utf-8";
        if (name.endsWith(".css")) return "text/css; charset=utf-8";
        if (name.endsWith(".json")) return "application/json; charset=utf-8";
        if (name.endsWith(".svg")) return "image/svg+xml";
        if (name.endsWith(".woff2")) return "font/woff2";
        if (name.endsWith(".woff")) return "font/woff";
        if (name.endsWith(".png")) return "image/png";
        return "application/octet-stream";
    }

    private void sendJson(HttpExchange ex, int status, Object obj) throws IOException {
        byte[] bytes = mapper.writeValueAsBytes(obj);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private void sendText(HttpExchange ex, int status, String type, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", type + "; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    public void start() {
        server.start();
        System.out.println("SBR operations server listening at http://127.0.0.1:" + server.getAddress().getPort());
        System.out.println("Node A TCP: 127.0.0.1:" + nodeA.listenPort() + " | Node B TCP: 127.0.0.1:" + nodeB.listenPort());
    }

    @Override
    public void close() {
        sseScheduler.shutdownNow();
        for (HttpExchange c : sseClients) c.close();
        sseClients.clear();
        server.stop(0);
        synchronized (engineLock) {
            if (engine != null) engine.close();
            if (versionManager != null) versionManager.close();
        }
        nodeA.close();
        nodeB.close();
        ring.close();
        scorer.close();
        cleanInitialSnapshot.close();
        stream.close();
        hist.close();
    }

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 8080;
        SbrServerMain app = new SbrServerMain(
                port, Path.of("data"), Path.of("models"), Path.of("benchmarks"), Path.of("ui/dist"));
        Runtime.getRuntime().addShutdownHook(new Thread(app::close));
        app.start();
    }
}
