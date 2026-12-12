package dev.kizuna.meridian.roads.plan;

import java.util.ArrayList;
import java.util.List;

/** 连法：相对邻域图（RNG），只连不超过上限的两点，别连成蜘蛛网。 */
public final class Network {
    private Network() { }

    /**
     * 相对邻域图：i、j 相连，当且仅当没有第三点 k 比 i、j 彼此更近两头（max(d(i,k), d(j,k)) &lt; d(i,j)），
     * 且 d(i,j) 不超过 maxDistance。返回 [i, j]，i &lt; j。
     */
    public static List<int[]> relativeNeighbourhood(List<int[]> points, double maxDistance) {
        List<int[]> edges = new ArrayList<>();
        for (int i = 0; i < points.size(); i++) {
            for (int j = i + 1; j < points.size(); j++) {
                double d = distance(points.get(i), points.get(j));
                if (d > maxDistance) {
                    continue;
                }
                boolean witnessed = false;
                for (int k = 0; k < points.size() && !witnessed; k++) {
                    if (k != i && k != j) {
                        witnessed = Math.max(distance(points.get(i), points.get(k)), distance(points.get(j), points.get(k))) < d;
                    }
                }
                if (!witnessed) {
                    edges.add(new int[] {i, j});
                }
            }
        }
        return edges;
    }

    public static double distance(int[] a, int[] b) {
        return Math.hypot(a[0] - b[0], a[1] - b[1]);
    }
}
