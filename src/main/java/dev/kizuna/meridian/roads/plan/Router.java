package dev.kizuna.meridian.roads.plan;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 格点 A*：每 {@link #GRID} 格一个格点，八方向走。只问 {@link Terrain}，不碰世界，线程安全由调用方保证（一次寻路一个实例）。
 *
 * <p>代价：一段的长度 × (1 + 坡度系数 × 坡度²)，坡度超过上限的段不走（不铲山、不填谷、不挖隧道）；过水每格另加代价，
 * 连着过水的宽度不超过 {@link Options#maxSpan()}（最长的桥）；拐弯加一点，免得来回折。障碍矩形里的格点不走，
 * 起点和目标矩形里的格点除外（村子的街道算起点或目标，可以走进去）。
 */
public final class Router {
    public static final int GRID = 4;
    private static final int OFFSET = 1 << 23;
    private static final int[] DX = {1, 1, 0, -1, -1, -1, 0, 1};
    private static final int[] DZ = {0, 1, 1, 1, 0, -1, -1, -1};
    private static final double DIAGONAL = Math.sqrt(2);

    /**
     * @param maxSpan     连着过水最多多少格（最长的桥）
     * @param waterCost   每过一格水另加的代价
     * @param turnCost    每拐 45° 加的代价
     * @param clearance   障碍矩形往外再让出几格
     * @param maxExpanded 最多展开多少个状态，超了算寻路失败
     * @param corridor    只在「到两头距离之和 ≤ 直线距离 × corridor + 256」的椭圆里找
     * @param greed       启发式乘的系数（加权 A*）：大于 1 时少展开很多状态，路的代价至多是最优的这么多倍
     * @param margin      中心线离建筑在半个路宽之外再多隔几格
     * @param dense       两个格点之间也逐格查压不压建筑（默认只查格点，斜着走可能擦过房角）
     */
    public record Options(int maxSpan, double waterCost, double turnCost, int clearance, int maxExpanded,
                          double corridor, double greed, int margin, boolean dense) {
        public static final Options DEFAULT = new Options(29, 8, 0.6, 3, 150_000, 1.6, 1.5, 0, false);

        /** 水面再宽也走得过去的找法：架桥过不去、要靠摆渡的路用。 */
        public Options withSpan(int maxSpan) {
            return new Options(maxSpan, waterCost, turnCost, clearance, maxExpanded, corridor, greed, margin, dense);
        }

        public Options withGreed(double greed) {
            return new Options(maxSpan, waterCost, turnCost, clearance, maxExpanded, corridor, greed, margin, dense);
        }

        /** 格点之间也逐格查（格点折线压了房子时重找用）。 */
        public Options withDense() {
            return new Options(maxSpan, waterCost, turnCost, clearance, maxExpanded, corridor, greed, margin, true);
        }

        /** 中心线离建筑再多隔几格（平滑后、不平滑都压房子时重找用）。 */
        public Options withMargin(int margin) {
            return new Options(maxSpan, waterCost, turnCost, clearance, maxExpanded, corridor, greed, margin, dense);
        }
    }

    /**
     * 寻路结果。
     * @param path     从起点到目标的折线（方块坐标，格点），失败为空
     * @param reason   成功是 ok，否则是失败原因
     * @param expanded 展开了多少个状态
     * @param samples  问了多少列地形
     * @param wide     走不通时，因为水太宽拦下多少步
     */
    public record Result(List<int[]> path, String reason, int expanded, int samples, double cost, int wide) {
        public boolean ok() {
            return !path.isEmpty();
        }
    }

    /**
     * 按位置问障碍：给出可能挡住 (x, z) 的矩形（未加让出的余地），可以多给、不能漏给。
     * 用来按需推算：寻路走到哪儿才去推算那一片的聚落，结果只看位置，不看先问哪儿。
     */
    @FunctionalInterface
    public interface Obstacles {
        Obstacles NONE = (x, z) -> List.of();

        List<Rect> near(int x, int z);
    }

    private final Terrain terrain;
    private final RoadKind kind;
    private final Options options;
    private final List<Rect> obstacles;
    /** 未加让出余地的固定障碍：离它不到半个路宽的格点，连两头的口子里也不许落（不然路边那一格压进房子）。 */
    private final List<Rect> raw;
    /** 路面中心线离建筑至少隔几格：路宽的一半向上取整。 */
    private final int hard;
    private final Obstacles lazy;
    private final Map<Long, int[]> columns = new HashMap<>();

    public Router(Terrain terrain, RoadKind kind, Options options, List<Rect> obstacles) {
        this(terrain, kind, options, obstacles, Obstacles.NONE);
    }

    /** obstacles 是固定的几处（每步都查），lazy 是按位置查的那一大片。 */
    public Router(Terrain terrain, RoadKind kind, Options options, List<Rect> obstacles, Obstacles lazy) {
        this.terrain = terrain;
        this.kind = kind;
        this.options = options;
        this.obstacles = obstacles.stream().map(rect -> rect.inflate(options.clearance())).toList();
        this.raw = List.copyOf(obstacles);
        this.hard = (int) Math.ceil(kind.halfWidth()) + options.margin();
        this.lazy = lazy;
    }

    /** 从任一起点矩形走到任一目标矩形。 */
    public Result route(List<Rect> starts, List<Rect> goals) {
        // 读取：两头的重心定走廊，目标矩形定启发式。
        double sx = starts.stream().mapToInt(Rect::centerX).average().orElseThrow();
        double sz = starts.stream().mapToInt(Rect::centerZ).average().orElseThrow();
        double tx = goals.stream().mapToInt(Rect::centerX).average().orElseThrow();
        double tz = goals.stream().mapToInt(Rect::centerZ).average().orElseThrow();
        double reach = Math.hypot(tx - sx, tz - sz) * options.corridor() + 256;
        List<Rect> goalCells = goals.stream().map(rect -> rect.inflate(GRID / 2)).toList();
        List<Rect> startCells = starts.stream().map(rect -> rect.inflate(GRID / 2)).toList();

        // 计算：状态 = 格点 + 连着过水的格数；数组按状态号存代价、来处、来向。
        Map<Long, Integer> index = new HashMap<>();
        Store store = new Store();
        Heap open = new Heap();
        int maxRun = Math.max(0, options.maxSpan() / GRID);
        // 起点格点：压着建筑（离建筑不到半个路宽）的不要；全压着才退回全要，免得一个起点也没有。
        boolean anyClear = false;
        for (Rect start : startCells) {
            for (int gx = Math.ceilDiv(start.minX(), GRID); gx * GRID <= start.maxX() && !anyClear; gx++) {
                for (int gz = Math.ceilDiv(start.minZ(), GRID); gz * GRID <= start.maxZ() && !anyClear; gz++) {
                    anyClear = !touching(gx * GRID, gz * GRID);
                }
            }
        }
        for (Rect start : startCells) {
            for (int gx = Math.ceilDiv(start.minX(), GRID); gx * GRID <= start.maxX(); gx++) {
                for (int gz = Math.ceilDiv(start.minZ(), GRID); gz * GRID <= start.maxZ(); gz++) {
                    if (anyClear && touching(gx * GRID, gz * GRID)) {
                        continue;
                    }
                    long key = key(gx, gz, 0);
                    if (!index.containsKey(key)) {
                        int id = store.add(gx, gz, 0, -1, -1, 0);
                        index.put(key, id);
                        open.push(id, options.greed() * heuristic(gx, gz, goals));
                    }
                }
            }
        }
        int expanded = 0;
        // 走不通时说清是哪一样拦住的：各拦了多少步（按状态计，同一格可能计几次）。
        int houses = 0;
        int wide = 0;
        int steep = 0;
        int outside = 0;
        while (!open.isEmpty()) {
            int id = open.pop();
            if (store.closed[id]) {
                continue;
            }
            store.closed[id] = true;
            int gx = store.gx[id];
            int gz = store.gz[id];
            int x = gx * GRID;
            int z = gz * GRID;
            if (inside(goalCells, x, z)) {
                return new Result(trace(store, id, starts, goals), "ok", expanded, columns.size(), store.cost[id], 0);
            }
            if (++expanded > options.maxExpanded()) {
                return new Result(List.of(), "寻路超限（展开 " + expanded + " 个状态）", expanded, columns.size(), 0, 0);
            }
            int[] here = column(gx, gz);
            for (int dir = 0; dir < 8; dir++) {
                int nx = gx + DX[dir];
                int nz = gz + DZ[dir];
                int wx = nx * GRID;
                int wz = nz * GRID;
                if (Math.hypot(wx - sx, wz - sz) + Math.hypot(wx - tx, wz - tz) > reach) {
                    outside++;
                    continue;
                }
                if (blocked(wx, wz, startCells, goalCells) || options.dense() && scrapes(x, z, dir)) {
                    houses++;
                    continue;
                }
                int[] there = column(nx, nz);
                boolean wet = there[1] > 0;
                int run = wet ? store.run[id] + 1 : 0;
                if (run > maxRun) {
                    wide++;
                    continue;
                }
                double length = (dir % 2 == 0 ? 1 : DIAGONAL) * GRID;
                double grade = Math.abs(surface(there) - surface(here)) / length;
                if (grade > kind.maxGrade()) {
                    steep++;
                    continue;
                }
                double step = length * (1 + kind.slopeCost() * grade * grade);
                if (wet) {
                    step += options.waterCost() * length;
                }
                int from = store.dir[id];
                if (from >= 0) {
                    int turn = Math.abs(from - dir);
                    step += options.turnCost() * Math.min(turn, 8 - turn);
                }
                double cost = store.cost[id] + step;
                long key = key(nx, nz, run);
                Integer known = index.get(key);
                if (known == null) {
                    int next = store.add(nx, nz, run, id, dir, cost);
                    index.put(key, next);
                    open.push(next, cost + options.greed() * heuristic(nx, nz, goals));
                } else if (!store.closed[known] && cost < store.cost[known]) {
                    store.cost[known] = cost;
                    store.parent[known] = id;
                    store.dir[known] = dir;
                    open.push(known, cost + options.greed() * heuristic(nx, nz, goals));
                }
            }
        }
        return new Result(List.of(), "无路可走（拦住的步数：坡太陡 " + steep + "、水太宽 " + wide + "、被聚落挡住 " + houses
                + "、绕得太远 " + outside + "）", expanded, columns.size(), 0, wide);
    }

    /** 问过的地形列数（量耗时用）。 */
    public int samples() {
        return columns.size();
    }

    private boolean blocked(int x, int z, List<Rect> starts, List<Rect> goals) {
        // 两头的口子里只免掉让出的余地，不免建筑本身：路面边上那一格也不能压进房子。
        return touching(x, z) || (inside(obstacles, x, z) || insideCleared(lazy.near(x, z), x, z, options.clearance()))
                && !inside(goals, x, z) && !inside(starts, x, z);
    }

    /** 从格点 (x, z) 往 dir 走一步，途中（不含两头）有没有哪一格路面压到建筑。 */
    private boolean scrapes(int x, int z, int dir) {
        for (int step = 1; step < GRID; step++) {
            if (touching(x + DX[dir] * step, z + DZ[dir] * step)) {
                return true;
            }
        }
        return false;
    }

    /** 中心线落在这里，路面会不会压到建筑。 */
    private boolean touching(int x, int z) {
        return insideCleared(raw, x, z, hard) || insideCleared(lazy.near(x, z), x, z, hard);
    }

    private static boolean insideCleared(List<Rect> rects, int x, int z, int clearance) {
        for (Rect rect : rects) {
            if (x >= rect.minX() - clearance && x <= rect.maxX() + clearance
                    && z >= rect.minZ() - clearance && z <= rect.maxZ() + clearance) {
                return true;
            }
        }
        return false;
    }

    private static boolean inside(List<Rect> rects, int x, int z) {
        for (Rect rect : rects) {
            if (rect.contains(x, z)) {
                return true;
            }
        }
        return false;
    }

    private static double heuristic(int gx, int gz, List<Rect> goals) {
        double best = Double.MAX_VALUE;
        for (Rect goal : goals) {
            best = Math.min(best, goal.distance(gx * GRID, gz * GRID));
        }
        return best;
    }

    /** 路面所在的高度：旱地是地面上一格，水面是水面上一格（桥面、踏石齐平）。 */
    private static int surface(int[] column) {
        return column[0] + column[1];
    }

    private int[] column(int gx, int gz) {
        return columns.computeIfAbsent(key(gx, gz, 0), unused -> {
            int x = gx * GRID;
            int z = gz * GRID;
            return new int[] {terrain.floor(x, z), terrain.water(x, z)};
        });
    }

    private static long key(int gx, int gz, int run) {
        // 过水格数占低 6 位（摆渡最宽 160 格，40 个格点）。
        return ((long) (gx + OFFSET) << 30) | ((long) (gz + OFFSET) << 6) | run;
    }

    /** 从目标倒推回起点；两头各收进起点、目标矩形里最近的那一格。 */
    private List<int[]> trace(Store store, int id, List<Rect> starts, List<Rect> goals) {
        List<int[]> reversed = new ArrayList<>();
        for (int at = id; at >= 0; at = store.parent[at]) {
            reversed.add(new int[] {store.gx[at] * GRID, store.gz[at] * GRID});
        }
        List<int[]> path = new ArrayList<>(reversed.reversed());
        int[] start = pullIn(path.getFirst(), starts);
        if (!same(start, path.getFirst())) {
            path.addFirst(start);
        }
        int[] end = pullIn(path.getLast(), goals);
        if (!same(end, path.getLast())) {
            path.add(end);
        }
        return path;
    }

    /**
     * 收进最近的那个矩形；收进去的这一小段会压到建筑（街道边上就是房子）就少缩一点，还压就停在格点上：
     * 格点离口子不到半格格距，接得上。
     */
    private int[] pullIn(int[] point, List<Rect> rects) {
        for (int inset : new int[] {hard, 0}) {
            int[] end = nearest(point, rects, inset);
            if (clear(point, end)) {
                return end;
            }
        }
        return point;
    }

    /** 从 a 到 b 的直线上（不含 a）逐格查，路面都不压建筑。 */
    private boolean clear(int[] a, int[] b) {
        int steps = Math.max(Math.abs(b[0] - a[0]), Math.abs(b[1] - a[1]));
        for (int i = 1; i <= steps; i++) {
            if (touching((int) Math.round(a[0] + (b[0] - a[0]) * (double) i / steps),
                    (int) Math.round(a[1] + (b[1] - a[1]) * (double) i / steps))) {
                return false;
            }
        }
        return true;
    }

    /** 收进最近的那个矩形；矩形够宽就往里缩半个路宽，路面不出口子的边（口子边上可能贴着房子）。 */
    private static int[] nearest(int[] point, List<Rect> rects, int inset) {
        Rect rect = rects.stream().min((a, b) -> Double.compare(a.distance(point[0], point[1]),
                b.distance(point[0], point[1]))).orElseThrow();
        int ix = rect.maxX() - rect.minX() >= 2 * inset ? inset : (rect.maxX() - rect.minX()) / 2;
        int iz = rect.maxZ() - rect.minZ() >= 2 * inset ? inset : (rect.maxZ() - rect.minZ()) / 2;
        return new int[] {Math.clamp(point[0], rect.minX() + ix, rect.maxX() - ix),
                Math.clamp(point[1], rect.minZ() + iz, rect.maxZ() - iz)};
    }

    private static boolean same(int[] a, int[] b) {
        return a[0] == b[0] && a[1] == b[1];
    }

    /** 状态表：按状态号存格点、连着过水的格数、来处、来向、代价、是否已定。 */
    private static final class Store {
        int size;
        int[] gx = new int[1024];
        int[] gz = new int[1024];
        int[] run = new int[1024];
        int[] parent = new int[1024];
        int[] dir = new int[1024];
        double[] cost = new double[1024];
        boolean[] closed = new boolean[1024];

        int add(int x, int z, int wet, int from, int direction, double total) {
            if (size == gx.length) {
                int grown = size * 2;
                gx = Arrays.copyOf(gx, grown);
                gz = Arrays.copyOf(gz, grown);
                run = Arrays.copyOf(run, grown);
                parent = Arrays.copyOf(parent, grown);
                dir = Arrays.copyOf(dir, grown);
                cost = Arrays.copyOf(cost, grown);
                closed = Arrays.copyOf(closed, grown);
            }
            gx[size] = x;
            gz[size] = z;
            run[size] = wet;
            parent[size] = from;
            dir[size] = direction;
            cost[size] = total;
            return size++;
        }
    }

    /** 最小堆：存状态号和优先级，同一状态可能进堆多次，出堆时按 closed 跳过旧的。 */
    private static final class Heap {
        private int size;
        private int[] ids = new int[1024];
        private double[] keys = new double[1024];

        boolean isEmpty() {
            return size == 0;
        }

        void push(int id, double key) {
            if (size == ids.length) {
                ids = Arrays.copyOf(ids, size * 2);
                keys = Arrays.copyOf(keys, size * 2);
            }
            int at = size++;
            while (at > 0) {
                int up = (at - 1) / 2;
                if (keys[up] <= key) {
                    break;
                }
                ids[at] = ids[up];
                keys[at] = keys[up];
                at = up;
            }
            ids[at] = id;
            keys[at] = key;
        }

        int pop() {
            int top = ids[0];
            int lastId = ids[--size];
            double lastKey = keys[size];
            int at = 0;
            while (true) {
                int child = at * 2 + 1;
                if (child >= size) {
                    break;
                }
                if (child + 1 < size && keys[child + 1] < keys[child]) {
                    child++;
                }
                if (keys[child] >= lastKey) {
                    break;
                }
                ids[at] = ids[child];
                keys[at] = keys[child];
                at = child;
            }
            ids[at] = lastId;
            keys[at] = lastKey;
            return top;
        }
    }
}
