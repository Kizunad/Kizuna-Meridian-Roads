package dev.kizuna.meridian.roads.plan;

import java.util.ArrayList;
import java.util.List;

/**
 * 把格点折线磨成好走的路：先按 {@link #TOLERANCE} 格去掉多余的折点（道格拉斯–普克），再切角两遍（Chaikin，每头切进去至多 {@link #MAX_CUT} 格），
 * 最后每 {@link #STEP} 格取一点。两头不动。
 */
public final class Smoother {
    static final double TOLERANCE = 2.5;
    public static final double STEP = 2;
    private static final int ROUNDS = 2;
    /** 切角每头最多切进去几格：长边上按四分之一切会把拐角切掉七八格、切进绕开房子留的余地，所以封顶。 */
    static final double MAX_CUT = 4;

    private Smoother() { }

    public static List<int[]> smooth(List<int[]> path) {
        if (path.size() < 3) {
            return resample(toDouble(path));
        }
        List<double[]> points = simplify(toDouble(path));
        for (int round = 0; round < ROUNDS; round++) {
            points = chaikin(points);
        }
        return resample(points);
    }

    /** 不平滑，只按格点折线取点，折点全留、折点之间每 STEP 格一点（平滑后压房子时退回这个；漏掉折点会抄近切进房角）。 */
    public static List<int[]> plain(List<int[]> path) {
        List<int[]> result = new ArrayList<>();
        add(result, new double[] {path.getFirst()[0], path.getFirst()[1]});
        for (int i = 0; i + 1 < path.size(); i++) {
            resample(toDouble(path.subList(i, i + 2))).forEach(point -> add(result, new double[] {point[0], point[1]}));
        }
        return result;
    }

    private static List<double[]> toDouble(List<int[]> path) {
        return path.stream().map(p -> new double[] {p[0], p[1]}).toList();
    }

    static List<double[]> simplify(List<double[]> points) {
        boolean[] keep = new boolean[points.size()];
        keep[0] = true;
        keep[points.size() - 1] = true;
        simplify(points, 0, points.size() - 1, keep);
        List<double[]> result = new ArrayList<>();
        for (int i = 0; i < points.size(); i++) {
            if (keep[i]) {
                result.add(points.get(i));
            }
        }
        return result;
    }

    private static void simplify(List<double[]> points, int from, int to, boolean[] keep) {
        double worst = 0;
        int at = -1;
        for (int i = from + 1; i < to; i++) {
            double off = offLine(points.get(i), points.get(from), points.get(to));
            if (off > worst) {
                worst = off;
                at = i;
            }
        }
        if (at >= 0 && worst > TOLERANCE) {
            keep[at] = true;
            simplify(points, from, at, keep);
            simplify(points, at, to, keep);
        }
    }

    /** 点到线段的距离。 */
    static double offLine(double[] p, double[] a, double[] b) {
        double dx = b[0] - a[0];
        double dz = b[1] - a[1];
        double length = dx * dx + dz * dz;
        double t = length == 0 ? 0 : Math.clamp(((p[0] - a[0]) * dx + (p[1] - a[1]) * dz) / length, 0, 1);
        return Math.hypot(a[0] + t * dx - p[0], a[1] + t * dz - p[1]);
    }

    private static List<double[]> chaikin(List<double[]> points) {
        List<double[]> result = new ArrayList<>();
        result.add(points.getFirst());
        for (int i = 0; i + 1 < points.size(); i++) {
            double[] a = points.get(i);
            double[] b = points.get(i + 1);
            double length = Math.hypot(b[0] - a[0], b[1] - a[1]);
            double t = length == 0 ? 0.25 : Math.min(0.25, MAX_CUT / length);
            result.add(new double[] {a[0] + t * (b[0] - a[0]), a[1] + t * (b[1] - a[1])});
            result.add(new double[] {b[0] - t * (b[0] - a[0]), b[1] - t * (b[1] - a[1])});
        }
        result.add(points.getLast());
        return result;
    }

    /** 沿折线每 STEP 格取一点（取整到方块），首尾照留，相邻重复的去掉。 */
    static List<int[]> resample(List<double[]> points) {
        List<int[]> result = new ArrayList<>();
        add(result, points.getFirst());
        double carry = 0;
        for (int i = 0; i + 1 < points.size(); i++) {
            double[] a = points.get(i);
            double[] b = points.get(i + 1);
            double length = Math.hypot(b[0] - a[0], b[1] - a[1]);
            double at = STEP - carry;
            while (at < length) {
                double t = at / length;
                add(result, new double[] {a[0] + t * (b[0] - a[0]), a[1] + t * (b[1] - a[1])});
                at += STEP;
            }
            carry = length - (at - STEP);
        }
        add(result, points.getLast());
        return result;
    }

    private static void add(List<int[]> result, double[] point) {
        int[] cell = {(int) Math.round(point[0]), (int) Math.round(point[1])};
        if (result.isEmpty() || result.getLast()[0] != cell[0] || result.getLast()[1] != cell[1]) {
            result.add(cell);
        }
    }

    /** 折线总长（格）。 */
    public static double length(List<int[]> points) {
        double total = 0;
        for (int i = 0; i + 1 < points.size(); i++) {
            total += Math.hypot(points.get(i + 1)[0] - points.get(i)[0], points.get(i + 1)[1] - points.get(i)[1]);
        }
        return total;
    }
}
