package org.example.nfp;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.StringJoiner;

public class Block {

    public static final int MAX_MEMBER_COUNT = 20;

    public final String id;
    public final boolean backFrontPriority;
    public final List<Integer> rotate;
    public final List<ItemPlacement> placements;
    public final List<Point> combinedCoordinates;
    // 保存并集返回的全部路径，避免不连通工件或孔洞被压缩成一个错误的单轮廓。
    public final List<List<Point>> unionContours;
    // 外部连通分量数量。真正用于继续 NFP 拼接的 Block 必须只有一个外部连通分量。
    public final int unionComponentCount;
    public final List<Point> outline;
    public final double areaSum;
    public final double sourceBoxAreaSum;
    public final double boxArea;
    // 组合块填充率 = 块内工件实际面积之和 / 组合块外接矩形面积。
    // 该指标仍用于 98% 终止条件和最终块质量判断；单步 NFP 候选排序改用综合 Score。
    public final double fillRate;
    // score2 即原始 Sbox，继续用于结果输出和外边界候选的紧凑性判断，帮助排除会摊大 Block 的拼接。
    public final double score2;

    private Block(List<ItemPlacement> placements, List<Integer> rotate) {
        List<ItemPlacement> normalizedPlacements = normalizePlacements(placements);
        this.placements = Collections.unmodifiableList(normalizedPlacements);
        this.rotate = PolygonItem.normalizeRotations(rotate);
        this.id = joinIds(normalizedPlacements);
        this.backFrontPriority = normalizedPlacements.get(0).item.backFrontPriority;
        this.combinedCoordinates = Collections.unmodifiableList(buildCombinedCoordinates(normalizedPlacements));
        List<List<Point>> calculatedUnionContours = PolygonStitcher.unionBoundaries(
                normalizedPlacmentsAsPolygons(normalizedPlacements));
        this.unionContours = Collections.unmodifiableList(copyPolygonList(calculatedUnionContours));
        this.unionComponentCount = PolygonStitcher.countOuterUnionComponents(calculatedUnionContours);
        this.outline = Collections.unmodifiableList(buildOutline(calculatedUnionContours, combinedCoordinates));
        this.areaSum = sumArea(normalizedPlacements);
        this.sourceBoxAreaSum = sumSourceBoxArea(normalizedPlacements);
        this.boxArea = PolygonStitcher.boundingBoxArea(combinedCoordinates);
        this.fillRate = calculateFillRate(areaSum, boxArea);
        this.score2 = sourceBoxAreaSum - boxArea;
    }

    public static Block fromSingle(PolygonItem item) {
        List<ItemPlacement> placements = new ArrayList<>();
        placements.add(ItemPlacement.fromItem(item));
        return new Block(placements, item.rotate);
    }

    /**
     * 新路线输出专用：矩形桥接器只能表达基准方向和额外 90 度。
     * 整体旋转到原来允许的基准方向，再保留可准确表达的方向；不扩张原方向集。
     * 旧路线不会调用该方法，原有组块及写出顺序均保持不变。
     */
    Block canonicalizeForRectanglePacking() {
        int base = rotate.get(0);
        boolean allowQuarterTurn = false;
        for (int angle : rotate) {
            if (rotate.contains(PolygonItem.normalizeRotation(angle + 90))) {
                base = angle;
                allowQuarterTurn = true;
                break;
            }
        }
        List<Integer> canonicalRotations = allowQuarterTurn ? List.of(0, 90) : List.of(0);
        if (base == 0 && rotate.equals(canonicalRotations)) return this;
        List<ItemPlacement> transformed = new ArrayList<>(placements.size());
        for (ItemPlacement placement : placements) {
            transformed.add(placement.rotated(base));
        }
        return new Block(transformed, canonicalRotations);
    }

    public Block withAdditionalItem(PolygonItem item, PolygonStitcher.StitchingCandidate candidate) {
        List<Integer> nextRotations = validRotationsAfter(item, candidate.movingRotationDegrees);
        List<ItemPlacement> nextPlacements = new ArrayList<>(placements);
        nextPlacements.add(ItemPlacement.fromCandidate(item, candidate));
        return new Block(nextPlacements, nextRotations);
    }

    public boolean canStitchWith(PolygonItem item) {
        // 拼接前的硬约束：
        // 1) 复合块成员数不能超过上限；
        // 2) BackFrontPriority 必须一致；
        // 3) 两者可接受的旋转集合必须至少存在一个交集。
        // 这里先拦住不合法候选，再交给几何求解器处理具体位置。
        return placements.size() < MAX_MEMBER_COUNT
                && backFrontPriority == item.backFrontPriority
                && !relativeRotationsFor(item).isEmpty();
    }

    public List<Integer> validRotationsAfter(PolygonItem item, int relativeRotation) {
        // 该方法用于校验：在已经选定"相对旋转"后，当前复合块保留的旋转集合里，
        // 是否还能找到与新物品自有允许旋转相匹配的方案。
        Set<Integer> itemRotationSet = new LinkedHashSet<>(item.rotate);
        List<Integer> result = new ArrayList<>();
        for (Integer blockRotation : rotate) {
            int itemRotation = PolygonItem.normalizeRotation(blockRotation + relativeRotation);
            if (itemRotationSet.contains(itemRotation)) {
                result.add(blockRotation);
            }
        }
        return normalizeRotationIntersection(result);
    }

    public List<Integer> relativeRotationsFor(PolygonItem item) {
        // 相对旋转集合表示"当前块旋转多少度时，新物品旋转多少度能对上"。
        // 后续 NFP 搜索只需要处理这些候选角度，不必遍历全部 0~359 度。
        Set<Integer> relativeRotations = new LinkedHashSet<>();
        for (Integer blockRotation : rotate) {
            for (Integer itemRotation : item.rotate) {
                relativeRotations.add(PolygonItem.normalizeRotation(itemRotation - blockRotation));
            }
        }
        List<Integer> result = new ArrayList<>(relativeRotations);
        Collections.sort(result);
        return normalizeRotationIntersection(result);
    }

    public boolean hasPositiveOverlapWith(List<Point> polygon) {
        for (ItemPlacement placement : placements) {
            // 先用 bbox 排除完全分离的零件，减少每个候选对已有成员逐一执行 Area 相交。
            if (PolygonStitcher.mayHavePositiveBBoxOverlap(placement.placedPoints, polygon)
                    && PolygonStitcher.intersectionArea(placement.placedPoints, polygon)
                    > PolygonStitcher.SCORE_EPS) {
                return true;
            }
        }
        return false;
    }

    public int memberCount() {
        return placements.size();
    }

    /**
     * 返回最后一次工件拼接使用的综合评分。
     *
     * 根节点 Beam 的同一层状态通常代表相同拼接深度，因此可以使用最后一步的
     * A-B Score 作为该层的第一排序指标。单件 Block 没有拼接评分，返回 0。
     */
    public double lastStitchScore() {
        if (placements.size() < 2) {
            return 0.0;
        }
        return placements.get(placements.size() - 1).candidateCombinedScore;
    }

    /**
     * 返回最近一次 NFP 拼接的归一化 Sbox。
     *
     * @return {@code Sbox / (A 外接框面积 + B 外接框面积)}；单件 Block 返回 0。
     */
    public double lastNormalizedSBox() {
        if (placements.size() < 2) {
            return 0.0;
        }
        return placements.get(placements.size() - 1).candidateNormalizedSBox;
    }

    /**
     * 返回最近一次 NFP 拼接的原始 Sbox 面积节省量。
     *
     * @return {@code A 外接框面积 + B 外接框面积 - AB 外接框面积}；单件 Block 返回 0。
     */
    public double lastSBox() {
        if (placements.size() < 2) {
            return 0.0;
        }
        return placements.get(placements.size() - 1).candidateScore2;
    }

    /**
     * 返回最近一次 NFP 拼接的 Sarea，即该次拼接带来的填充率增量。
     *
     * @return 最近一步的 Sarea；单件 Block 返回 0。
     */
    public double lastSArea() {
        if (placements.size() < 2) {
            return 0.0;
        }
        return placements.get(placements.size() - 1).candidateSArea;
    }

    /**
     * 按给定权重重新计算最近一次 NFP 拼接的综合评分。
     *
     * @param sBoxWeight 归一化 Sbox 的权重。
     * @param sAreaWeight Sarea 的权重。
     * @return {@code sBoxWeight * normalizedSBox + sAreaWeight * Sarea}；单件 Block 返回 0。
     */
    public double lastWeightedStitchScore(double sBoxWeight, double sAreaWeight) {
        return sBoxWeight * lastNormalizedSBox() + sAreaWeight * lastSArea();
    }

    /**
     * 返回 Block 中全部已放置工件的实际轮廓，所有轮廓处于 Block 的统一坐标系。
     *
     * 用途：复合 Block 继续做 NFP 拼接时，求解器必须看到每个成员，才能保留成员之间
     * 形成的内部凹槽/空洞；仅使用 outline 会把这些可利用空间错误地填成实体。
     */
    public List<List<Point>> placedPolygons() {
        List<List<Point>> polygons = new ArrayList<>(placements.size());
        for (ItemPlacement placement : placements) {
            polygons.add(placement.placedPoints);
        }
        return Collections.unmodifiableList(polygons);
    }

    public static List<Integer> intersectRotations(List<Integer> first, List<Integer> second) {
        Set<Integer> secondSet = new LinkedHashSet<>(second);
        List<Integer> result = new ArrayList<>();
        for (Integer rotation : first) {
            if (secondSet.contains(rotation)) {
                result.add(rotation);
            }
        }
        return normalizeRotationIntersection(result);
    }

    private static List<Integer> normalizeRotationIntersection(List<Integer> rotations) {
        if (rotations.isEmpty()) {
            return Collections.emptyList();
        }
        return PolygonItem.normalizeRotations(rotations);
    }

    private static List<ItemPlacement> normalizePlacements(List<ItemPlacement> placements) {
        BBox box = placementBBox(placements);
        Point offset = new Point(-box.minX, -box.minY);
        List<ItemPlacement> normalized = new ArrayList<>(placements.size());
        for (ItemPlacement placement : placements) {
            normalized.add(placement.translated(offset));
        }
        return normalized;
    }

    private static BBox placementBBox(List<ItemPlacement> placements) {
        List<Point> allPoints = new ArrayList<>();
        for (ItemPlacement placement : placements) {
            allPoints.addAll(placement.placedPoints);
        }
        return Geometry.polygonBBox(allPoints);
    }

    private static List<Point> buildCombinedCoordinates(List<ItemPlacement> placements) {
        List<Point> combined = new ArrayList<>();
        for (ItemPlacement placement : placements) {
            combined.addAll(copyPolygon(placement.placedPoints));
        }
        return combined;
    }

    private static List<List<Point>> normalizedPlacmentsAsPolygons(List<ItemPlacement> placements) {
        List<List<Point>> polygons = new ArrayList<>(placements.size());
        for (ItemPlacement placement : placements) {
            polygons.add(placement.placedPoints);
        }
        return polygons;
    }

    private static List<Point> buildOutline(List<List<Point>> unionContours,
                                            List<Point> combinedCoordinates) {
        List<List<Point>> outerContours = PolygonStitcher.outerUnionBoundaries(unionContours);
        if (!outerContours.isEmpty()) {
            List<Point> largestContour = outerContours.get(0);
            double largestArea = Geometry.polygonAreaAbs(largestContour);
            for (int i = 1; i < outerContours.size(); i++) {
                List<Point> contour = outerContours.get(i);
                double contourArea = Geometry.polygonAreaAbs(contour);
                if (contourArea > largestArea) {
                    largestContour = contour;
                    largestArea = contourArea;
                }
            }
            return copyPolygon(largestContour);
        }
        return Geometry.convexHull(combinedCoordinates);
    }

    private static double sumArea(List<ItemPlacement> placements) {
        double area = 0;
        for (ItemPlacement placement : placements) {
            area += placement.item.area;
        }
        return area;
    }

    private static double sumSourceBoxArea(List<ItemPlacement> placements) {
        double sum = 0;
        for (ItemPlacement placement : placements) {
            List<Point> rotatedPoints = placement.item.rotatedPoints(placement.selectedRelativeRotation);
            sum += PolygonStitcher.boundingBoxArea(rotatedPoints);
        }
        return sum;
    }

    private static double calculateFillRate(double area, double boxArea) {
        if (boxArea <= Geometry.EPS) {
            return 0.0;
        }
        return Math.max(0.0, Math.min(1.0, area / boxArea));
    }

    private static String joinIds(List<ItemPlacement> placements) {
        StringJoiner joiner = new StringJoiner("+");
        for (ItemPlacement placement : placements) {
            joiner.add(placement.item.id);
        }
        return joiner.toString();
    }

    private static List<Point> copyPolygon(List<Point> polygon) {
        List<Point> copy = new ArrayList<>(polygon.size());
        for (Point point : polygon) {
            copy.add(new Point(point.x, point.y));
        }
        return copy;
    }

    private static List<List<Point>> copyPolygonList(List<List<Point>> polygons) {
        List<List<Point>> copy = new ArrayList<>(polygons.size());
        for (List<Point> polygon : polygons) {
            copy.add(Collections.unmodifiableList(copyPolygon(polygon)));
        }
        return copy;
    }

    public static final class ItemPlacement {
        public final PolygonItem item;
        public final int selectedRelativeRotation;
        public final Point translation;
        public final List<Point> placedPoints;
        // 保存最终采用的 NFP 来源和 score2，便于追踪每个子物品进入组合块时的面积收益。
        public final String sourceType;
        public final double candidateScore2;
        // 保存无量纲的 Sbox，供不同 Sbox/Sarea 权重的综合评分公平比较。
        public final double candidateNormalizedSBox;
        // 保存本次拼接的 Sarea，便于复核填充率提升量是否参与综合评分。
        public final double candidateSArea;
        // 保存本次拼接的综合 Score，供根级 Beam 延续 NFP 候选排序结果。
        public final double candidateCombinedScore;
        // 记录候选的接触质量，便于结果文件和可视化定位低质量拼接。
        public final double candidateContactLength;
        public final double candidateMinBoundaryDistance;
        public final double candidateCombinedFillRate;
        // 记录该工件是否被放入主块外接框内部，用于全局分配阶段识别关键凹腔候选。
        public final boolean candidateCavityInsertion;

        private ItemPlacement(PolygonItem item,
                              int selectedRelativeRotation,
                              Point translation,
                              List<Point> placedPoints,
                              String sourceType,
                              double candidateScore2,
                              double candidateNormalizedSBox,
                              double candidateSArea,
                              double candidateCombinedScore,
                              double candidateContactLength,
                              double candidateMinBoundaryDistance,
                              double candidateCombinedFillRate,
                              boolean candidateCavityInsertion) {
            this.item = item;
            this.selectedRelativeRotation = PolygonItem.normalizeRotation(selectedRelativeRotation);
            this.translation = new Point(translation.x, translation.y);
            this.placedPoints = Collections.unmodifiableList(copyPolygon(placedPoints));
            this.sourceType = sourceType;
            this.candidateScore2 = candidateScore2;
            this.candidateNormalizedSBox = candidateNormalizedSBox;
            this.candidateSArea = candidateSArea;
            this.candidateCombinedScore = candidateCombinedScore;
            this.candidateContactLength = candidateContactLength;
            this.candidateMinBoundaryDistance = candidateMinBoundaryDistance;
            this.candidateCombinedFillRate = candidateCombinedFillRate;
            this.candidateCavityInsertion = candidateCavityInsertion;
        }

        private static ItemPlacement fromItem(PolygonItem item) {
            return new ItemPlacement(item, 0, new Point(0, 0), item.points,
                    // 单件工件没有 NFP 拼接评分，新增的 Sarea 和综合 Score 等字段均使用 0。
                    "SINGLE", 0, 0, 0, 0, 0, 0, item.fillRate, false);
        }

        private static ItemPlacement fromCandidate(PolygonItem item, PolygonStitcher.StitchingCandidate candidate) {
            return new ItemPlacement(item, candidate.movingRotationDegrees, candidate.translation, candidate.translatedPolygonB,
                    candidate.sourceType, candidate.sBox, candidate.normalizedSBox, candidate.sArea, candidate.combinedScore,
                    candidate.contactLength,
                    candidate.minBoundaryDistance, candidate.combinedFillRate,
                    candidate.cavityInsertion);
        }

        private ItemPlacement translated(Point offset) {
            return new ItemPlacement(item,
                    selectedRelativeRotation,
                    translation.add(offset),
                    Geometry.translatePolygon(placedPoints, offset),
                    sourceType,
                    candidateScore2,
                    candidateNormalizedSBox,
                    candidateSArea,
                    candidateCombinedScore,
                    candidateContactLength,
                    candidateMinBoundaryDistance,
                    candidateCombinedFillRate,
                    candidateCavityInsertion);
        }

        /** 刚体旋转同时作用于原点相对角和位移向量，之后由 Block 统一平移归一化。 */
        private ItemPlacement rotated(int angle) {
            Point rotatedTranslation = Geometry.rotatePolygon(List.of(translation), angle).get(0);
            return new ItemPlacement(item, selectedRelativeRotation + angle, rotatedTranslation,
                    Geometry.rotatePolygon(placedPoints, angle), sourceType, candidateScore2,
                    candidateNormalizedSBox, candidateSArea, candidateCombinedScore,
                    candidateContactLength, candidateMinBoundaryDistance, candidateCombinedFillRate,
                    candidateCavityInsertion);
        }
    }
}
