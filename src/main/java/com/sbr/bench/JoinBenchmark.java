package com.sbr.bench;

import com.sbr.core.BaselineSnapshot;
import com.sbr.core.ParquetArrowLoader;
import com.sbr.engine.JoinStrategy;
import com.sbr.engine.OffHeapBroadcastSimdJoin;
import com.sbr.engine.OffHeapScalarJoin;
import com.sbr.engine.OffHeapSimdJoin;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

@BenchmarkMode({Mode.AverageTime, Mode.SampleTime})
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 1, jvmArgsAppend = {
        "--add-modules=jdk.incubator.vector",
        "--enable-native-access=ALL-UNNAMED",
        "--add-opens=java.base/java.nio=ALL-UNNAMED"
})
@State(Scope.Benchmark)
public class JoinBenchmark {

    @Param({"256", "1024", "4096"})
    public int batchSize;

    private ParquetArrowLoader.LoadedTable hist;
    private ParquetArrowLoader.LoadedTable stream;
    private BaselineSnapshot snapshot;

    private int[] keyIds;
    private double[] cpu;
    private double[] mem;
    private double[] latency;
    private int[] statusCode;
    private FloatBuffer outFeatures;

    private int[] sortedKeyIds;
    private double[] sortedCpu;
    private double[] sortedMem;
    private double[] sortedLatency;
    private int[] sortedStatusCode;

    private JoinStrategy hashMapJoin;
    private JoinStrategy primitiveArrayJoin;
    private JoinStrategy offHeapScalarJoin;
    private JoinStrategy offHeapSimdJoin;
    private JoinStrategy offHeapBroadcastSimdJoin;

    @Setup(Level.Trial)
    public void setup() throws Exception {
        hist = ParquetArrowLoader.load(Path.of("data/historical.parquet"), null);
        stream = ParquetArrowLoader.load(Path.of("data/stream.parquet"), hist.dictionary, batchSize);
        snapshot = BaselineSnapshot.fromArrowNormalRows(1L, hist);

        keyIds = new int[batchSize];
        cpu = new double[batchSize];
        mem = new double[batchSize];
        latency = new double[batchSize];
        statusCode = new int[batchSize];
        for (int i = 0; i < batchSize; i++) {
            keyIds[i] = stream.keyId.get(i);
            cpu[i] = stream.cpu.get(i);
            mem[i] = stream.mem.get(i);
            latency[i] = stream.latency.get(i);
            statusCode[i] = stream.statusCode.get(i);
        }

        outFeatures = ByteBuffer.allocateDirect(batchSize * 4 * Float.BYTES)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer();

        Integer[] order = new Integer[batchSize];
        for (int i = 0; i < batchSize; i++) order[i] = i;
        java.util.Arrays.sort(order, (a, b) -> Integer.compare(keyIds[a], keyIds[b]));
        sortedKeyIds = new int[batchSize];
        sortedCpu = new double[batchSize];
        sortedMem = new double[batchSize];
        sortedLatency = new double[batchSize];
        sortedStatusCode = new int[batchSize];
        for (int i = 0; i < batchSize; i++) {
            int src = order[i];
            sortedKeyIds[i] = keyIds[src];
            sortedCpu[i] = cpu[src];
            sortedMem[i] = mem[src];
            sortedLatency[i] = latency[src];
            sortedStatusCode[i] = statusCode[src];
        }

        hashMapJoin = new JoinStrategy.HashMapJoin(snapshot, hist.dictionary);
        primitiveArrayJoin = new JoinStrategy.PrimitiveArrayJoin(snapshot);
        offHeapScalarJoin = new OffHeapScalarJoin(snapshot);
        offHeapSimdJoin = new OffHeapSimdJoin(snapshot);
        offHeapBroadcastSimdJoin = new OffHeapBroadcastSimdJoin(snapshot);
    }

    @TearDown(Level.Trial)
    public void teardown() {
        if (snapshot != null) snapshot.close();
        if (stream != null) stream.close();
        if (hist != null) hist.close();
    }

    @Benchmark
    public FloatBuffer hashmapBaseline() {
        outFeatures.clear();
        hashMapJoin.buildFeatures(keyIds, cpu, mem, latency, statusCode, batchSize, outFeatures);
        return outFeatures;
    }

    @Benchmark
    public FloatBuffer primitiveArray() {
        outFeatures.clear();
        primitiveArrayJoin.buildFeatures(keyIds, cpu, mem, latency, statusCode, batchSize, outFeatures);
        return outFeatures;
    }

    @Benchmark
    public FloatBuffer offHeapScalar() {
        outFeatures.clear();
        offHeapScalarJoin.buildFeatures(keyIds, cpu, mem, latency, statusCode, batchSize, outFeatures);
        return outFeatures;
    }

    @Benchmark
    public FloatBuffer offHeapSimd() {
        outFeatures.clear();
        offHeapSimdJoin.buildFeatures(keyIds, cpu, mem, latency, statusCode, batchSize, outFeatures);
        return outFeatures;
    }

    @Benchmark
    public FloatBuffer offHeapBroadcastSimd() {
        outFeatures.clear();
        offHeapBroadcastSimdJoin.buildFeatures(sortedKeyIds, sortedCpu, sortedMem, sortedLatency, sortedStatusCode, batchSize, outFeatures);
        return outFeatures;
    }
}
