package dev.kizuna.meridian.roads.plan;

import java.util.List;

/**
 * 一条路上的一座桥（或一座码头）：放在哪、顶替原路哪一段、路怎么接过去。
 *
 * @param first 顶替原路折线的第几个点起（这个点留着）
 * @param last  到第几个点止（这个点留着）
 * @param x     模板原点；石板桥没有模板，三个都是 0
 * @param y     模板原点的高；石板桥也是 0
 * @param turns 顺时针转几个 90°
 * @param deck  桥头路面那一层的高：引道按它升降
 * @param from  沿 line 从第几格上桥
 * @param to    沿 line 到第几格下桥
 * @param line  顶替进来的折线，从原路上岔出去、过桥、再回到原路；码头只有一头
 */
public record Bridge(BridgeStyle style, int first, int last, int x, int y, int z, int turns, int deck,
                     int from, int to, List<int[]> line) {
    /** 模板里沿桥第 a 格、横着第 c 格落在世界哪一列。转法和结构模板一样，绕原点转。 */
    public int[] column(int a, int c) {
        return style.lengthwise ? place(a, c) : place(c, a);
    }

    /** 模板里 (tx, tz) 那一列落在世界哪一列。 */
    public int[] place(int tx, int tz) {
        int[] turned = turn(tx, tz, turns);
        return new int[] {x + turned[0], z + turned[1]};
    }

    static int[] turn(int tx, int tz, int turns) {
        return switch (turns & 3) {
            case 1 -> new int[] {-tz, tx};
            case 2 -> new int[] {-tx, -tz};
            case 3 -> new int[] {tz, -tx};
            default -> new int[] {tx, tz};
        };
    }

    /** 模板占的那块地；石板桥没有。 */
    public Rect box() {
        int[] a = column(0, 0);
        int[] b = column(style.length - 1, style.breadth - 1);
        return new Rect(Math.min(a[0], b[0]), Math.min(a[1], b[1]), Math.max(a[0], b[0]), Math.max(a[1], b[1]));
    }

    public boolean templated() {
        return style != BridgeStyle.SLAB;
    }

    /** 和 other 是不是同一座（两条路共用一座桥时，模板只放一次）。 */
    public boolean samePlace(Bridge other) {
        return templated() && style == other.style && x == other.x && y == other.y && z == other.z && turns == other.turns;
    }

    /** 引道上离桥头 distance 格处，地面 ground 该修成多高：离桥头越远越随地形。 */
    public int graded(int ground, double distance) {
        int slack = (int) Math.floor(distance * slope());
        return Math.clamp(ground, deck - slack, deck + slack);
    }

    /** 石板桥两头一格升一格，别的桥两格升一格。 */
    double slope() {
        return style == BridgeStyle.SLAB ? 1 : BridgePlanner.SLOPE;
    }

    /** 沿 line 第 along 格离桥头多远；在桥上为 0。 */
    public double outside(double along) {
        return along < from ? from - along : Math.max(0, along - to);
    }
}
