package org.example.nfp;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 从原始 ID、刚体变换和几何重新验证输出，不依赖搜索过程的缓存判断。 */
public final class NfpBlockValidator {
    private NfpBlockValidator() { }

    /** 桥接器会将可旋转标记展开为 0/90，故输出必须已经严格采用此坐标基准。 */
    public static void validateForRectanglePacking(List<PolygonItem> input, List<Block> output,
                                                   double width, double height) {
        validate(input, output, width, height);
        for (Block block : output) {
            if (!block.rotate.equals(List.of(0)) && !block.rotate.equals(List.of(0, 90))) {
                fail("Block directions cannot be represented by rectangle bridge: " + block.id);
            }
        }
    }

    public static void validate(List<PolygonItem> input, List<Block> output, double width, double height) {
        Map<String, PolygonItem> original = new HashMap<>();
        for (PolygonItem item : input) {
            if (original.put(item.id, item) != null || item.area <= 0 || !Double.isFinite(item.area)) {
                throw new IllegalArgumentException("Invalid or duplicate source item: " + item.id);
            }
        }
        Set<String> used = new HashSet<>();
        for (Block block : output) {
            if (block.placements.isEmpty() || block.memberCount() > Block.MAX_MEMBER_COUNT) fail("Invalid block size");
            for (var placement : block.placements) {
                PolygonItem source = original.get(placement.item.id);
                if (source == null || !used.add(source.id)) fail("Missing or duplicated original ID: " + placement.item.id);
                if (source.backFrontPriority != block.backFrontPriority) fail("Mixed priority block: " + block.id);
                List<Point> expected = Geometry.translatePolygon(
                        Geometry.rotatePolygon(source.points, placement.selectedRelativeRotation), placement.translation);
                if (expected.size() != placement.placedPoints.size()) fail("Changed polygon: " + source.id);
                for (int i = 0; i < expected.size(); i++) {
                    Point actual = placement.placedPoints.get(i);
                    if (!Double.isFinite(actual.x) || !Double.isFinite(actual.y)
                            || actual.distance(expected.get(i)) > 1e-5) fail("Invalid rigid transform: " + source.id);
                }
            }
            BBox bbox = Geometry.polygonBBox(block.combinedCoordinates);
            boolean hasPackableOrientation = false;
            for (int angle : block.rotate) {
                if (angle % 90 != 0) fail("Non-orthogonal block orientation");
                for (var placement : block.placements) {
                    if (!original.get(placement.item.id).rotate.contains(
                            PolygonItem.normalizeRotation(placement.selectedRelativeRotation + angle))) {
                        fail("Illegal member orientation: " + placement.item.id);
                    }
                }
                double w = bbox.maxX - bbox.minX, h = bbox.maxY - bbox.minY;
                if (angle % 180 != 0) { double temp = w; w = h; h = temp; }
                hasPackableOrientation |= w <= width + 1e-6 && h <= height + 1e-6;
            }
            if (!hasPackableOrientation) fail("Block exceeds board in every legal orientation: " + block.id);
            for (int i = 0; i < block.placements.size(); i++) {
                for (int j = i + 1; j < block.placements.size(); j++) {
                    if (PolygonStitcher.intersectionArea(block.placements.get(i).placedPoints,
                            block.placements.get(j).placedPoints) > PolygonStitcher.SCORE_EPS) {
                        fail("Overlapping source polygons: " + block.id);
                    }
                }
            }
            if (block.memberCount() > 1 && PolygonStitcher.countOuterUnionComponents(
                    PolygonStitcher.unionBoundaries(block.placedPolygons())) != 1) fail("Disconnected block: " + block.id);
        }
        if (!used.equals(original.keySet())) fail("Output does not cover every original ID exactly once");
    }

    private static void fail(String reason) { throw new IllegalStateException(reason); }
}
