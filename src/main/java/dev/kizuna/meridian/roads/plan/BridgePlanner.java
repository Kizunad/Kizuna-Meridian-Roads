package dev.kizuna.meridian.roads.plan;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Predicate;

/**
 * 给一条定下的路配桥：逐处看过水段，窄的放石板，宽的在附近找一条正南北或正东西的线架桥，架不过去的两岸各放一座码头。
 * 只问 {@link Terrain}，不碰世界；原路的折线不改，桥把其中一段顶替掉。
 */
public final class BridgePlanner {
    /** 引道每走一格最多升降多少。 */
    static final double SLOPE = 0.5;
    /** 在原路过水处左右各多少格内找桥位；找不到再放宽。 */
    private static final int NEAR = 16;
    private static final int FAR = 32;
    private static final int OFFSET_STEP = 4;
    /** 桥面中线上，水离原路过水处中点最多几格。 */
    private static final int SEEK = 12;
    /** 桥头离水面至少高 1 格、至多高这么多格；岸和桥头最多差这么多格。 */
    private static final int HIGHEST = 5;
    private static final int BANK_DIFF = 3;
    /** 桥头外这么多格还得是旱地。 */
    private static final int DRY = 3;
    /** 引道先对着桥头直走几格。 */
    private static final int LEAD = 4;
    /** 引道从桥头那岸的原路上往回找岔口：最近、最远隔几个点。 */
    private static final int JOIN_MIN = 2;
    private static final int JOIN_MAX = 18;
    /** 引道最多往下挖、往上垫几格。 */
    private static final int CUT = 3;
    private static final int FILL = 4;
    /** 码头的地面和水面齐平，岸最多高出几格。 */
    private static final int DOCK_BANK = 3;

    private final Terrain terrain;
    private final RoadKind kind;
    private final List<int[]> points;
    private final double[] along;
    private final Predicate<Rect> taken;
    private final Predicate<Rect> built;
    private final int seed;
    private final List<Bridge> bridges = new ArrayList<>();
    /** 顶替到第几个点了，下一座的岔口不能比它早。 */
    private int cursor;
    private BridgeStyle previous;

    /**
     * @param taken 桥身占的地碰不碰别的东西（聚落、路亭、剧情占地）
     * @param built 引道碰不碰建筑
     */
    public BridgePlanner(Terrain terrain, RoadKind kind, List<int[]> points, Predicate<Rect> taken, Predicate<Rect> built, int seed) {
        this.terrain = terrain;
        this.kind = kind;
        this.points = points;
        this.along = Stretches.along(points);
        this.taken = taken;
        this.built = built;
        this.seed = seed;
    }

    /** 一段过水：最后一个旱点、下一个旱点、沿路量的水面宽。 */
    private record Wet(int before, int after, int width) { }

    /**
     * 配好的桥，和还断着的过水处有几段。
     * @param gaps 5 格以上、桥和码头都放不下的
     */
    public record Plan(List<Bridge> bridges, int gaps) { }

    /** onlyGaps：只补 5 格以上的断口（老存档里窄水已经放过踏石）。 */
    public Plan plan(boolean onlyGaps) {
        int gaps = 0;
        for (Wet wet : wets()) {
            if (wet.after() <= cursor) {
                continue;
            }
            boolean stepping = wet.width() <= 4 && (onlyGaps || kind == RoadKind.PATH);
            if (stepping) {
                continue;
            }
            if (wet.width() <= BridgeStyle.SLAB_WIDEST) {
                slab(wet);
            } else if (!span(wet, NEAR) && !span(wet, FAR) && !ferry(wet)) {
                gaps++;
            }
        }
        return new Plan(List.copyOf(bridges), gaps);
    }

    private List<Wet> wets() {
        List<Wet> found = new ArrayList<>();
        int before = -1;
        for (int i = 0; i < points.size(); i++) {
            if (wet(points.get(i)[0], points.get(i)[1])) {
                before = before < 0 ? Math.max(0, i - 1) : before;
            } else if (before >= 0) {
                int first = wet(points.get(before)[0], points.get(before)[1]) ? before : before + 1;
                found.add(new Wet(before, i, (int) Math.round(along[i] - along[first])));
                before = -1;
            }
        }
        return found;
    }

    private boolean wet(int x, int z) {
        return terrain.water(x, z) > 0;
    }

    private void slab(Wet wet) {
        int first = Math.max(cursor, wet.before() - 2);
        int last = Math.min(points.size() - 1, wet.after() + 2);
        int[] water = points.get(Math.min(wet.before() + 1, points.size() - 1));
        int deck = terrain.floor(water[0], water[1]) + terrain.water(water[0], water[1]) + 1;
        keep(new Bridge(BridgeStyle.SLAB, first, last, 0, 0, 0, 0, deck,
                (int) Math.floor(along[wet.before()] - along[first]), (int) Math.ceil(along[wet.after()] - along[first]),
                List.copyOf(points.subList(first, last + 1))));
    }

    private void keep(Bridge bridge) {
        bridges.add(bridge);
        cursor = bridge.last();
        previous = bridge.style();
    }

    /** 一条正线：alongX 走东西，at 是它横着的坐标，水从 low 到 high（沿线坐标，两头都是水）。 */
    private record Line(boolean alongX, int at, int low, int high, double score) {
        int width() {
            return high - low + 1;
        }

        int[] point(int along, int aside) {
            return alongX ? new int[] {along, at + aside} : new int[] {at + aside, along};
        }
    }

    /** 过水处附近的正线，好的在前：水窄、不偏、顺着路走的优先。 */
    private List<Line> lines(Wet wet, int reach) {
        int[] a = points.get(wet.before());
        int[] b = points.get(wet.after());
        int midX = (a[0] + b[0]) >> 1;
        int midZ = (a[1] + b[1]) >> 1;
        boolean mainX = Math.abs(b[0] - a[0]) >= Math.abs(b[1] - a[1]);
        List<Line> lines = new ArrayList<>();
        for (boolean alongX : new boolean[] {mainX, !mainX}) {
            for (int offset = -reach; offset <= reach; offset += OFFSET_STEP) {
                if (reach == FAR && Math.abs(offset) <= NEAR) {
                    continue;
                }
                int at = (alongX ? midZ : midX) + offset;
                int[] water = water(alongX, at, alongX ? midX : midZ);
                if (water != null) {
                    double score = water[1] - water[0] + Math.abs(offset) * 0.5 + (alongX == mainX ? 0 : 8);
                    lines.add(new Line(alongX, at, water[0], water[1], score));
                }
            }
        }
        lines.sort(Comparator.comparingDouble(Line::score));
        return lines;
    }

    /** 这条正线上离 center 最近的那一段水，两头逐格量准；没有，或宽过了架桥的上限，为 null。 */
    private int[] water(boolean alongX, int at, int center) {
        int start = Integer.MIN_VALUE;
        for (int away = 0; away <= SEEK && start == Integer.MIN_VALUE; away += 2) {
            for (int side : new int[] {1, -1}) {
                if (wetAt(alongX, at, center + side * away)) {
                    start = center + side * away;
                    break;
                }
            }
        }
        if (start == Integer.MIN_VALUE) {
            return null;
        }
        int low = shore(alongX, at, start, -1);
        int high = shore(alongX, at, start, 1);
        return high - low + 1 > BridgeStyle.WIDEST ? null : new int[] {low, high};
    }

    /** 从水里的 start 往 step 那头走到最后一格水；走过架桥上限就停。 */
    private int shore(boolean alongX, int at, int start, int step) {
        int here = start;
        while (Math.abs(here - start) <= BridgeStyle.WIDEST && wetAt(alongX, at, here + 2 * step)) {
            here += 2 * step;
        }
        return wetAt(alongX, at, here + step) ? here + step : here;
    }

    private boolean wetAt(boolean alongX, int at, int along) {
        return alongX ? wet(along, at) : wet(at, along);
    }

    private boolean span(Wet wet, int reach) {
        for (Line line : lines(wet, reach)) {
            // 同宽的几种按种子轮；和上一座一样的排到最后。
            List<BridgeStyle> styles = new ArrayList<>(BridgeStyle.fitting(kind, line.width()));
            java.util.Collections.rotate(styles, seed + bridges.size());
            styles.sort(Comparator.comparing(style -> style == previous));
            for (BridgeStyle style : styles) {
                Bridge bridge = fit(wet, line, style);
                if (bridge != null) {
                    keep(bridge);
                    return true;
                }
            }
        }
        return false;
    }

    /** 把 style 居中架在 line 的水上；岸不齐、桥头不是旱地、碰着东西、引道接不上，都为 null。 */
    private Bridge fit(Wet wet, Line line, BridgeStyle style) {
        // 桥从路来的那一岸往对岸数。
        int[] a = points.get(wet.before());
        int[] b = points.get(wet.after());
        int heading = line.alongX() ? b[0] - a[0] : b[1] - a[1];
        int step = heading >= 0 ? 1 : -1;
        int near = step > 0 ? line.low() : line.high();
        // 水的两头都落在桥身底下，尽量居中。
        int start = near - step * ((style.length - line.width()) / 2);
        int slack = (start - near) * -step;
        if (slack < style.from || slack + line.width() - 1 > style.to) {
            return null;
        }
        int end = start + step * (style.length - 1);
        int[] enter = line.point(start, 0);
        int[] leave = line.point(end, 0);
        int level = waterline(line);
        int left = terrain.floor(enter[0], enter[1]);
        int right = terrain.floor(leave[0], leave[1]);
        int deck = Math.clamp(Math.round((left + right) / 2f), level + 1, level + HIGHEST);
        if (Math.abs(left - deck) > BANK_DIFF || Math.abs(right - deck) > BANK_DIFF) {
            return null;
        }
        for (int out = 0; out <= DRY; out++) {
            for (int aside : new int[] {-2, 0, 2}) {
                int[] here = line.point(start - step * out, aside);
                int[] there = line.point(end + step * out, aside);
                if (wet(here[0], here[1]) || wet(there[0], there[1])) {
                    return null;
                }
            }
        }
        Bridge bare = placed(style, line, start, step, deck);
        if (taken.test(bare.box())) {
            return null;
        }
        int[] in = join(wet.before(), -1, line, start, -step, bare);
        if (in == null) {
            return null;
        }
        int[] out = join(wet.after(), 1, line, end, step, bare);
        if (out == null) {
            return null;
        }
        List<int[]> path = List.of(points.get(in[0]), line.point(start - step * LEAD, 0), enter, leave,
                line.point(end + step * LEAD, 0), points.get(out[0]));
        double[] walked = Stretches.along(path);
        return new Bridge(style, in[0], out[0], bare.x(), bare.y(), bare.z(), bare.turns(), deck,
                (int) Math.round(walked[2]), (int) Math.round(walked[3]), path);
    }

    private int waterline(Line line) {
        int[] at = line.point(line.low(), 0);
        return terrain.floor(at[0], at[1]) + terrain.water(at[0], at[1]);
    }

    /** 模板的第 0 格放在 start、朝 step 那头伸，中线压在 line 上。 */
    private static Bridge placed(BridgeStyle style, Line line, int start, int step, int deck) {
        // 沿桥方向在模板里是 +x 或 +z，转到世界里的方向。
        int turns = 0;
        for (int turn = 0; turn < 4; turn++) {
            int[] ahead = style.lengthwise ? Bridge.turn(1, 0, turn) : Bridge.turn(0, 1, turn);
            if (ahead[0] == (line.alongX() ? step : 0) && ahead[1] == (line.alongX() ? 0 : step)) {
                turns = turn;
            }
        }
        int[] lane = style.lengthwise ? Bridge.turn(0, style.lane, turns) : Bridge.turn(style.lane, 0, turns);
        int[] at = line.point(start, 0);
        return new Bridge(style, 0, 0, at[0] - lane[0], deck - style.ground, at[1] - lane[1], turns, deck, 0, 0, List.of());
    }

    /**
     * 从桥头 end（朝 outward 是岸上）接回原路：在 from 起往 direction 那头的点里挑引道最短的一个。
     * 返回 {第几个点}；都接不上为 null。
     */
    private int[] join(int from, int direction, Line line, int end, int outward, Bridge bare) {
        int[] lead = line.point(end + outward * LEAD, 0);
        int[] head = line.point(end, 0);
        int best = -1;
        double shortest = Double.MAX_VALUE;
        for (int k = 0; k <= JOIN_MAX; k++) {
            int i = from + direction * k;
            boolean terminal = i == 0 || i == points.size() - 1;
            if (i < cursor || i >= points.size()) {
                break;
            }
            if (k < JOIN_MIN && !terminal && i != cursor) {
                continue;
            }
            int[] at = points.get(i);
            // 往回走得越多，顶替掉的原路越长：两样加起来最短的最顺。
            double length = Math.hypot(at[0] - lead[0], at[1] - lead[1]) + Math.abs(along[i] - along[from]) * 0.6;
            if (length < shortest && passable(at, lead, head, bare)) {
                shortest = length;
                best = i;
            }
        }
        return best < 0 ? null : new int[] {best};
    }

    /** 从桥头经 lead 到原路上 at 的引道走不走得成：不穿桥身、不碰建筑、挖填不多、中间的水不宽。 */
    private boolean passable(int[] at, int[] lead, int[] head, Bridge bare) {
        if (wet(at[0], at[1])) {
            return false;
        }
        Rect body = bare.box().inflate(1);
        double length = Math.hypot(at[0] - lead[0], at[1] - lead[1]);
        double walked = LEAD;
        int soaked = 0;
        int steps = Math.max(1, (int) Math.ceil(length / 2));
        for (int i = -1; i <= steps; i++) {
            // 第一步查桥头和 lead 之间那一格，后面沿引道每两格一查。
            int x = i < 0 ? (head[0] + lead[0]) >> 1 : (int) Math.round(lead[0] + (at[0] - lead[0]) * (double) i / steps);
            int z = i < 0 ? (head[1] + lead[1]) >> 1 : (int) Math.round(lead[1] + (at[1] - lead[1]) * (double) i / steps);
            double distance = i < 0 ? LEAD / 2.0 : walked + length * i / steps;
            if (i >= 0 && body.contains(x, z) || built.test(Rect.around(x, z, 2))) {
                return false;
            }
            soaked = wet(x, z) ? soaked + 2 : 0;
            if (soaked > BridgeStyle.SLAB_WIDEST) {
                return false;
            }
            int surface = terrain.floor(x, z) + terrain.water(x, z);
            int target = bare.graded(surface, distance);
            if (surface - target > CUT || target - surface > FILL) {
                return false;
            }
        }
        // 岔口处已经随地形，才和原路接得平。
        int surface = terrain.floor(at[0], at[1]) + terrain.water(at[0], at[1]);
        return bare.graded(surface, walked + length) == surface;
    }

    /** 水太宽：两岸各放一座码头。只放得下一岸就都不放。 */
    private boolean ferry(Wet wet) {
        if (wet.width() > BridgeStyle.FERRY.widest) {
            return false;
        }
        Bridge near = dock(wet, true);
        if (near == null) {
            return false;
        }
        Bridge far = dock(wet, false);
        if (far == null || far.box().intersects(near.box())) {
            return false;
        }
        keep(near);
        keep(far);
        return true;
    }

    /** 路到水边的那一岸（departing）或上岸的那一岸的码头。 */
    private Bridge dock(Wet wet, boolean departing) {
        int[] land = points.get(departing ? wet.before() : wet.after());
        int[] opposite = points.get(departing ? wet.after() : wet.before());
        boolean mainX = Math.abs(opposite[0] - land[0]) >= Math.abs(opposite[1] - land[1]);
        for (int reach = 0; reach <= NEAR; reach += OFFSET_STEP) {
            for (int side : new int[] {1, -1}) {
                for (boolean alongX : new boolean[] {mainX, !mainX}) {
                    int step = (alongX ? opposite[0] - land[0] : opposite[1] - land[1]) >= 0 ? 1 : -1;
                    Bridge dock = dockAt(wet, departing, alongX, (alongX ? land[1] : land[0]) + side * reach,
                            alongX ? land[0] : land[1], step);
                    if (dock != null) {
                        return dock;
                    }
                }
            }
        }
        return null;
    }

    private Bridge dockAt(Wet wet, boolean departing, boolean alongX, int at, int center, int step) {
        // 从岸上往水里走，找头一格水。
        int edge = Integer.MIN_VALUE;
        for (int away = -SEEK; away <= SEEK; away++) {
            if (wetAt(alongX, at, center + step * away) && !wetAt(alongX, at, center + step * (away - 1))) {
                edge = center + step * away;
                break;
            }
        }
        if (edge == Integer.MIN_VALUE) {
            return null;
        }
        Line line = new Line(alongX, at, edge, edge, 0);
        int level = waterline(line);
        int start = edge - step * BridgeStyle.FERRY.from;
        for (int aside : new int[] {-5, 0, 5}) {
            for (int a = 0; a < BridgeStyle.FERRY.length; a += 2) {
                int[] here = line.point(start + step * a, aside);
                boolean wet_ = wet(here[0], here[1]);
                // 水边前后两格不强求齐。
                if (a < BridgeStyle.FERRY.from - 2 && wet_ || a > BridgeStyle.FERRY.from + 2 && !wet_
                        || !wet_ && terrain.floor(here[0], here[1]) > level + DOCK_BANK) {
                    return null;
                }
            }
        }
        Bridge bare = placed(BridgeStyle.FERRY, line, start, step, level);
        if (taken.test(bare.box())) {
            return null;
        }
        int[] joint = join(departing ? wet.before() : wet.after(), departing ? -1 : 1, line, start, -step, bare);
        if (joint == null) {
            return null;
        }
        int[] road = points.get(joint[0]);
        int[] lead = line.point(start - step * LEAD, 0);
        int[] head = line.point(start, 0);
        List<int[]> path = departing ? List.of(road, lead, head) : List.of(head, lead, road);
        double[] walked = Stretches.along(path);
        int from = departing ? (int) Math.round(walked[2]) : 0;
        return new Bridge(BridgeStyle.FERRY, departing ? joint[0] : wet.after() - 1, departing ? wet.before() + 1 : joint[0],
                bare.x(), bare.y(), bare.z(), bare.turns(), level, from, from, path);
    }
}
