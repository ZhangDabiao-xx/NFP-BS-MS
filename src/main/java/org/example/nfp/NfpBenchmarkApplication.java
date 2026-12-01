package org.example.nfp;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonParser;
import org.example.beamsearch.application.NFPToBeamSearchBridge;
import org.example.beamsearch.application.PackingRuntimeConfig;
import org.example.beamsearch.application.RunReportWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/** 单案例独立进程实验入口；外部驱动器仅作异常卡死的后备终止。 */
public final class NfpBenchmarkApplication {
    private NfpBenchmarkApplication() { }

    public static void main(String[] args) throws Exception {
        if (args.length != 5) {
            throw new IllegalArgumentException("Usage: <LEGACY|LARGE_SCALE> <input.json> <output> <nfpSeconds> <packingSeconds>");
        }
        NfpRoutingConfig.Mode mode = NfpRoutingConfig.Mode.valueOf(args[0]);
        if (mode == NfpRoutingConfig.Mode.AUTO) throw new IllegalArgumentException("Benchmark requires an explicit route");
        Path input = Path.of(args[1]), output = Path.of(args[2]);
        double nfpSeconds = Double.parseDouble(args[3]), packingSeconds = Double.parseDouble(args[4]);
        if (!Double.isFinite(packingSeconds) || packingSeconds < 0) throw new IllegalArgumentException("Invalid packing budget");
        Files.createDirectories(output);
        System.setProperty("nfp.metrics.heartbeat", output.resolve("nfp-progress.json").toAbsolutePath().toString());
        Files.writeString(output.resolve("phase.txt"), "NFP");
        if (!Double.isFinite(nfpSeconds) || nfpSeconds < 0) throw new IllegalArgumentException("Invalid NFP budget");
        if (mode == NfpRoutingConfig.Mode.LEGACY && nfpSeconds > 0) {
            System.setProperty(NfpRunMetrics.BENCHMARK_SECONDS_PROPERTY, Double.toString(nfpSeconds));
        }
        long started = System.nanoTime();
        Path nfp;
        try {
            nfp = NfpStitchingRouter.stitchCase(input, output.resolve("nfp"),
                    NfpRoutingConfig.defaults().withModeAndTime(mode, nfpSeconds));
        } catch (NfpRunMetrics.BenchmarkTimeLimitException exhausted) {
            // 旧路线中途停止没有完整组块输出，禁止继续排样或生成伪目标值。
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("route", mode); summary.put("complete", false);
            summary.put("Np", null); summary.put("Nb", null);
            summary.put("stopReason", "nfp_time_limit_reached");
            Files.writeString(output.resolve("result.json"),
                    new GsonBuilder().serializeNulls().setPrettyPrinting().create().toJson(summary));
            Files.writeString(output.resolve("phase.txt"), "NFP_TIMEOUT");
            return;
        } finally {
            System.clearProperty(NfpRunMetrics.BENCHMARK_SECONDS_PROPERTY);
        }
        double measuredNfpSeconds = (System.nanoTime() - started) / 1_000_000_000.0;
        if (packingSeconds > 0) {
            Files.writeString(output.resolve("phase.txt"), "PACKING");
            // 仅此实验进程设置覆盖值，不修改正式入口的默认预算。
            System.setProperty(PackingRuntimeConfig.PACKING_BUDGET_PROPERTY,
                    Long.toString(Math.max(1, Math.round(packingSeconds * 1000))));
            Path packed = NFPToBeamSearchBridge.packCase(nfp, input, output.resolve("material"),
                    output.resolve("packing"), Math.round(measuredNfpSeconds * 1000));
            var report = JsonParser.parseString(Files.readString(RunReportWriter.reportPath(packed))).getAsJsonObject();
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("route", mode); summary.put("nfpSeconds", measuredNfpSeconds);
            summary.put("packingSeconds", report.getAsJsonObject("timingSeconds").get("totalPacking").getAsDouble());
            boolean complete = report.get("complete").getAsBoolean();
            boolean valid = report.getAsJsonObject("verification").get("passed").getAsBoolean();
            summary.put("complete", complete); summary.put("verificationPassed", valid);
            summary.put("packingTimedOut", report.get("timedOut").getAsBoolean());
            // 部分布局的板数不是可行解目标值，明确写 null。
            summary.put("Np", complete && valid ? report.get("priorityBoardCount").getAsInt() : null);
            summary.put("Nb", complete && valid ? report.get("boardCount").getAsInt() : null);
            summary.put("unplaced", report.get("unplacedWorkpieceCount").getAsInt());
            Files.writeString(output.resolve("result.json"),
                    new GsonBuilder().serializeNulls().setPrettyPrinting().create().toJson(summary));
        }
        Files.writeString(output.resolve("phase.txt"), "DONE");
    }
}
