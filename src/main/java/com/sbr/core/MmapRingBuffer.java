package com.sbr.core;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.VarHandle;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Single-producer, single-consumer (SPSC) memory-mapped ring buffer using Java FFM API.
 * Header fields are separated onto distinct 64-byte cache lines to prevent false sharing.
 */
public final class MmapRingBuffer implements AutoCloseable {

    private static final long MAGIC = 0x5342525F52494E47L; // "SBR_RING"
    private static final int VERSION = 1;
    public static final int SLOT_SIZE = 64;
    private static final int HEADER_SIZE = 256;

    private static final long OFF_MAGIC = 0;
    private static final long OFF_VERSION = 8;
    private static final long OFF_SLOT_SIZE = 12;
    private static final long OFF_CAPACITY = 16;
    private static final long OFF_PRODUCER_SEQ = 64;
    private static final long OFF_CONSUMER_SEQ = 128;

    // Slot layout (64 bytes)
    private static final long S_TIMESTAMP = 0;
    private static final long S_EVENT_INDEX = 8;
    private static final long S_CPU = 16;
    private static final long S_MEM = 24;
    private static final long S_LAT = 32;
    private static final long S_KEY_ID = 40;
    private static final long S_STATUS = 44;
    private static final long S_IS_ANOMALY = 48;

    private static final VarHandle LONG_VH = ValueLayout.JAVA_LONG.varHandle();

    public static final class EventView {
        public long timestamp;
        public long eventIndex;
        public double cpu;
        public double mem;
        public double latency;
        public int keyId;
        public int statusCode;
        public byte isAnomaly;
    }

    private final Path filePath;
    private final int capacity;
    private final int mask;
    private final Arena arena;
    private final MemorySegment segment;
    private final MemorySegment prodSeqSeg;
    private final MemorySegment consSeqSeg;
    private final boolean deleteOnClose;

    private long cachedProducerSeq = 0L;
    private long cachedConsumerSeq = 0L;

    private MmapRingBuffer(Path filePath, int capacity, Arena arena, MemorySegment segment, boolean deleteOnClose) {
        this.filePath = filePath;
        this.capacity = capacity;
        this.mask = capacity - 1;
        this.arena = arena;
        this.segment = segment;
        this.prodSeqSeg = segment.asSlice(OFF_PRODUCER_SEQ, Long.BYTES);
        this.consSeqSeg = segment.asSlice(OFF_CONSUMER_SEQ, Long.BYTES);
        this.deleteOnClose = deleteOnClose;
    }

    public static MmapRingBuffer create(Path filePath, int capacity, boolean deleteOnClose) throws IOException {
        if (capacity <= 0 || (capacity & (capacity - 1)) != 0) {
            throw new IllegalArgumentException("Capacity must be a positive power of two: " + capacity);
        }
        if (filePath.getParent() != null) {
            Files.createDirectories(filePath.getParent());
        }
        long totalBytes = HEADER_SIZE + (long) capacity * SLOT_SIZE;
        Arena arena = Arena.ofShared();
        try (FileChannel ch = FileChannel.open(
                filePath,
                StandardOpenOption.CREATE,
                StandardOpenOption.READ,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING)) {
            MemorySegment seg = ch.map(FileChannel.MapMode.READ_WRITE, 0, totalBytes, arena);
            seg.set(ValueLayout.JAVA_LONG, OFF_MAGIC, MAGIC);
            seg.set(ValueLayout.JAVA_INT, OFF_VERSION, VERSION);
            seg.set(ValueLayout.JAVA_INT, OFF_SLOT_SIZE, SLOT_SIZE);
            seg.set(ValueLayout.JAVA_INT, OFF_CAPACITY, capacity);
            LONG_VH.setRelease(seg.asSlice(OFF_PRODUCER_SEQ, Long.BYTES), 0L);
            LONG_VH.setRelease(seg.asSlice(OFF_CONSUMER_SEQ, Long.BYTES), 0L);
            return new MmapRingBuffer(filePath, capacity, arena, seg, deleteOnClose);
        } catch (IOException | RuntimeException e) {
            arena.close();
            throw e;
        }
    }

    public boolean tryPublish(long timestamp,
                              long eventIndex,
                              int keyId,
                              double cpu,
                              double mem,
                              double latency,
                              int statusCode,
                              byte isAnomaly) {
        long pSeq = cachedProducerSeq;
        long cSeq = (long) LONG_VH.getAcquire(consSeqSeg);
        if (pSeq - cSeq >= capacity) {
            return false;
        }
        long offset = HEADER_SIZE + (long) (pSeq & mask) * SLOT_SIZE;
        segment.set(ValueLayout.JAVA_LONG, offset + S_TIMESTAMP, timestamp);
        segment.set(ValueLayout.JAVA_LONG, offset + S_EVENT_INDEX, eventIndex);
        segment.set(ValueLayout.JAVA_DOUBLE, offset + S_CPU, cpu);
        segment.set(ValueLayout.JAVA_DOUBLE, offset + S_MEM, mem);
        segment.set(ValueLayout.JAVA_DOUBLE, offset + S_LAT, latency);
        segment.set(ValueLayout.JAVA_INT, offset + S_KEY_ID, keyId);
        segment.set(ValueLayout.JAVA_INT, offset + S_STATUS, statusCode);
        segment.set(ValueLayout.JAVA_BYTE, offset + S_IS_ANOMALY, isAnomaly);

        long next = pSeq + 1L;
        cachedProducerSeq = next;
        LONG_VH.setRelease(prodSeqSeg, next);
        return true;
    }

    public boolean tryPoll(EventView out) {
        long cSeq = cachedConsumerSeq;
        long pSeq = (long) LONG_VH.getAcquire(prodSeqSeg);
        if (cSeq >= pSeq) {
            return false;
        }
        long offset = HEADER_SIZE + (long) (cSeq & mask) * SLOT_SIZE;
        out.timestamp = segment.get(ValueLayout.JAVA_LONG, offset + S_TIMESTAMP);
        out.eventIndex = segment.get(ValueLayout.JAVA_LONG, offset + S_EVENT_INDEX);
        out.cpu = segment.get(ValueLayout.JAVA_DOUBLE, offset + S_CPU);
        out.mem = segment.get(ValueLayout.JAVA_DOUBLE, offset + S_MEM);
        out.latency = segment.get(ValueLayout.JAVA_DOUBLE, offset + S_LAT);
        out.keyId = segment.get(ValueLayout.JAVA_INT, offset + S_KEY_ID);
        out.statusCode = segment.get(ValueLayout.JAVA_INT, offset + S_STATUS);
        out.isAnomaly = segment.get(ValueLayout.JAVA_BYTE, offset + S_IS_ANOMALY);

        long next = cSeq + 1L;
        cachedConsumerSeq = next;
        LONG_VH.setRelease(consSeqSeg, next);
        return true;
    }

    public int capacity() {
        return capacity;
    }

    public long totalBytes() {
        return segment.byteSize();
    }

    public long producerSequence() {
        return (long) LONG_VH.getAcquire(prodSeqSeg);
    }

    public long consumerSequence() {
        return (long) LONG_VH.getAcquire(consSeqSeg);
    }

    public long size() {
        return Math.max(0L, producerSequence() - consumerSequence());
    }

    public Path filePath() {
        return filePath;
    }

    @Override
    public void close() {
        if (arena.scope().isAlive()) {
            arena.close();
        }
        if (deleteOnClose) {
            try {
                Files.deleteIfExists(filePath);
            } catch (IOException ignored) {
            }
        }
    }
}
