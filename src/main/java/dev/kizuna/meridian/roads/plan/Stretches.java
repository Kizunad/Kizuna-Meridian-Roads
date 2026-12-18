package dev.kizuna.meridian.roads.plan;

import java.util.List;
import java.util.function.IntPredicate;

/** 在一条路的折线上找离某处最近的点，并截出它前后走得通的一段。只做计算。 */
public final class Stretches {
    private Stretches() { }

    /** 折线上一段：从第几个点到第几个点（两头都算）。 */
    public record Span(int from, int to) { }

    /** 离 (x, z) 最近、又走得通的那个点；半径内没有为 -1。一样近取靠起点的。 */
    public static int closest(List<int[]> points, double x, double z, double radius, IntPredicate usable) {
        int found = -1;
        double best = radius;
        for (int i = 0; i < points.size(); i++) {
            double distance = Math.hypot(points.get(i)[0] + 0.5 - x, points.get(i)[1] + 0.5 - z);
            boolean nearer = found < 0 ? distance <= best : distance < best;
            if (nearer && usable.test(i)) {
                found = i;
                best = distance;
            }
        }
        return found;
    }

    /** 从 at 往两头各沿路走至多 reach 格，碰到走不通的点就停在它前一点。at 本身要走得通。 */
    public static Span around(List<int[]> points, int at, double reach, IntPredicate usable) {
        return new Span(walk(points, at, -1, reach, usable), walk(points, at, 1, reach, usable));
    }

    private static int walk(List<int[]> points, int at, int step, double reach, IntPredicate usable) {
        double walked = 0;
        int here = at;
        for (int next = at + step; next >= 0 && next < points.size() && usable.test(next); next += step) {
            walked += Math.hypot(points.get(next)[0] - points.get(here)[0], points.get(next)[1] - points.get(here)[1]);
            if (walked > reach) {
                break;
            }
            here = next;
        }
        return here;
    }

    /** 每个点沿路离起点多远（格）。 */
    public static double[] along(List<int[]> points) {
        double[] along = new double[points.size()];
        for (int i = 1; i < along.length; i++) {
            along[i] = along[i - 1] + Math.hypot(points.get(i)[0] - points.get(i - 1)[0],
                    points.get(i)[1] - points.get(i - 1)[1]);
        }
        return along;
    }
}
