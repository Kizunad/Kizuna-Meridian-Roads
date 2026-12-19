package dev.kizuna.meridian.roads.town;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.SplittableRandom;

/**
 * 镇布局纯函数（原型，等镇仓建了搬过去）。输入只有种子、大小档、屋型表；不碰世界、不碰静态可变状态，
 * 工作线程里随便调，同输入必同输出。坐标都是相对镇西北角的格，y 不管（落地时按地表定）。
 * <p>
 * 切片：中镇、大镇超出原版单结构 272 格的范围（26.2 实测），按 {@link #SLICE} 区块切成多片，每片一个结构起点；
 * 每块地按中心点归到唯一一片，且整块地都在该片起点区块 ±8 区块内。第一座小镇只有一片。
 */
public final class TownLayout {
    /** 一片的边长（区块），起点在片正中第 7 区块，引用半径 8 覆盖 -1..15。 */
    public static final int SLICE = 15;
    /** 原版结构引用半径（区块）。 */
    public static final int REACH = 8;
    public static final int STREET = 5;
    static final int LANE = 3;
    /** 屋和大街之间留几格。 */
    static final int STREET_GAP = 1;
    public static final int MARGIN = 6;
    /** 城门在镇界外几格（路网接这里）。 */
    public static final int GATE_OUT = 2;

    public enum Size {
        // 边长是占位数，真数由用户定（方案问题 3，按推荐小镇不超过 200 格）。
        SMALL(192), MEDIUM(320), LARGE(448);
        public final int side;

        Size(int side) {
            this.side = side;
        }
    }

    /** 屋型：宽（x）、深（z）；入口在南面正中（模板里朝南），转向后跟着转。 */
    public record House(String id, int width, int depth) { }

    public record Box(int x0, int z0, int x1, int z1) {
        public boolean overlaps(Box o) {
            return x0 <= o.x1 && o.x0 <= x1 && z0 <= o.z1 && o.z0 <= z1;
        }

        public boolean contains(int x, int z) {
            return x >= x0 && x <= x1 && z >= z0 && z <= z1;
        }

        public int cx() {
            return (x0 + x1) >> 1;
        }

        public int cz() {
            return (z0 + z1) >> 1;
        }
    }

    /** 一块地：哪种屋、转几个 90°（顺时针）、占哪片格。入口朝它挨着的街巷。 */
    public record Lot(House house, int turns, Box box) { }

    /** 城门：在镇界外 {@link #GATE_OUT} 格，正对十字大街。 */
    public record Gate(String side, int x, int z) { }

    /**
     * @param rows 每一排屋占的格（含排后那条横巷），台地按排分区
     */
    public record Plan(Size size, List<Box> streets, List<Lot> lots, List<Gate> gates, List<Box> rows) { }

    /** 一片：片坐标、起点区块（相对镇西北角）、归它落的地和街。 */
    public record Slice(int sx, int sz, int startChunkX, int startChunkZ, List<Lot> lots, List<Box> streets) { }

    private TownLayout() { }

    public static Plan plan(long seed, Size size, List<House> houses) {
        if (houses.isEmpty()) {
            throw new IllegalArgumentException("没有屋型");
        }
        SplittableRandom random = new SplittableRandom(seed ^ 0x6D65726964696E4CL);
        int side = size.side;
        int mid = side / 2;
        List<Box> streets = new ArrayList<>();
        // 十字大街，四头开门。
        streets.add(new Box(MARGIN, mid - STREET / 2, side - 1 - MARGIN, mid + STREET / 2));
        streets.add(new Box(mid - STREET / 2, MARGIN, mid + STREET / 2, side - 1 - MARGIN));
        List<Gate> gates = List.of(new Gate("west", -GATE_OUT - 1, mid), new Gate("east", side + GATE_OUT, mid),
                new Gate("north", mid, -GATE_OUT - 1), new Gate("south", mid, side + GATE_OUT));
        // 每个象限一排排往下摆，排与排之间隔一条横巷；一排的屋门朝紧挨着的那条街巷（南边有巷朝南，不然朝北）。
        // 屋和大街之间留一格：大街顺坡升降、屋占的地是平的，两边高差大时这一格在中间垫一级（orch 12-18 ①）。
        int before = mid - STREET / 2 - 1 - STREET_GAP;
        int after = mid + STREET / 2 + 1 + STREET_GAP;
        int far = side - 1 - MARGIN;
        int[][] quads = {{MARGIN, MARGIN, before, before}, {after, MARGIN, far, before},
                {MARGIN, after, before, far}, {after, after, far, far}};
        int deepest = houses.stream().mapToInt(House::depth).max().orElseThrow();
        List<Lot> lots = new ArrayList<>();
        List<Box> rows = new ArrayList<>();
        for (int[] q : quads) {
            int z = q[1];
            while (z + deepest + LANE <= q[3]) {
                int rowDepth = deepest + random.nextInt(3);
                Box row = new Box(q[0], z, q[2], Math.min(q[3], z + rowDepth - 1));
                z = row.z1() + 1;
                boolean lane = z + LANE - 1 <= q[3];
                fillRow(random, houses, row, lane, lots);
                if (lane) {
                    streets.add(new Box(q[0], z, q[2], z + LANE - 1));
                    z += LANE;
                }
                rows.add(new Box(row.x0(), row.z0(), row.x1(), z - 1));
            }
        }
        return new Plan(size, List.copyOf(streets), List.copyOf(lots), gates, List.copyOf(rows));
    }

    /** 一排：从西往东摆，屋门朝南（turns 0）贴排的南沿，或朝北（turns 2）贴北沿。 */
    private static void fillRow(SplittableRandom random, List<House> houses, Box row, boolean southLane, List<Lot> lots) {
        int x = row.x0() + random.nextInt(3);
        int rowDepth = row.z1() - row.z0() + 1;
        int turns = southLane ? 0 : 2;
        while (true) {
            House house = houses.get(random.nextInt(houses.size()));
            if (house.depth() > rowDepth || x + house.width() - 1 > row.x1()) {
                return;
            }
            int z0 = southLane ? row.z1() - house.depth() + 1 : row.z0();
            lots.add(new Lot(house, turns, new Box(x, z0, x + house.width() - 1, z0 + house.depth() - 1)));
            x += house.width() + 1 + random.nextInt(2);
        }
    }

    /** 切片：每块地、每段街按中心点归片；街跨片的按片边界裁开。 */
    public static List<Slice> slices(Plan plan) {
        int span = SLICE * 16;
        int n = (plan.size().side + span - 1) / span;
        List<Slice> out = new ArrayList<>();
        for (int sz = 0; sz < n; sz++) {
            for (int sx = 0; sx < n; sx++) {
                Box area = new Box(sx * span, sz * span, (sx + 1) * span - 1, (sz + 1) * span - 1);
                int fx = sx;
                int fz = sz;
                List<Lot> mine = plan.lots().stream()
                        .filter(l -> l.box().cx() / span == fx && l.box().cz() / span == fz)
                        .sorted(Comparator.comparingInt((Lot l) -> l.box().z0()).thenComparingInt(l -> l.box().x0()))
                        .toList();
                List<Box> streets = new ArrayList<>();
                for (Box s : plan.streets()) {
                    if (s.overlaps(area)) {
                        streets.add(new Box(Math.max(s.x0(), area.x0()), Math.max(s.z0(), area.z0()),
                                Math.min(s.x1(), area.x1()), Math.min(s.z1(), area.z1())));
                    }
                }
                if (!mine.isEmpty() || !streets.isEmpty()) {
                    out.add(new Slice(sx, sz, sx * SLICE + SLICE / 2, sz * SLICE + SLICE / 2, mine, List.copyOf(streets)));
                }
            }
        }
        return out;
    }
}
