package org.example.nfp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class LargeScaleNfpStitcherTest {
    @TempDir Path temporary;

    @Test void canonicalDirectionsNeverWidenAnyQuarterTurnSubset() {
        for (int mask = 1; mask < 16; mask++) {
            var angles = new java.util.ArrayList<Integer>();
            for (int bit = 0; bit < 4; bit++) if ((mask & (1 << bit)) != 0) angles.add(bit * 90);
            var item = new PolygonItem("angles" + mask, true, new Point(0, 0),
                    rectangle("shape", true, 70, 30, false).points, angles, false);
            Block block = Block.fromSingle(item).canonicalizeForRectanglePacking();
            NfpBlockValidator.validateForRectanglePacking(List.of(item), List.of(block), 100, 100);
            assertTrue(block.rotate.equals(List.of(0)) || block.rotate.equals(List.of(0, 90)));
            for (int angle : block.rotate) {
                assertTrue(angles.contains(PolygonItem.normalizeRotation(
                        block.placements.get(0).selectedRelativeRotation + angle)));
            }
        }
    }

    @Test void compositeCanonicalizationRotatesTranslationsAndRejectsUnrepresentableRawDirections() {
        var root = new PolygonItem("only90", true, new Point(0, 0), corner().points, List.of(90), false);
        var filler = new PolygonItem("fill90", true, new Point(0, 0),
                rectangle("shape", true, 40, 40, true).points, List.of(90), true);
        var items = List.of(root, filler);
        try (var metrics = new NfpRunMetrics("LARGE_SCALE")) {
            var raw = new LargeScaleNfpStitcher(config(5), 100, 100, metrics).build(items);
            assertEquals(1, raw.size());
            assertEquals(2, raw.get(0).memberCount());
            assertThrows(IllegalStateException.class,
                    () -> NfpBlockValidator.validateForRectanglePacking(items, raw, 100, 100));
            var canonical = raw.stream().map(Block::canonicalizeForRectanglePacking).toList();
            NfpBlockValidator.validateForRectanglePacking(items, canonical, 100, 100);
            assertEquals(List.of(0), canonical.get(0).rotate);
            assertEquals(1, canonical.get(0).fillRate, 1e-6);
        }
    }

    @Test void benchmarkDeadlineIsOptInAndNeverSuppliesAnIncompletePackingObjective() {
        System.setProperty(NfpRunMetrics.BENCHMARK_SECONDS_PROPERTY, "0.000000001");
        try (var metrics = new NfpRunMetrics("LEGACY")) {
            assertThrows(NfpRunMetrics.BenchmarkTimeLimitException.class, NfpRunMetrics::primitiveCall);
            assertEquals(0, metrics.primitiveNfpCalls);
        } finally {
            System.clearProperty(NfpRunMetrics.BENCHMARK_SECONDS_PROPERTY);
        }
        try (var metrics = new NfpRunMetrics("LEGACY")) {
            assertDoesNotThrow(NfpRunMetrics::primitiveCall);
            assertEquals(1, metrics.primitiveNfpCalls);
        }
    }

    @Test void routingBoundaryAndExplicitModesAreIndependent() {
        var config = NfpRoutingConfig.defaults();
        assertEquals(NfpRoutingConfig.Mode.LEGACY, NfpStitchingRouter.selectMode(config, 95));
        assertEquals(NfpRoutingConfig.Mode.LARGE_SCALE, NfpStitchingRouter.selectMode(config, 96));
        assertEquals(NfpRoutingConfig.Mode.LEGACY,
                NfpStitchingRouter.selectMode(config.withModeAndTime(NfpRoutingConfig.Mode.LEGACY, 0), 1000));
    }

    @Test void boundedRouteActuallyCombinesComplementaryShapesAndPreservesAllMembers() {
        List<PolygonItem> items = List.of(corner(), rectangle("filler", true, 40, 40, true));
        try (var metrics = new NfpRunMetrics("LARGE_SCALE")) {
            var blocks = new LargeScaleNfpStitcher(config(5), 100, 100, metrics).build(items);
            NfpBlockValidator.validate(items, blocks, 100, 100);
            assertEquals(1, blocks.size());
            assertEquals(2, blocks.get(0).memberCount());
            assertEquals(1, blocks.get(0).fillRate, 1e-6);
            assertTrue(metrics.peakFrontierNodes <= 4);
            assertTrue(metrics.peakChildrenRetained <= 16);
            assertTrue(metrics.peakCacheEstimatedBytes <= config(5).cacheEstimatedBytes());
        }
    }

    @Test void zeroBudgetFallsBackToAllSinglesWithValidCoverageAndDirections() {
        var items = List.of(corner(), rectangle("other", false, 30, 20, true));
        try (var metrics = new NfpRunMetrics("LARGE_SCALE")) {
            var blocks = new LargeScaleNfpStitcher(config(0), 100, 100, metrics).build(items);
            NfpBlockValidator.validate(items, blocks, 100, 100);
            assertEquals(2, blocks.size());
            assertEquals("nfp_time_limit_reached", metrics.stopReason);
            assertEquals(0, metrics.pairAttempts);
        }
    }

    @Test void primitiveCacheRestoresTranslationAndHonorsBothCapacityBounds() {
        try (var metrics = new NfpRunMetrics("LARGE_SCALE")) {
            var cache = new BoundedNfpCache(100_000, 1, metrics);
            var a = rectangle("a", true, 60, 40, false).points;
            var b = rectangle("b", true, 20, 10, false).points;
            var first = cache.contours(a, b);
            Point offset = new Point(13, 27);
            var moved = cache.contours(Geometry.translatePolygon(a, offset), b);
            assertEquals(1, metrics.cacheHits);
            assertEquals(first.size(), moved.size());
            for (int i = 0; i < first.get(0).size(); i++) {
                assertEquals(0, first.get(0).get(i).add(offset).distance(moved.get(0).get(i)), 1e-6);
            }
            cache.contours(a, rectangle("c", true, 21, 10, false).points);
            assertEquals(1, metrics.peakCacheEntries);
            assertTrue(metrics.cacheEvictions > 0);
            assertTrue(metrics.peakCacheEstimatedBytes <= 100_000);
            var noCache = new BoundedNfpCache(0, 0, metrics);
            long misses = metrics.cacheMisses;
            noCache.contours(a, b); noCache.contours(a, b);
            assertEquals(misses + 2, metrics.cacheMisses);
        }
    }

    @Test void validatorRejectsMissingDuplicatedChangedAndIllegallyRotatedMembers() {
        var source = rectangle("id", true, 40, 20, false);
        var block = Block.fromSingle(source);
        assertThrows(IllegalStateException.class, () -> NfpBlockValidator.validate(List.of(source), List.of(), 100, 100));
        assertThrows(IllegalStateException.class, () -> NfpBlockValidator.validate(List.of(source), List.of(block, block), 100, 100));
        var changed = rectangle("id", true, 30, 20, false);
        assertThrows(IllegalStateException.class,
                () -> NfpBlockValidator.validate(List.of(source), List.of(Block.fromSingle(changed)), 100, 100));
        var turned = new PolygonItem("id", true, new Point(0, 0), source.points, List.of(180), false);
        assertThrows(IllegalStateException.class,
                () -> NfpBlockValidator.validate(List.of(source), List.of(Block.fromSingle(turned)), 100, 100));
    }

    @Test void forcedLegacyWritesByteIdenticalBlocksAndAutoUsesTheNewRouteAboveThreshold() throws Exception {
        Path input = temporary.resolve("case.json");
        Files.writeString(input, """
                {"items":[{"id":"a","BackFrontPriority":true,"centPt":[20,10],
                  "points":[[0,0],[40,0],[40,20],[0,20]],"rotate":[0,90],"smallItem":false}],
                  "plates":[{"width":100,"height":100}]}
                """);
        Path legacy = BatchBlockStitcher.stitchCase(input, temporary.resolve("direct"));
        Path forced = NfpStitchingRouter.stitchCase(input, temporary.resolve("forced"),
                config(5).withModeAndTime(NfpRoutingConfig.Mode.LEGACY, 5));
        assertArrayEquals(Files.readAllBytes(legacy), Files.readAllBytes(forced));
        Path large = NfpStitchingRouter.stitchCase(input, temporary.resolve("large"), config(5));
        assertTrue(Files.isRegularFile(large));
        assertTrue(Files.readString(large.resolveSibling("case.nfp-report.json")).contains("\"coverageAndGeometryValidated\": true"));
    }

    private static NfpRoutingConfig.Settings config(double seconds) {
        return NfpRoutingConfig.defaults().withModeAndTime(NfpRoutingConfig.Mode.LARGE_SCALE, seconds);
    }

    private static PolygonItem corner() {
        return new PolygonItem("root", true, new Point(40, 40), List.of(new Point(0, 0), new Point(80, 0),
                new Point(80, 80), new Point(40, 80), new Point(40, 40), new Point(0, 40)),
                List.of(0, 90, 180, 270), false);
    }

    private static PolygonItem rectangle(String id, boolean priority, int w, int h, boolean small) {
        return new PolygonItem(id, priority, new Point(w / 2.0, h / 2.0),
                List.of(new Point(0, 0), new Point(w, 0), new Point(w, h), new Point(0, h)), List.of(0, 90), small);
    }
}
