package org.example.nfp;

import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/** 只在混排基准入口分流；原 BatchBlockStitcher 和停用 Agent 直接调用方式保持不变。 */
public final class NfpStitchingRouter {
    private NfpStitchingRouter() { }

    public static NfpRoutingConfig.Mode selectMode(NfpRoutingConfig.Settings settings, int irregularCount) {
        if (settings.mode() != NfpRoutingConfig.Mode.AUTO) return settings.mode();
        return irregularCount > settings.threshold() ? NfpRoutingConfig.Mode.LARGE_SCALE : NfpRoutingConfig.Mode.LEGACY;
    }

    public static Path stitchCase(Path input, Path output) throws IOException {
        return stitchCase(input, output, NfpRoutingConfig.defaults());
    }

    public static Path stitchCase(Path input, Path output, NfpRoutingConfig.Settings settings) throws IOException {
        List<PolygonItem> items = BatchBlockStitcher.readItems(input);
        int irregular = (int) items.stream().filter(i -> !i.rectangular).count();
        NfpRoutingConfig.Mode mode = selectMode(settings, irregular);
        String name = input.getFileName().toString().replaceFirst("(?i)\\.json$", "");
        Files.createDirectories(output);
        NfpRunMetrics metrics = new NfpRunMetrics(mode.name());
        System.out.printf(Locale.ROOT, "NFP route=%s, geometric irregular=%d, threshold=%d%n",
                mode, irregular, settings.threshold());
        try {
            if (mode == NfpRoutingConfig.Mode.LEGACY) {
                // 强制旧路线调用原方法，不重排输入、不改变宽度、不启用新缓存/新停止条件。
                return BatchBlockStitcher.stitchCase(input, output);
            }
            for (PolygonItem item : items) for (int angle : item.rotate) {
                if (angle % 90 != 0) throw new IllegalArgumentException("Large-scale route requires quarter-turn orientations.");
            }
            double[] board = boardSize(input);
            List<Block> blocks = new LargeScaleNfpStitcher(settings, board[0], board[1], metrics).build(items);
            // 限定在新路线，修正合法方向与旧桥接器 0/90 表达之间的差异。
            blocks = blocks.stream().map(Block::canonicalizeForRectanglePacking).toList();
            NfpBlockValidator.validateForRectanglePacking(items, blocks, board[0], board[1]);
            metrics.coverageAndGeometryValidated = true;
            metrics.rectangleBridgeDirectionsValidated = true;
            Path result = output.resolve(name + ".txt");
            BatchBlockStitcher.writeBlocks(result, blocks);
            return result;
        } catch (IOException | RuntimeException failure) {
            metrics.stopReason = failure instanceof NfpRunMetrics.BenchmarkTimeLimitException
                    ? "nfp_time_limit_reached" : "failed:" + failure.getClass().getSimpleName();
            throw failure;
        } finally {
            metrics.close();
            metrics.write(output.resolve(name + ".nfp-report.json"), settings, irregular);
            System.out.printf(Locale.ROOT, "NFP elapsed=%.3fs, sampled peak heap=%.2fMiB, cache peak entries=%d%n",
                    metrics.elapsedSeconds, ((Number) metrics.values().get("sampledPeakHeapBytes")).doubleValue() / 1048576.0,
                    metrics.peakCacheEntries);
        }
    }

    static double[] boardSize(Path input) throws IOException {
        var root = JsonParser.parseString(Files.readString(input)).getAsJsonObject();
        if (!root.has("plates") || root.getAsJsonArray("plates").isEmpty()) return new double[]{2440, 1220};
        var plate = root.getAsJsonArray("plates").get(0).getAsJsonObject();
        double width = plate.get("width").getAsDouble(), height = plate.get("height").getAsDouble();
        if (!Double.isFinite(width) || !Double.isFinite(height) || width <= 0 || height <= 0) {
            throw new IllegalArgumentException("Invalid board dimensions.");
        }
        return new double[]{width, height};
    }
}
