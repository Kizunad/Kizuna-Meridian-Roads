package dev.kizuna.meridian.roads.town;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * 镇的台地（纯函数，不碰世界；原型，等镇仓建了搬过去）。orch 12-16：镇区顺着原地形分 2–4 级台地，别推成一整块平板；
 * 每间屋垫到它那级台面，台与台之间留坡道或石阶位；镇外沿和原地形接坡，不出悬崖和坑。
 * <p>
 * 做法：
 * <ol>
 *   <li>分区：每一排屋（连排后横巷）按排中间那道屋缝切成东西两半，一半一区；</li>
 *   <li>区高：区里地形（含水面）的中位数；全镇的区高按起伏量化成 1–4 级（起伏小于 {@link #RELIEF} 的档位，
 *       一维最优分段，挖填量最小），区里有水的不低于水面；</li>
 *   <li>十字大街：沿街每格取两边区高的平均，再按「每 {@link #RAMP_RUN} 格最多升降 1 格」做成坡，台与台在大街上由坡接上，
 *       排与排之间的横巷、同排两半之间的屋缝就是石阶位；</li>
 *   <li>山地（orch 12-17 ②）：相邻两区、区和它临的那段大街高差夹到 {@link #STEP} 格以内，来回夹到不再变；
 *       起伏大的地方级数因此多过 {@link #MAX_LEVELS}，成一层层的山城台地；</li>
 *   <li>别的空地（镇边留白）取最近的区或街的高；</li>
 *   <li>镇外一圈（最多 {@link #RING} 格）按每格 1 格的斜坡接回原地面，城门外 {@link #APRON} 格是和门内大街一样高的平台。</li>
 * </ol>
 * 坐标都相对镇西北角；高是绝对 y（地面那一格，屋模板 y=0 压在这一格）。
 */
public final class TownTerrace {
    /** 量化时最多几级台（起伏大的地方夹高差以后会多出来，见 {@link #STEP}）。 */
    public static final int MAX_LEVELS = 4;
    /** 量化档位：区高起伏（第 10 到第 90 百分位）小于第 i 个数就用 i+1 级，都不小于就用 {@link #MAX_LEVELS} 级。 */
    static final int[] RELIEF = {2, 6, 10};
    /** 镇外接坡最远几格。 */
    public static final int RING = 24;
    /** 城门外平台几格长。 */
    public static final int APRON = 8;
    /** 相邻两区、区和它临的大街，高差最多几格（台与台之间砌得起石阶、护坡的高度）。 */
    public static final int STEP = 4;
    /** 夹高差最多来回几轮。 */
    static final int SETTLE_ROUNDS = 64;
    /** 大街坡：每升降 1 格至少走几格。 */
    public static final int RAMP_RUN = 2;
    /** 地形取样间距（格）。 */
    public static final int SAMPLE_STEP = 12;
    /** 区内取中位数的取点间距。 */
    static final int ZONE_STEP = 3;

    private TownTerrace() { }

    /** 地形：相对镇西北角 (x, z) 处的 {地表（含水面）, 水底}，两者不同就是水。 */
    @FunctionalInterface
    public interface Heights {
        int[] at(int x, int z);
    }

    /** 一区：占哪片格、垫到多高；raw 是地形中位数（摸底用）。 */
    public record Zone(TownLayout.Box box, int level, int raw) { }

    /**
     * 整座镇的地（逐格地面高第一次用时算好留着，几个线程同时算也只是重算一遍，结果一样）。
     * <ul>
     * <li>side：边长</li>
     * <li>zones：分区（互不重叠）</li>
     * <li>northSouth、eastWest：南北大街沿 z、东西大街沿 x 逐格的高</li>
     * <li>levels：台面的几级高（从低到高）</li>
     * <li>relief、wet：区高起伏、落水的取样点数（摸底用）</li>
     * </ul>
     */
    public static final class Ground {
        private final int side;
        private final List<Zone> zones;
        private final int[] northSouth;
        private final int[] eastWest;
        private final int[] levels;
        private final int relief;
        private final int wet;
        private volatile int[] field;

        public Ground(int side, List<Zone> zones, int[] northSouth, int[] eastWest, int[] levels, int relief, int wet) {
            this.side = side;
            this.zones = List.copyOf(zones);
            this.northSouth = northSouth.clone();
            this.eastWest = eastWest.clone();
            this.levels = levels.clone();
            this.relief = relief;
            this.wet = wet;
        }

        public int side() {
            return side;
        }

        public List<Zone> zones() {
            return zones;
        }

        public int[] northSouth() {
            return northSouth.clone();
        }

        public int[] eastWest() {
            return eastWest.clone();
        }

        public int[] levels() {
            return levels.clone();
        }

        public int relief() {
            return relief;
        }

        public int wet() {
            return wet;
        }

        /** 镇里 (x, z) 的地面高；越界的按最近的镇边算。 */
        public int at(int x, int z) {
            return field()[Math.clamp(z, 0, side - 1) * side + Math.clamp(x, 0, side - 1)];
        }

        /** 一块地（相对坐标）垫到多高：它中心所在那一区的高。 */
        public int lotLevel(TownLayout.Box lot) {
            return at(lot.cx(), lot.cz());
        }

        /** 镇心十字口的高。 */
        public int center() {
            return at(side / 2, side / 2);
        }

        public int min() {
            return Arrays.stream(field()).min().orElseThrow();
        }

        public int max() {
            return Arrays.stream(field()).max().orElseThrow();
        }

        /**
         * 镇外 (x, z)（相对坐标）接坡的余量：离镇边 d 格的地面可以比镇边高低 slack 格。
         * 城门外大街宽的那一条、{@link #APRON} 格以内余量为 0（平台），平台两边和外头从平台起算。
         */
        public int slack(int x, int z) {
            int dx = x < 0 ? -x : Math.max(0, x - side + 1);
            int dz = z < 0 ? -z : Math.max(0, z - side + 1);
            int d = Math.max(dx, dz);
            int mid = side / 2;
            int half = TownLayout.STREET / 2;
            int best = d;
            if (dx == 0 && dz > 0) {
                best = Math.min(best, Math.max(0, dz - APRON) + Math.max(0, Math.abs(x - mid) - half));
            }
            if (dz == 0 && dx > 0) {
                best = Math.min(best, Math.max(0, dx - APRON) + Math.max(0, Math.abs(z - mid) - half));
            }
            return best;
        }

        /** 离镇边几格（镇里为 0）。 */
        public int outside(int x, int z) {
            int dx = x < 0 ? -x : Math.max(0, x - side + 1);
            int dz = z < 0 ? -z : Math.max(0, z - side + 1);
            return Math.max(dx, dz);
        }

        /** 是不是十字大街（含伸到镇边、城门外平台那一段）。 */
        public boolean street(int x, int z) {
            int mid = side / 2;
            int half = TownLayout.STREET / 2;
            return Math.abs(x - mid) <= half || Math.abs(z - mid) <= half;
        }

        private int[] field() {
            int[] cached = field;
            if (cached == null) {
                cached = buildField(this);
                field = cached;
            }
            return cached;
        }
    }

    /** 平地一块（老做法、手放测试用）：全镇一个高。 */
    public static Ground flat(TownLayout.Plan plan, int y) {
        int side = plan.size().side;
        List<Zone> zones = zones(plan).stream().map(box -> new Zone(box, y, y)).toList();
        int[] line = new int[side];
        Arrays.fill(line, y);
        return new Ground(side, zones, line, line.clone(), new int[] {y}, 0, 0);
    }

    /** 按地形分台。heights 只在这里调，取样约 (side/{@link #SAMPLE_STEP}+1)² 个点。 */
    public static Ground plan(TownLayout.Plan plan, Heights heights) {
        int side = plan.size().side;
        int n = (side - 1) / SAMPLE_STEP + 2;
        int[][] surface = new int[n][n];
        boolean[][] wet = new boolean[n][n];
        int wetCount = 0;
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) {
                int[] h = heights.at(Math.min(side - 1, i * SAMPLE_STEP), Math.min(side - 1, j * SAMPLE_STEP));
                surface[i][j] = h[0];
                wet[i][j] = h[0] > h[1];
                if (wet[i][j]) {
                    wetCount++;
                }
            }
        }
        List<TownLayout.Box> boxes = zones(plan);
        int[] raw = new int[boxes.size()];
        int[] water = new int[boxes.size()];
        long[] weight = new long[boxes.size()];
        for (int k = 0; k < boxes.size(); k++) {
            TownLayout.Box box = boxes.get(k);
            List<Integer> values = new ArrayList<>();
            for (int x = box.x0(); x <= box.x1(); x += ZONE_STEP) {
                for (int z = box.z0(); z <= box.z1(); z += ZONE_STEP) {
                    values.add(interpolate(surface, x, z));
                }
            }
            values.sort(Comparator.naturalOrder());
            raw[k] = values.get(values.size() / 2);
            weight[k] = (long) (box.x1() - box.x0() + 1) * (box.z1() - box.z0() + 1);
            water[k] = Integer.MIN_VALUE;
            int i0 = Math.max(0, Math.floorDiv(box.x0() - SAMPLE_STEP / 2, SAMPLE_STEP) + 1);
            int i1 = Math.min(n - 1, Math.floorDiv(box.x1() + SAMPLE_STEP / 2, SAMPLE_STEP));
            int j0 = Math.max(0, Math.floorDiv(box.z0() - SAMPLE_STEP / 2, SAMPLE_STEP) + 1);
            int j1 = Math.min(n - 1, Math.floorDiv(box.z1() + SAMPLE_STEP / 2, SAMPLE_STEP));
            for (int i = i0; i <= i1; i++) {
                for (int j = j0; j <= j1; j++) {
                    if (wet[i][j]) {
                        water[k] = Math.max(water[k], surface[i][j]);
                    }
                }
            }
        }
        int relief = percentile(raw, weight, 0.9) - percentile(raw, weight, 0.1);
        int count = MAX_LEVELS;
        for (int i = 0; i < RELIEF.length; i++) {
            if (relief < RELIEF[i]) {
                count = i + 1;
                break;
            }
        }
        int[] level = quantize(raw, weight, count);
        for (int k = 0; k < level.length; k++) {
            level[k] = Math.max(level[k], water[k]);
        }
        // 山地（orch 12-17 ②）：分级以后相邻两区、区和它临的大街高差都夹到 STEP 以内，级数可以多过 MAX_LEVELS。
        // 夹的时候台面只取「最低一级 + STEP 的倍数」，台坎都是整 STEP 格，不碎成一格一格的。用不着夹的（缓坡）照量化的级不动。
        List<int[]> pairs = neighbours(boxes);
        Streets streets = streets(side, boxes, level);
        if (steep(side, boxes, level, pairs, streets)) {
            int base = Arrays.stream(level).min().orElseThrow();
            for (int k = 0; k < level.length; k++) {
                level[k] = Math.max(snap(level[k], base), up(water[k], base));
            }
            streets = streets(side, boxes, level);
            for (int round = 0; round < SETTLE_ROUNDS; round++) {
                boolean changed = settleOnStreets(side, boxes, level, water, streets, base);
                changed |= settlePairs(pairs, level, water, base);
                streets = streets(side, boxes, level);
                if (!changed) {
                    break;
                }
            }
        }
        List<Zone> zones = new ArrayList<>();
        java.util.TreeSet<Integer> levels = new java.util.TreeSet<>();
        for (int k = 0; k < boxes.size(); k++) {
            zones.add(new Zone(boxes.get(k), level[k], raw[k]));
            levels.add(level[k]);
        }
        return new Ground(side, zones, streets.northSouth(), streets.eastWest(), levels.stream().mapToInt(Integer::intValue).toArray(),
                relief, wetCount);
    }

    /** 两条大街逐格的高。 */
    record Streets(int[] northSouth, int[] eastWest) { }

    /** 按区高做两条大街：沿街取两边区高的平均，路口钉成同高，再做坡。 */
    static Streets streets(int side, List<TownLayout.Box> boxes, int[] level) {
        List<Zone> zones = new ArrayList<>();
        for (int k = 0; k < boxes.size(); k++) {
            zones.add(new Zone(boxes.get(k), level[k], level[k]));
        }
        int[] northSouth = street(side, zones, true);
        int[] eastWest = street(side, zones, false);
        // 十字口两条街同高：取两条街在路口那几格的平均，钉住后各自重新做坡。
        int mid = side / 2;
        int cross = Math.round((northSouth[mid] + eastWest[mid]) / 2f);
        northSouth = ramp(pin(northSouth, mid, cross));
        eastWest = ramp(pin(eastWest, mid, cross));
        // 做完坡路口可能偏了一两格：两条街都按路口为顶点的坡夹一下，路口整块同高、出路口照样每两格最多升降 1。
        int crossing = northSouth[mid];
        return new Streets(hold(northSouth, mid, crossing), hold(eastWest, mid, crossing));
    }

    /** 相邻（挨着或只隔一格）的两区，下标成对；隔着大街的不算，它们各自和大街比。 */
    public static List<int[]> neighbours(List<TownLayout.Box> boxes) {
        List<int[]> out = new ArrayList<>();
        for (int a = 0; a < boxes.size(); a++) {
            TownLayout.Box grown = grow(boxes.get(a), 2);
            for (int b = a + 1; b < boxes.size(); b++) {
                if (grown.overlaps(boxes.get(b))) {
                    out.add(new int[] {a, b});
                }
            }
        }
        return out;
    }

    private static TownLayout.Box grow(TownLayout.Box box, int by) {
        return new TownLayout.Box(box.x0() - by, box.z0() - by, box.x1() + by, box.z1() + by);
    }

    /**
     * 临街的区：沿它那段临街面，大街最高 hi、最低 lo，区高夹进 [hi−STEP, lo+STEP]（夹不进就取正中）。
     * 「临街」照 {@link #street} 的看法：区离街边 12 格以内。
     */
    static boolean settleOnStreets(int side, List<TownLayout.Box> boxes, int[] level, int[] water, Streets streets, int base) {
        int mid = side / 2;
        int half = TownLayout.STREET / 2;
        boolean changed = false;
        for (int k = 0; k < boxes.size(); k++) {
            TownLayout.Box box = boxes.get(k);
            int lo = Integer.MAX_VALUE;
            int hi = Integer.MIN_VALUE;
            if (box.x1() >= mid - half - 12 && box.x0() <= mid + half + 12) {
                for (int z = Math.max(0, box.z0()); z <= Math.min(side - 1, box.z1()); z++) {
                    lo = Math.min(lo, streets.northSouth()[z]);
                    hi = Math.max(hi, streets.northSouth()[z]);
                }
            }
            if (box.z1() >= mid - half - 12 && box.z0() <= mid + half + 12) {
                for (int x = Math.max(0, box.x0()); x <= Math.min(side - 1, box.x1()); x++) {
                    lo = Math.min(lo, streets.eastWest()[x]);
                    hi = Math.max(hi, streets.eastWest()[x]);
                }
            }
            if (lo > hi) {
                continue;
            }
            int from = hi - STEP;
            int to = lo + STEP;
            int y = snap(from > to ? Math.floorDiv(lo + hi, 2) : Math.clamp(level[k], from, to), base);
            if (y < from && up(from, base) <= to) {
                y = up(from, base);
            } else if (y > to && up(from, base) <= to) {
                y = up(to - STEP + 1, base);
            }
            y = Math.max(y, up(water[k], base));
            if (y != level[k]) {
                level[k] = y;
                changed = true;
            }
        }
        return changed;
    }

    /** 相邻两区差过 STEP 的，高的降一级（有水的不低于水面），还差过就低的升一级；一轮只挪一级，来回几轮夹到位。 */
    static boolean settlePairs(List<int[]> pairs, int[] level, int[] water, int base) {
        boolean changed = false;
        for (int[] pair : pairs) {
            int hi = level[pair[0]] >= level[pair[1]] ? pair[0] : pair[1];
            int lo = hi == pair[0] ? pair[1] : pair[0];
            if (level[hi] - level[lo] <= STEP) {
                continue;
            }
            if (level[hi] - STEP >= up(water[hi], base)) {
                level[hi] -= STEP;
            }
            if (level[hi] - level[lo] > STEP) {
                level[lo] += STEP;
            }
            changed = true;
        }
        return changed;
    }

    /** 有没有相邻两区、或区和它临的大街差过 STEP（要不要夹）。 */
    static boolean steep(int side, List<TownLayout.Box> boxes, int[] level, List<int[]> pairs, Streets streets) {
        for (int[] pair : pairs) {
            if (Math.abs(level[pair[0]] - level[pair[1]]) > STEP) {
                return true;
            }
        }
        int[] probe = level.clone();
        int[] dry = new int[level.length];
        Arrays.fill(dry, Integer.MIN_VALUE);
        settleOnStreets(side, boxes, probe, dry, streets, Integer.MIN_VALUE);
        return !Arrays.equals(probe, level);
    }

    /** 就近落到 base + STEP 的倍数上；base 为 MIN_VALUE 时不落格（只夹）。 */
    static int snap(int y, int base) {
        return base == Integer.MIN_VALUE ? y : base + Math.round((y - base) / (float) STEP) * STEP;
    }

    /** 往上落到 base + STEP 的倍数上（水面用：不低于它）。 */
    static int up(int y, int base) {
        if (base == Integer.MIN_VALUE || y == Integer.MIN_VALUE) {
            return y;
        }
        return base + Math.ceilDiv(y - base, STEP) * STEP;
    }

    /** 分区：每排按排中间那道屋缝切成两半（屋缝和横巷归它挨着的那一半）；一排只有一间的不切。 */
    static List<TownLayout.Box> zones(TownLayout.Plan plan) {
        List<TownLayout.Box> out = new ArrayList<>();
        for (TownLayout.Box row : plan.rows()) {
            List<TownLayout.Lot> lots = plan.lots().stream().filter(lot -> row.contains(lot.box().cx(), lot.box().cz()))
                    .sorted(Comparator.comparingInt(lot -> lot.box().x0())).toList();
            if (lots.size() < 2) {
                out.add(row);
                continue;
            }
            int middle = row.cx();
            int split = -1;
            int best = Integer.MAX_VALUE;
            for (int i = 0; i + 1 < lots.size(); i++) {
                int edge = lots.get(i).box().x1();
                if (Math.abs(edge - middle) < best) {
                    best = Math.abs(edge - middle);
                    split = edge;
                }
            }
            out.add(new TownLayout.Box(row.x0(), row.z0(), split, row.z1()));
            out.add(new TownLayout.Box(split + 1, row.z0(), row.x1(), row.z1()));
        }
        return out;
    }

    /** 大街沿线每格：两边最近的区（各往外看最多 12 格）区高的平均；两边都没有的格子取沿街最近有值的。 */
    static int[] street(int side, List<Zone> zones, boolean northSouth) {
        int mid = side / 2;
        int half = TownLayout.STREET / 2;
        int[] out = new int[side];
        boolean[] set = new boolean[side];
        for (int t = 0; t < side; t++) {
            int sum = 0;
            int count = 0;
            for (int dir : new int[] {-1, 1}) {
                for (int k = half + 1; k <= half + 12; k++) {
                    int u = mid + dir * k;
                    Zone zone = northSouth ? zoneAt(zones, u, t) : zoneAt(zones, t, u);
                    if (zone != null) {
                        sum += zone.level();
                        count++;
                        break;
                    }
                }
            }
            if (count > 0) {
                out[t] = Math.round((float) sum / count);
                set[t] = true;
            }
        }
        fillNearest(out, set);
        return out;
    }

    private static Zone zoneAt(List<Zone> zones, int x, int z) {
        for (Zone zone : zones) {
            if (zone.box().contains(x, z)) {
                return zone;
            }
        }
        return null;
    }

    private static void fillNearest(int[] line, boolean[] set) {
        int any = -1;
        for (int i = 0; i < line.length; i++) {
            if (set[i]) {
                any = i;
                break;
            }
        }
        if (any < 0) {
            return;
        }
        int last = -1;
        for (int i = 0; i < line.length; i++) {
            if (set[i]) {
                last = i;
            } else if (last >= 0) {
                int next = i;
                while (next < line.length && !set[next]) {
                    next++;
                }
                line[i] = next < line.length && next - i < i - last ? line[next] : line[last];
            } else {
                line[i] = line[any];
            }
        }
    }

    /** 路口那几格钉成 value。 */
    private static int[] pin(int[] line, int mid, int value) {
        int[] out = line.clone();
        for (int t = mid - TownLayout.STREET / 2; t <= mid + TownLayout.STREET / 2; t++) {
            out[t] = value;
        }
        return out;
    }

    /** 夹在以路口（mid 前后半条街宽）为顶点、每 {@link #RAMP_RUN} 格放宽 1 格的上下坡里：路口那几格正好是 value。 */
    static int[] hold(int[] line, int mid, int value) {
        int[] out = new int[line.length];
        int half = TownLayout.STREET / 2;
        for (int t = 0; t < line.length; t++) {
            int away = Math.max(0, Math.abs(t - mid) - half);
            int slack = (away + RAMP_RUN - 1) / RAMP_RUN;
            out[t] = Math.clamp(line[t], value - slack, value + slack);
        }
        return out;
    }

    /**
     * 做坡：上包络 min(raw(s) + ⌈|t−s|/RUN⌉) 和下包络 max(raw(s) − ⌈|t−s|/RUN⌉) 取平均，相邻两格最多差 1，
     * 台阶处成一段每 {@link #RAMP_RUN} 格升 1 的坡，坡正中压在原来的台阶上。
     */
    static int[] ramp(int[] raw) {
        int n = raw.length;
        int[] out = new int[n];
        for (int t = 0; t < n; t++) {
            int up = Integer.MAX_VALUE;
            int down = Integer.MIN_VALUE;
            for (int s = 0; s < n; s++) {
                int run = (Math.abs(t - s) + RAMP_RUN - 1) / RAMP_RUN;
                up = Math.min(up, raw[s] + run);
                down = Math.max(down, raw[s] - run);
            }
            out[t] = Math.floorDiv(up + down, 2);
        }
        return out;
    }

    /** 逐格地面高：先区，再大街，剩下的空地按四邻扩散取最近的。 */
    static int[] buildField(Ground ground) {
        int side = ground.side();
        int[] field = new int[side * side];
        boolean[] set = new boolean[side * side];
        for (Zone zone : ground.zones()) {
            TownLayout.Box box = zone.box();
            for (int z = Math.max(0, box.z0()); z <= Math.min(side - 1, box.z1()); z++) {
                for (int x = Math.max(0, box.x0()); x <= Math.min(side - 1, box.x1()); x++) {
                    field[z * side + x] = zone.level();
                    set[z * side + x] = true;
                }
            }
        }
        int mid = side / 2;
        int half = TownLayout.STREET / 2;
        for (int t = 0; t < side; t++) {
            for (int u = mid - half; u <= mid + half; u++) {
                field[t * side + u] = ground.northSouth[t];
                set[t * side + u] = true;
            }
        }
        for (int t = 0; t < side; t++) {
            if (Math.abs(t - mid) <= half) {
                continue;
            }
            for (int u = mid - half; u <= mid + half; u++) {
                field[u * side + t] = ground.eastWest[t];
                set[u * side + t] = true;
            }
        }
        ArrayDeque<Integer> queue = new ArrayDeque<>();
        for (int i = 0; i < field.length; i++) {
            if (set[i]) {
                queue.add(i);
            }
        }
        while (!queue.isEmpty()) {
            int i = queue.poll();
            int x = i % side;
            int z = i / side;
            int[][] next = {{x - 1, z}, {x + 1, z}, {x, z - 1}, {x, z + 1}};
            for (int[] p : next) {
                if (p[0] < 0 || p[1] < 0 || p[0] >= side || p[1] >= side) {
                    continue;
                }
                int j = p[1] * side + p[0];
                if (!set[j]) {
                    set[j] = true;
                    field[j] = field[i];
                    queue.add(j);
                }
            }
        }
        return field;
    }

    /** 取样格上双线性插值。 */
    private static int interpolate(int[][] grid, int x, int z) {
        int n = grid.length;
        double fx = Math.min(n - 1.0, x / (double) SAMPLE_STEP);
        double fz = Math.min(n - 1.0, z / (double) SAMPLE_STEP);
        int i = Math.min(n - 2, (int) fx);
        int j = Math.min(n - 2, (int) fz);
        double ax = fx - i;
        double az = fz - j;
        double v = grid[i][j] * (1 - ax) * (1 - az) + grid[i + 1][j] * ax * (1 - az) + grid[i][j + 1] * (1 - ax) * az
                + grid[i + 1][j + 1] * ax * az;
        return (int) Math.round(v);
    }

    private static int percentile(int[] values, long[] weight, double p) {
        Integer[] order = new Integer[values.length];
        for (int i = 0; i < order.length; i++) {
            order[i] = i;
        }
        Arrays.sort(order, Comparator.comparingInt(i -> values[i]));
        long total = Arrays.stream(weight).sum();
        long acc = 0;
        for (int i : order) {
            acc += weight[i];
            if (acc >= p * total) {
                return values[i];
            }
        }
        return values[order[order.length - 1]];
    }

    /**
     * 一维最优分段：区高从低到高排好，切成 count 段，每段取加权中位数，挖填量（面积 × 高差）总和最小。
     * 返回每区落到的那一级。
     */
    static int[] quantize(int[] raw, long[] weight, int count) {
        int n = raw.length;
        Integer[] order = new Integer[n];
        for (int i = 0; i < n; i++) {
            order[i] = i;
        }
        Arrays.sort(order, Comparator.comparingInt((Integer i) -> raw[i]).thenComparingInt(i -> i));
        int k = Math.min(count, n);
        long[][] cost = new long[n][n];
        int[][] median = new int[n][n];
        for (int a = 0; a < n; a++) {
            for (int b = a; b < n; b++) {
                long total = 0;
                for (int i = a; i <= b; i++) {
                    total += weight[order[i]];
                }
                long acc = 0;
                int m = raw[order[b]];
                for (int i = a; i <= b; i++) {
                    acc += weight[order[i]];
                    if (2 * acc >= total) {
                        m = raw[order[i]];
                        break;
                    }
                }
                long c = 0;
                for (int i = a; i <= b; i++) {
                    c += weight[order[i]] * Math.abs(raw[order[i]] - m);
                }
                cost[a][b] = c;
                median[a][b] = m;
            }
        }
        long[][] best = new long[k + 1][n + 1];
        int[][] cut = new int[k + 1][n + 1];
        for (long[] line : best) {
            Arrays.fill(line, Long.MAX_VALUE / 4);
        }
        best[0][0] = 0;
        for (int g = 1; g <= k; g++) {
            for (int b = 1; b <= n; b++) {
                for (int a = g - 1; a < b; a++) {
                    long c = best[g - 1][a] + cost[a][b - 1];
                    if (c < best[g][b]) {
                        best[g][b] = c;
                        cut[g][b] = a;
                    }
                }
            }
        }
        int[] out = new int[n];
        int b = n;
        for (int g = k; g >= 1; g--) {
            int a = cut[g][b];
            for (int i = a; i < b; i++) {
                out[order[i]] = median[a][b - 1];
            }
            b = a;
        }
        return out;
    }
}
