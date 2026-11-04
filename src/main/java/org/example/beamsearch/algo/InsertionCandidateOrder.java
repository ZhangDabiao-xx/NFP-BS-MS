package org.example.beamsearch.algo;

import org.example.beamsearch.common.Box;
import org.example.beamsearch.common.Instance;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** 插入阶段一次性生成轻量类型顺序，避免为每次选择构造带稠密计数数组的 GeneralBlock。 */
final class InsertionCandidateOrder {
    private record Direction(int type, int length, long area, double score, double oldScore, int sequence) { }

    private InsertionCandidateOrder() { }

    static int[] build(Instance instance, boolean[] allowed) {
        List<Direction> directions = new ArrayList<>();
        for (int type = 0; type < instance.boxes.length; type++) {
            Box box = instance.boxes[type];
            if (box.count <= 0 || (allowed != null && (type >= allowed.length || !allowed[type]))) continue;
            for (int orientation = 0; orientation < box.variation.length; orientation++) {
                int[] size = box.variation[orientation];
                int length = size[1], width = size[0];
                if (length > instance.length || width > instance.width || length <= 0 || width <= 0) continue;
                boolean duplicate = false;
                for (int before = 0; before < orientation; before++) {
                    int[] previous = box.variation[before];
                    duplicate |= previous[1] == length && previous[0] == width;
                }
                if (duplicate) continue;
                long area = (long) length * width;
                double x = (double) length / instance.length, y = (double) width / instance.width;
                directions.add(new Direction(type, length, area, area * (1 + x * x + y * y),
                        box.scoreVolume, directions.size()));
            }
        }
        // 等价于原先的两次稳定排序：插入评分、面积、原块评分、长度、生成顺序。
        directions.sort(Comparator.comparingDouble(Direction::score).reversed()
                .thenComparing(Comparator.comparingLong(Direction::area).reversed())
                .thenComparing(Comparator.comparingDouble(Direction::oldScore).reversed())
                .thenComparing(Comparator.comparingInt(Direction::length).reversed())
                .thenComparingInt(Direction::sequence));
        boolean[] seen = new boolean[instance.boxes.length];
        int[] types = new int[instance.boxes.length];
        int count = 0;
        for (Direction direction : directions) {
            if (!seen[direction.type()]) {
                seen[direction.type()] = true;
                types[count++] = direction.type();
            }
        }
        return java.util.Arrays.copyOf(types, count);
    }
}
