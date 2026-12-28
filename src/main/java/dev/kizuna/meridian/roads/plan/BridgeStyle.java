package dev.kizuna.meridian.roads.plan;

import java.util.List;
import java.util.stream.Stream;

/**
 * 桥的样式。模板里的位置用「沿桥」和「横着」两个数说：沿桥从一头数到另一头，横着数宽。
 *
 * <p>水面宽是正着量的（顺着桥身），两岸各让出 {@link #from} 以外的桥头踩在旱地上。渡口只有一座码头，两岸各放一座。
 */
public enum BridgeStyle {
    /** 石板桥：没有模板，铺路代码顺着路面逐格放。 */
    SLAB("", 0, 0, false, 0, 0, 0, 0, 1, 6),
    STONE("meridian_wild_houses:wayside/stone_bridge", 17, 7, false, 3, 0, 2, 14, 2, 13),
    STONE_LONG("meridian_wild_houses:wayside/stone_bridge_long", 33, 7, false, 3, 0, 2, 30, 21, 29),
    ROPE("meridian_wild_houses:wayside/rope_bridge", 21, 5, false, 2, 0, 4, 16, 2, 13),
    ROPE_LONG("meridian_wild_houses:wayside/rope_bridge_long", 33, 5, false, 2, 0, 4, 28, 14, 25),
    /** 用户搭的三座：青溪古桥、卧波廊桥、三渡石桥。 */
    QINGXI("meridian_roads:bridge/qingxi", 33, 15, true, 7, 2, 4, 28, 14, 20),
    WOBO("meridian_roads:bridge/wobo", 37, 17, true, 8, 2, 4, 32, 21, 29),
    SANDU("meridian_roads:bridge/sandu", 43, 17, true, 8, 2, 3, 39, 30, 37),
    /** 码头：沿着数，0 到 6 是岸，7 起是水。 */
    FERRY("meridian_wild_houses:wayside/ferry", 15, 13, false, 6, 0, 7, 14, 38, 160);

    /** 最宽能架桥的水面；再宽只能摆渡。 */
    public static final int WIDEST = 37;
    /** 水面最多多宽还摆渡。 */
    public static final int FERRY_WIDEST = 160;
    /** 石板桥最宽跨多少格。 */
    public static final int SLAB_WIDEST = 6;

    public final String template;
    public final int length;
    public final int breadth;
    /** 模板的长边是不是沿 x。 */
    public final boolean lengthwise;
    /** 桥面中线横着数在第几格。 */
    public final int lane;
    /** 模板里和路面齐平的那一层。 */
    public final int ground;
    /** 沿桥从第几格到第几格底下可以是水。 */
    public final int from;
    public final int to;
    final int narrowest;
    final int widest;

    BridgeStyle(String template, int length, int breadth, boolean lengthwise, int lane, int ground, int from, int to,
                int narrowest, int widest) {
        this.template = template;
        this.length = length;
        this.breadth = breadth;
        this.lengthwise = lengthwise;
        this.lane = lane;
        this.ground = ground;
        this.from = from;
        this.to = to;
        this.narrowest = narrowest;
        this.widest = widest;
    }

    public static Stream<BridgeStyle> templated() {
        return Stream.of(values()).filter(style -> style != SLAB);
    }

    /** 桥面中线底下至少见到几格真水才架：规划量的地形和真地形会差一两格，平缓的滩上可能根本没有水。 */
    public int leastWater() {
        return this == SLAB ? 1 : this == FERRY ? 4 : Math.max(1, narrowest / 2);
    }

    /** 这种路过这么宽的水用哪几种桥；没有就是架不了。26 格以上小路也用石桥。 */
    static List<BridgeStyle> fitting(RoadKind kind, int width) {
        boolean rope = kind == RoadKind.PATH && width <= ROPE_LONG.widest;
        return templated().filter(style -> style != FERRY && width >= style.narrowest && width <= style.widest)
                .filter(style -> (style == ROPE || style == ROPE_LONG) == rope).toList();
    }
}
