package org.example.nfp;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** 新路线的位置生成器：逐位置处理，既不保留所有采样对象，也不保留所有旋转结果。 */
final class BoundedNfpGeometry {
    private final NfpRoutingConfig.Settings settings;
    private final BoundedNfpCache cache;
    private final NfpRunMetrics metrics;
    private static final Comparator<PolygonStitcher.StitchingCandidate> ORDER = Comparator
            .comparingDouble((PolygonStitcher.StitchingCandidate c) -> c.combinedScore).reversed()
            .thenComparing(Comparator.comparingDouble((PolygonStitcher.StitchingCandidate c) -> c.combinedFillRate).reversed())
            .thenComparingInt(c -> c.movingRotationDegrees)
            .thenComparingDouble(c -> c.translation.x).thenComparingDouble(c -> c.translation.y);

    BoundedNfpGeometry(NfpRoutingConfig.Settings settings, NfpRunMetrics metrics) {
        this.settings = settings; this.metrics = metrics;
        cache = new BoundedNfpCache(settings.cacheEstimatedBytes(), settings.cacheEntries(), metrics);
    }

    List<PolygonStitcher.StitchingCandidate> candidates(Block block, PolygonItem item, BooleanSupplier stop) {
        List<PolygonStitcher.StitchingCandidate> best = new ArrayList<>();
        Set<String> locations = new HashSet<>();
        int sampled = 0;
        List<List<Point>> fixed = block.placedPolygons();
        for (int angle : block.relativeRotationsFor(item)) {
            if (stop.getAsBoolean()) break;
            List<Point> moving = Geometry.rotatePolygon(item.points, angle);
            for (List<Point> member : fixed) {
                if (stop.getAsBoolean()) break;
                for (List<Point> contour : cache.contours(member, moving)) {
                    for (int i = 0; i < contour.size(); i++) {
                        Point a = contour.get(i), b = contour.get((i + 1) % contour.size());
                        for (int part = 0; part < 2; part++) {
                            if (stop.getAsBoolean()) return best;
                            if (sampled >= settings.sampledPositionsPerPair()) {
                                metrics.sampledPairTruncations++; return best;
                            }
                            Point location = part == 0 ? a : new Point((a.x + b.x) / 2, (a.y + b.y) / 2);
                            String signature = angle + ":" + Double.toHexString(location.x) + ":" + Double.toHexString(location.y);
                            if (!locations.add(signature)) continue;
                            sampled++; metrics.sampledPositions++;
                            var candidate = PolygonStitcher.boundedCandidate(fixed, block.areaSum, block.boxArea,
                                    moving, item.area, angle, location, item.smallItem);
                            if (candidate == null) continue;
                            metrics.validPlacements++;
                            best.add(candidate); best.sort(ORDER);
                            if (best.size() > settings.positionsPerPair()) best.remove(best.size() - 1);
                        }
                    }
                }
            }
        }
        return best;
    }
}
