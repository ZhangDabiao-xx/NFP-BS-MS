package org.example.nfp;

import com.google.gson.GsonBuilder;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/** 可选监控；实验入口可单独启用旧路线预算，正式入口不改变旧路线停止条件。 */
public final class NfpRunMetrics implements AutoCloseable {
    static final String BENCHMARK_SECONDS_PROPERTY = "nfp.benchmark.legacySeconds";
    private static final ThreadLocal<NfpRunMetrics> ACTIVE = new ThreadLocal<>();
    private final long startNanos = System.nanoTime();
    private final Thread sampler;
    private volatile boolean sampling = true;
    private volatile long sampledPeakHeapBytes;
    private final String heartbeatPath = System.getProperty("nfp.metrics.heartbeat", "");
    private final double benchmarkSeconds = Double.parseDouble(System.getProperty(BENCHMARK_SECONDS_PROPERTY, "0"));
    public String route;
    public String stopReason = "completed";
    public boolean coverageAndGeometryValidated;
    public boolean rectangleBridgeDirectionsValidated;
    public long primitiveNfpCalls, cacheHits, cacheMisses, cacheEvictions;
    public long peakCacheEntries, peakCacheEstimatedBytes;
    public long pairAttempts, sampledPositions, validPlacements, blocksConstructed;
    public long peakFrontierNodes, peakChildrenRetained, rootsProcessed, rootBudgetStops, sampledPairTruncations;
    public double elapsedSeconds;

    public NfpRunMetrics(String route) {
        if (ACTIVE.get() != null) throw new IllegalStateException("An NFP monitor is already active.");
        this.route = route;
        ACTIVE.set(this);
        sample();
        // 相同监控用于两种路线；采样峰值不是精确分配峰值，也不是缓存保留字节数。
        sampler = new Thread(() -> {
            long lastHeartbeat = 0;
            while (sampling) {
                sample();
                if (!heartbeatPath.isEmpty() && System.nanoTime() - lastHeartbeat >= 1_000_000_000L) {
                    // 独立实验进程被外部时限终止时，保留最近一次观测；不伪装为完整报告。
                    try {
                        Map<String, Object> progress = values();
                        progress.put("incompleteMeasurement", true);
                        progress.put("elapsedSeconds", (System.nanoTime() - startNanos) / 1_000_000_000.0);
                        Files.writeString(Path.of(heartbeatPath), new GsonBuilder().serializeNulls().create().toJson(progress));
                    } catch (IOException ignored) { /* 正常结束的最终报告仍由主线程写入。 */ }
                    lastHeartbeat = System.nanoTime();
                }
                try { Thread.sleep(20); } catch (InterruptedException stopped) { break; }
            }
        }, "nfp-heap-sampler");
        sampler.setDaemon(true);
        sampler.start();
    }

    private void sample() {
        sampledPeakHeapBytes = Math.max(sampledPeakHeapBytes,
                ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed());
    }

    static void legacyLookup(boolean hit) {
        NfpRunMetrics m = ACTIVE.get();
        if (m != null) { if (hit) m.cacheHits++; else m.cacheMisses++; }
    }

    static void legacyCacheSize(int entries) {
        NfpRunMetrics m = ACTIVE.get();
        if (m != null) m.peakCacheEntries = Math.max(m.peakCacheEntries, entries);
    }

    static void primitiveCall() {
        NfpRunMetrics m = ACTIVE.get();
        if (m != null) {
            // 仅独立比较进程设置该值，在几何运算之间停止，不触碰旧评分与缓存内容。
            if (m.benchmarkSeconds > 0 && (System.nanoTime() - m.startNanos) / 1_000_000_000.0 >= m.benchmarkSeconds) {
                throw new BenchmarkTimeLimitException();
            }
            m.primitiveNfpCalls++;
        }
    }

    public static final class BenchmarkTimeLimitException extends RuntimeException {
        public BenchmarkTimeLimitException() { super("NFP benchmark time limit reached"); }
    }

    public Map<String, Object> values() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("route", route); result.put("stopReason", stopReason);
        result.put("elapsedSeconds", elapsedSeconds);
        result.put("sampledPeakHeapBytes", sampledPeakHeapBytes);
        result.put("heapSamplingIntervalSeconds", 0.020);
        result.put("coverageAndGeometryValidated", coverageAndGeometryValidated);
        result.put("rectangleBridgeDirectionsValidated", rectangleBridgeDirectionsValidated);
        result.put("primitiveNfpCalls", primitiveNfpCalls); result.put("pairAttempts", pairAttempts);
        result.put("cacheHits", cacheHits); result.put("cacheMisses", cacheMisses);
        result.put("cacheEvictions", cacheEvictions); result.put("peakCacheEntries", peakCacheEntries);
        // 旧路线不做对象尺寸估计，禁止把未采集值误报为零缓存占用。
        result.put("peakCacheEstimatedBytes", route.equals("LEGACY") ? null : peakCacheEstimatedBytes);
        result.put("sampledPositions", sampledPositions); result.put("validPlacements", validPlacements);
        result.put("blocksConstructed", blocksConstructed); result.put("peakFrontierNodes", peakFrontierNodes);
        result.put("peakChildrenRetained", peakChildrenRetained); result.put("rootsProcessed", rootsProcessed);
        result.put("rootBudgetStops", rootBudgetStops); result.put("sampledPairTruncations", sampledPairTruncations);
        return result;
    }

    public void write(Path path, NfpRoutingConfig.Settings settings, int irregularCount) throws IOException {
        Map<String, Object> result = values();
        result.put("settings", settings); result.put("geometricIrregularCount", irregularCount);
        Files.createDirectories(path.toAbsolutePath().getParent());
        Files.writeString(path, new GsonBuilder().serializeNulls().setPrettyPrinting().create().toJson(result),
                StandardCharsets.UTF_8);
    }

    @Override public void close() {
        elapsedSeconds = (System.nanoTime() - startNanos) / 1_000_000_000.0;
        sampling = false; sampler.interrupt();
        try { sampler.join(1000); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        // 停止采样线程后再做最终采样，避免两个 max 写入相互覆盖峰值。
        sample();
        ACTIVE.remove();
    }
}
