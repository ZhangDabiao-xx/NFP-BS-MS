package org.example.nfp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 新路线专用基础 NFP LRU；存局部轮廓，不保留复合块、搜索节点或全部放置候选。 */
final class BoundedNfpCache {
    private record Entry(List<List<Point>> contours, long estimatedBytes) { }
    private final Map<String, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
    private final long byteLimit;
    private final int entryLimit;
    private long estimatedBytes;
    private final NfpRunMetrics metrics;

    BoundedNfpCache(long byteLimit, int entryLimit, NfpRunMetrics metrics) {
        this.byteLimit = byteLimit; this.entryLimit = entryLimit; this.metrics = metrics;
    }

    /** 轮廓平移到局部原点后缓存；命中时恢复固定成员的位置。键保留精确浮点值。 */
    List<List<Point>> contours(List<Point> fixed, List<Point> moving) {
        BBox box = Geometry.polygonBBox(fixed);
        Point origin = new Point(box.minX, box.minY);
        List<Point> a = Geometry.translatePolygon(fixed, origin.negate());
        List<Point> b = Geometry.translatePolygon(moving, moving.get(0).negate());
        String key = signature(a) + '|' + signature(b);
        Entry entry = entries.get(key);
        if (entry == null) {
            metrics.cacheMisses++; NfpRunMetrics.primitiveCall();
            NFPResult result = NFPComputer.computeNFP(a, b, true, false);
            List<List<Point>> local = new ArrayList<>();
            if (result.success) {
                if (result.outerNFP.size() >= 3) local.add(List.copyOf(result.outerNFP));
                for (List<Point> hole : result.holes) if (hole.size() >= 3) local.add(List.copyOf(hole));
            }
            long points = local.stream().mapToLong(List::size).sum();
            // 保守的容量估计，不冒充 JVM 实测 retained size；同时有条目数硬上限。
            long weight = 512L + 2L * key.length() + 128L * points + 64L * local.size();
            entry = new Entry(List.copyOf(local), weight);
            if (entryLimit > 0 && weight <= byteLimit) {
                while (!entries.isEmpty() && (entries.size() >= entryLimit || estimatedBytes + weight > byteLimit)) {
                    String oldest = entries.keySet().iterator().next();
                    estimatedBytes -= entries.remove(oldest).estimatedBytes(); metrics.cacheEvictions++;
                }
                entries.put(key, entry); estimatedBytes += weight;
                metrics.peakCacheEntries = Math.max(metrics.peakCacheEntries, entries.size());
                metrics.peakCacheEstimatedBytes = Math.max(metrics.peakCacheEstimatedBytes, estimatedBytes);
            }
        } else metrics.cacheHits++;
        List<List<Point>> restored = new ArrayList<>(entry.contours().size());
        for (List<Point> contour : entry.contours()) restored.add(Geometry.translatePolygon(contour, origin));
        return restored;
    }

    private static String signature(List<Point> polygon) {
        StringBuilder out = new StringBuilder();
        for (Point point : polygon) out.append(Double.toHexString(point.x)).append(',')
                .append(Double.toHexString(point.y)).append(';');
        return out.toString();
    }
}
