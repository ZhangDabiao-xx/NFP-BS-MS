package org.example.nfp;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** 逐根提交的分层有界搜索；旧路线的全局候选协调、评分和缓存完全独立。 */
public final class LargeScaleNfpStitcher {
    private final NfpRoutingConfig.Settings settings;
    private final NfpRunMetrics metrics;
    private final double boardWidth, boardHeight;
    private final BoundedNfpGeometry geometry;
    private final long startNanos;
    private static final Comparator<Block> NODE_ORDER = Comparator.comparingDouble(Block::lastStitchScore).reversed()
            .thenComparing(Comparator.comparingDouble((Block b) -> b.fillRate).reversed())
            .thenComparingDouble(b -> b.boxArea).thenComparing(b -> b.id);
    private static final Comparator<Block> FINAL_ORDER = Comparator.comparingDouble((Block b) -> b.fillRate).reversed()
            .thenComparing(Comparator.comparingDouble((Block b) ->
                    (b.sourceBoxAreaSum - b.boxArea) / Math.max(1.0, b.sourceBoxAreaSum)).reversed())
            .thenComparingInt(LargeScaleNfpStitcher::smallRectanglesUsed).thenComparing(b -> b.id);

    public LargeScaleNfpStitcher(NfpRoutingConfig.Settings settings, double boardWidth, double boardHeight,
                                 NfpRunMetrics metrics) {
        this.settings = settings; this.metrics = metrics;
        this.boardWidth = boardWidth; this.boardHeight = boardHeight;
        geometry = new BoundedNfpGeometry(settings, metrics); startNanos = System.nanoTime();
    }

    public List<Block> build(List<PolygonItem> items) {
        List<Block> output = new ArrayList<>();
        List<PolygonItem> available = new ArrayList<>();
        for (PolygonItem item : items) {
            if (item.shouldStaySingle()) output.add(Block.fromSingle(item));
            else available.add(item);
        }
        while (!available.isEmpty()) {
            if (totalExpired()) {
                metrics.stopReason = "nfp_time_limit_reached";
                appendSingles(output, available); break;
            }
            PolygonItem root = available.stream().filter(i -> !i.rectangular)
                    .min(Comparator.comparingDouble((PolygonItem i) -> i.fillRate)
                            .thenComparing(Comparator.comparingDouble((PolygonItem i) -> i.area).reversed())
                            .thenComparing(i -> i.id)).orElse(null);
            if (root == null) { appendSingles(output, available); break; }
            long rootStart = System.nanoTime();
            BooleanSupplier stop = () -> totalExpired()
                    || elapsedSeconds(rootStart) >= settings.rootSeconds();
            Block rootBlock = Block.fromSingle(root);
            Block best = rootBlock;
            List<Block> frontier = List.of(rootBlock);
            metrics.rootsProcessed++;
            while (!frontier.isEmpty() && !stop.getAsBoolean()) {
                metrics.peakFrontierNodes = Math.max(metrics.peakFrontierNodes, frontier.size());
                List<Block> next = new ArrayList<>();
                for (Block parent : frontier) {
                    if (stop.getAsBoolean()) break;
                    if (parent.memberCount() >= settings.maxMembers()
                            || parent.fillRate >= PolygonStitcher.TARGET_FILL_RATE - PolygonStitcher.SCORE_EPS) continue;
                    boolean isRoot = parent.memberCount() == 1;
                    int childLimit = isRoot ? settings.width() * settings.width() : settings.width();
                    List<Block> children = new ArrayList<>();
                    for (PolygonItem candidate : shortlist(parent, available,
                            isRoot ? settings.rootItemLimit() : settings.childItemLimit())) {
                        if (stop.getAsBoolean()) break;
                        metrics.pairAttempts++;
                        for (var placement : geometry.candidates(parent, candidate, stop)) {
                            if (parent.validRotationsAfter(candidate, placement.movingRotationDegrees).isEmpty()) continue;
                            // 只为有机会进入有界集合的候选构造重 Block。
                            if (children.size() == childLimit
                                    && placement.combinedScore < children.get(children.size() - 1).lastStitchScore()) continue;
                            Block child = parent.withAdditionalItem(candidate, placement);
                            metrics.blocksConstructed++;
                            if (child.unionComponentCount != 1 || !fits(child)) continue;
                            retain(children, child, childLimit);
                            metrics.peakChildrenRetained = Math.max(metrics.peakChildrenRetained, children.size());
                            // 仅合法终局方案能替换 best；低质量中间块仍允许继续扩展。
                            if (eligibleOutput(child) && FINAL_ORDER.compare(child, best) < 0) best = child;
                        }
                    }
                    for (Block child : children) retain(next, child, settings.width());
                }
                // 父节点不与后继争夺名额，不因浅层单步收益较高而阻塞后续拼接。
                frontier = next;
            }
            if (!totalExpired() && stop.getAsBoolean()) metrics.rootBudgetStops++;
            output.add(best);
            Set<String> consumed = new HashSet<>();
            for (Block.ItemPlacement p : best.placements) consumed.add(p.item.id);
            available.removeIf(i -> consumed.contains(i.id));
        }
        return output;
    }

    private List<PolygonItem> shortlist(Block block, List<PolygonItem> available, int limit) {
        List<PolygonItem> selected = new ArrayList<>();
        Set<String> used = new HashSet<>();
        for (Block.ItemPlacement p : block.placements) used.add(p.item.id);
        Comparator<PolygonItem> order = Comparator.comparingDouble((PolygonItem i) -> cheapRank(block, i)).reversed()
                .thenComparing(i -> i.id);
        for (PolygonItem item : available) {
            if (used.contains(item.id) || !block.canStitchWith(item)) continue;
            selected.add(item); selected.sort(order);
            if (selected.size() > limit) selected.remove(selected.size() - 1);
        }
        return selected;
    }

    /** 仅用于启发式预选，不将 bbox 适配当作精确几何可行性证明。 */
    private static double cheapRank(Block block, PolygonItem item) {
        double unused = Math.max(1, block.boxArea - block.areaSum);
        double fit = 1.0 / (1 + Math.abs(item.area - unused) / unused);
        return fit + (item.smallItem ? 0.15 : 0.0);
    }

    static void retain(List<Block> best, Block block, int limit) {
        String signature = signature(block);
        for (Block old : best) if (signature(old).equals(signature)) return;
        best.add(block); best.sort(NODE_ORDER);
        if (best.size() > limit) best.remove(best.size() - 1);
    }

    private static String signature(Block block) {
        StringBuilder value = new StringBuilder();
        for (Block.ItemPlacement p : block.placements) value.append(p.item.id).append(':')
                .append(p.selectedRelativeRotation).append(':').append(Double.toHexString(p.translation.x))
                .append(':').append(Double.toHexString(p.translation.y)).append(';');
        return value.toString();
    }

    static boolean eligibleOutput(Block block) {
        if (block.memberCount() < 2 || block.fillRate >= 0.90) return true;
        for (int i = 1; i < block.placements.size(); i++) {
            var p = block.placements.get(i);
            if (!p.item.smallItem && !p.candidateCavityInsertion) return false;
        }
        return true;
    }

    private boolean fits(Block block) {
        BBox box = Geometry.polygonBBox(block.combinedCoordinates);
        double w = box.maxX - box.minX, h = box.maxY - box.minY;
        for (int angle : block.rotate) {
            double x = angle % 180 == 0 ? w : h, y = angle % 180 == 0 ? h : w;
            if (x <= boardWidth + 1e-6 && y <= boardHeight + 1e-6) return true;
        }
        return false;
    }

    private static int smallRectanglesUsed(Block block) {
        int count = 0;
        for (int i = 1; i < block.placements.size(); i++) {
            var item = block.placements.get(i).item;
            if (item.smallItem && item.rectangular) count++;
        }
        return count;
    }

    private boolean totalExpired() { return elapsedSeconds(startNanos) >= settings.totalSeconds(); }
    private static double elapsedSeconds(long start) { return (System.nanoTime() - start) / 1_000_000_000.0; }
    private static void appendSingles(List<Block> output, List<PolygonItem> items) {
        for (PolygonItem item : items) output.add(Block.fromSingle(item));
    }
}
