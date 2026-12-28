package dev.kizuna.meridian.roads.world;

import dev.kizuna.meridian.roads.plan.Bridge;
import dev.kizuna.meridian.roads.plan.BridgeStyle;
import dev.kizuna.meridian.roads.plan.Raster;
import dev.kizuna.meridian.roads.plan.Rect;
import dev.kizuna.meridian.roads.plan.RoadKind;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.storage.TagValueInput;

/**
 * 放一座桥（或一座码头）连同两头的引道，主线程上分份做。
 *
 * <p>桥不在区块生成时放：一座桥跨几块区块，等桥位上的区块都载入了，先整座查一遍，碰上玩家盖的东西、剧情占地或别的建筑就整座不放，
 * 让给桥的那段原路照铺。查过了才动第一格，此后中途卸载、关服，下回接着放完，不会落半座。
 */
final class BridgeJob implements Backfill.Work {
    /** 查、清地打桩、桥身、量引道、铺引道、不放时补回原路、清桥头的树、清悬空的树。 */
    static final int STAGES = 8;
    private static final int CHECK = 0;
    private static final int BASE = 1;
    private static final int BODY = 2;
    private static final int MEASURE = 3;
    private static final int GRADE = 4;
    private static final int RESTORE = 5;
    private static final int TRIM = 6;
    private static final int LOOSE = 7;
    /** 桥头清树：引道接回原路以后再往外清几格。 */
    static final int TIP = 6;
    /** 桥头清树：路面往上清几格；清到树干的，那棵树露在上面的一截也清掉，不留半截悬着。 */
    static final int TIP_HIGH = 4;
    /** 再往外这么多格以内，路面自己那几列垂下来的树叶也清；只清桥本来就要用的区块里的，不为它多等区块。 */
    private static final int TIP_FAR = 24;
    /** 桥门最宽按几格算：石桥、索桥整个桥身就是门，廊桥一类两边还有栏杆和台基。 */
    private static final int GATE = 7;
    /** 门柱在水边往桥里这么多格以内：桥门的高在这一截里量，两侧的树叶也清到这里，门架才露得出来。 */
    private static final int POST = 2;
    /** 桥门前的树最多清到桥头路面以上几格。 */
    private static final int GATE_HIGH = 9;
    /** 记桥身自己的格子，一份记几格。 */
    private static final int READ = 200;
    /** 桥身一份放几格。 */
    private static final int BLOCKS = 4;
    /** 补回原路时，路心上的水不超过这么多格就整幅铺石板过去；再宽的留着断口。 */
    private static final int SCARCE = 12;
    /** 离桥头上下几格内找路牌。 */
    private static final int POST_REACH = 8;
    /** 桥墩最多往下接几格。 */
    private static final int PILE = 48;
    /** 五格以上的石板桥中间立墩。 */
    private static final int SLAB_PIER = 5;
    /** 过水段两头这么多格以内，规划量的水边和真水边可能对不上。 */
    private static final float SHORE = 3;
    /** 老路补桥只动玩家几乎没待过的区块：待满这么多刻（约五分钟）的不补，玩家用泥土、石头搭的东西认不出来。 */
    static final long LIVED_IN = 6000;
    /** 老路在河底铺出的沟，往两边最多找这么远看水面有多高。 */
    private static final int BESIDE = 6;
    /** 石桥碑上的桥名，一座一个，按位置定。 */
    private static final List<String> NAMES = List.of("听涛桥", "落梅桥", "枕流桥", "饮马桥", "望归桥", "渡云桥", "踏月桥", "折柳桥",
            "鸣泉桥", "垂虹桥", "候潮桥", "卧波桥", "问津桥", "惊鸿桥", "濯缨桥", "半山桥", "两宜桥", "回澜桥", "寒汀桥", "过客桥",
            "长亭桥", "石马桥", "双溪桥", "白鹭桥");

    /** 模板占的一列。lowest 是这一列要往下打桩的那格的高，不用打桩为 {@link Integer#MAX_VALUE}。 */
    private static final class Column {
        final int x;
        final int z;
        int bottom = Integer.MAX_VALUE;
        int top = Integer.MIN_VALUE;
        int lowest = Integer.MAX_VALUE;
        BlockState footing;

        Column(int x, int z) {
            this.x = x;
            this.z = z;
        }
    }

    private final Roads roads;
    private final Route route;
    private final Route.Span span;
    private final Bridge bridge;
    private final Rotation rotation;
    private final Set<Long> chunks;
    private final List<BridgeTemplates.Cell> blocks;
    private final List<Column> columns;
    /** 引道的格子；石板桥连桥面也在里面。 */
    private final List<Raster.Cell> cells;
    /** 原路上让给桥的格子。 */
    private final List<Raster.Cell> yielded;
    /** 别的路已经放好的同一座桥，和它的引道占的列：不查、不重铺。 */
    private final Set<Long> twin = new HashSet<>();
    private final Map<Long, Integer> heights = new HashMap<>();
    private final Map<Long, List<BoundingBox>> structures = new HashMap<>();
    private Map<Long, Integer> graded = Map.of();
    private Map<Long, Integer> restored = Map.of();
    private Set<Long> road;
    /** 各条路自己立的牌和桩在哪几列：立在桥位上的拔掉，不当玩家的东西。 */
    private Set<Long> posts;
    /** 桥位上的水窄到用不着桥：补回原路时整幅铺石板过去。 */
    private boolean scarce;
    private int stage;
    private int next;
    /** 清地打桩做到一半的那一列：上面从第几格接着清（0 是清完了），桩从哪一格接着往下打。 */
    private int clearing = 1;
    private int piling = Integer.MAX_VALUE;
    /** 桥面中线底下见到几列水：太少就不是河，不架（{@link BridgeStyle#leastWater}）。 */
    private int water;

    /** 桥头要清树的列；分几回算，算完才有。 */
    private List<Tip> tips;
    private Map<Long, Tip> gathering;
    private List<Long> unread;
    /** 桥身自己的格子（空气不算）：桥头清树认得出哪根木头是桥的。 */
    private final Set<Long> own = new HashSet<>();
    /** 桥门（连门楣上面一格）比桥头路面高几格。 */
    private int gateHigh = TIP_HIGH;
    private Loose loose;
    private final Map<Long, Boolean> lived = new HashMap<>();
    /** 桥头清树不碰的地方：各座桥的桥身、路亭。 */
    private List<Rect> spared;
    /** 桥头这一列清到一半，上面从哪一格接着清。 */
    private int trimming = Integer.MIN_VALUE;

    /** 桥头要清树的一列，和它挨着的那格路面；那格在桥身上的，按桥头路面的高算。gate 是桥门前后和两侧的，清得和门一样高。 */
    record Tip(int x, int z, int roadX, int roadZ, boolean gate) { }

    BridgeJob(Roads roads, Route route, Route.Span span, List<BridgeTemplates.Cell> blocks) {
        this.roads = roads;
        this.route = route;
        this.span = span;
        this.bridge = span.bridge;
        this.rotation = Rotation.values()[bridge.turns()];
        this.chunks = chunks(route, span);
        // 两条路共用一座的，模板只放一次。
        for (RoadIndex.Entry entry : roads.index.all()) {
            for (Route.Span other : entry.route().spans()) {
                if (other != span && other.state == Route.Span.BUILT && other.bridge.samePlace(bridge)) {
                    entry.route().lane(other).values().forEach(list -> list.forEach(cell -> twin.add(Paver.key(cell.x(), cell.z()))));
                }
            }
        }
        boolean shared = !twin.isEmpty();
        this.blocks = shared ? List.of() : blocks;
        this.columns = columns();
        this.cells = cells(bridge, route.kind);
        cells.removeIf(cell -> twin.contains(Paver.key(cell.x(), cell.z())));
        List<Raster.Cell> given = new ArrayList<>();
        route.cells().values().forEach(list -> list.stream().filter(cell -> route.within(bridge, cell.along())).forEach(given::add));
        this.yielded = given;
        this.stage = span.state == Route.Span.BUILDING ? BASE : CHECK;
        if (shared && stage == CHECK) {
            water = bridge.style().leastWater();
        }
    }

    static String stageName(int stage) {
        return switch (stage) {
            case CHECK -> "查桥位";
            case BASE -> "清地打桩";
            case BODY -> "桥身";
            case MEASURE -> "量引道";
            case GRADE -> "铺引道";
            case TRIM -> "清桥头的树";
            case LOOSE -> "清悬空的树";
            default -> "补回原路";
        };
    }

    /** 桥身、引道和让给桥的那段原路落在哪几块区块。 */
    static Set<Long> chunks(Route route, Route.Span span) {
        Set<Long> known = span.chunks;
        if (known != null) {
            return known;
        }
        Bridge bridge = span.bridge;
        Set<Long> chunks = new HashSet<>(Raster.cells(bridge.line(), route.kind).keySet());
        route.cells().forEach((chunk, cells) -> {
            if (cells.stream().anyMatch(cell -> route.within(bridge, cell.along()))) {
                chunks.add(chunk);
            }
        });
        List<Tip> tips = tips(route, bridge);
        tips.forEach(tip -> chunks.add(Raster.chunk(tip.x() >> 4, tip.z() >> 4)));
        if (bridge.templated()) {
            Rect box = bridge.box();
            for (int cx = box.minX() >> 4; cx <= box.maxX() >> 4; cx++) {
                for (int cz = box.minZ() >> 4; cz <= box.maxZ() >> 4; cz++) {
                    chunks.add(Raster.chunk(cx, cz));
                }
            }
        }
        span.tips = tips;
        span.chunks = Set.copyOf(chunks);
        return span.chunks;
    }

    /**
     * 桥头要清树的列：两头的引道、再往外 {@link #TIP} 格原路，连同两边各一格；桥门正前方 {@link #TIP} 格和桥门两侧
     * （路常从侧面拐上桥，那几列不在路上）。桥身占的不算。
     */
    static List<Tip> tips(Route route, Bridge bridge) {
        List<Raster.Cell> road = new ArrayList<>();
        Raster.cells(bridge.line(), route.kind).values().forEach(list -> list.stream()
                .filter(cell -> bridge.outside(cell.along()) > 0).forEach(road::add));
        route.cells().values().forEach(list -> list.stream().filter(cell -> route.beside(bridge, cell.along(), TIP)).forEach(road::add));
        Map<Long, Tip> found = new LinkedHashMap<>();
        // 路面上的列先记自己，两边的再记挨着的路面。
        road.forEach(cell -> found.putIfAbsent(Paver.key(cell.x(), cell.z()), new Tip(cell.x(), cell.z(), cell.x(), cell.z(), false)));
        for (Raster.Cell cell : road) {
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    int x = cell.x() + dx;
                    int z = cell.z() + dz;
                    found.putIfAbsent(Paver.key(x, z), new Tip(x, z, cell.x(), cell.z(), false));
                }
            }
        }
        if (bridge.templated()) {
            gates(route.kind, bridge).forEach(tip -> found.put(Paver.key(tip.x(), tip.z()), tip));
            Rect box = bridge.box();
            found.values().removeIf(tip -> box.contains(tip.x(), tip.z()));
        }
        return List.copyOf(found.values());
    }

    /** 桥门正前方和两侧的列，宽是桥门（或路）左右各多一格。码头只有靠岸那一头。 */
    private static List<Tip> gates(RoadKind kind, Bridge bridge) {
        BridgeStyle style = bridge.style();
        int half = Math.max((kind.width() - 1) / 2, Math.min(style.breadth, GATE) / 2) + 1;
        List<Tip> found = new ArrayList<>();
        for (int a = -TIP; a < style.length + TIP; a++) {
            boolean near = a <= style.from + POST;
            if (!near && (style == BridgeStyle.FERRY || a < style.to - POST)) {
                continue;
            }
            int[] road = bridge.column(near ? 0 : style.length - 1, style.lane);
            for (int c = style.lane - half; c <= style.lane + half; c++) {
                int[] at = bridge.column(a, c);
                found.add(new Tip(at[0], at[1], road[0], road[1], true));
            }
        }
        return found;
    }

    /**
     * 清树的全部列：{@link #tips} 之外，再加远一点的路面自己那几列，限在桥要用的区块里；还有桥门底下的，伸进门架里的树叶也清。
     * 整条路的格子很多，一回只理一块区块。
     */
    private void gather() {
        if (gathering == null) {
            gathering = new LinkedHashMap<>();
            unread = new ArrayList<>(chunks);
            List<Tip> near = span.tips != null ? span.tips : tips(route, bridge);
            near.forEach(tip -> gathering.put(Paver.key(tip.x(), tip.z()), tip));
        } else if (!unread.isEmpty()) {
            for (Raster.Cell cell : route.cells().getOrDefault(unread.removeLast(), List.of())) {
                if (route.beside(bridge, cell.along(), TIP_FAR) && !route.yielded(cell.along())) {
                    gathering.putIfAbsent(Paver.key(cell.x(), cell.z()), new Tip(cell.x(), cell.z(), cell.x(), cell.z(), false));
                }
            }
        } else if (next < blocks.size()) {
            BridgeStyle style = bridge.style();
            for (int i = 0; i < READ && next < blocks.size(); i++) {
                BridgeTemplates.Cell cell = blocks.get(next++);
                if (!cell.state().isAir()) {
                    int[] at = bridge.place(cell.x(), cell.z());
                    own.add(BlockPos.asLong(at[0], bridge.y() + cell.y(), at[1]));
                    int a = style.lengthwise ? cell.x() : cell.z();
                    if (a <= style.from + POST || style != BridgeStyle.FERRY && a >= style.to - POST) {
                        gateHigh = Math.clamp(bridge.y() + cell.y() - bridge.deck() + 1, gateHigh, GATE_HIGH);
                    }
                }
            }
        } else {
            spared = spared();
            for (Column column : columns) {
                int a = bridge.style().lengthwise ? along(column)[0] : along(column)[1];
                if (a <= bridge.style().from + POST || bridge.style() != BridgeStyle.FERRY && a >= bridge.style().to - POST) {
                    gathering.put(Paver.key(column.x, column.z), new Tip(column.x, column.z, column.x, column.z, true));
                }
            }
            tips = List.copyOf(gathering.values());
            gathering = null;
            next = 0;
        }
    }

    /** 世界里的一列是模板里的哪一列（{@link Bridge#place} 反过来）。 */
    private int[] along(Column column) {
        int dx = column.x - bridge.x();
        int dz = column.z - bridge.z();
        return switch (bridge.turns() & 3) {
            case 1 -> new int[] {dz, -dx};
            case 2 -> new int[] {-dx, -dz};
            case 3 -> new int[] {-dz, dx};
            default -> new int[] {dx, dz};
        };
    }

    /** 这些列连同四周各一格：树干在路上叫铺路砍断了，横枝从旁边那一格起。 */
    private static List<int[]> around(List<Tip> tips) {
        Map<Long, int[]> found = new LinkedHashMap<>();
        for (Tip tip : tips) {
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    found.putIfAbsent(Paver.key(tip.x() + dx, tip.z() + dz), new int[] {tip.x() + dx, tip.z() + dz});
                }
            }
        }
        return List.copyOf(found.values());
    }

    /** 清悬空的树时绕开的：桥和路亭自己的木头、剧情占地、别的建筑、玩家待过的区块。 */
    private final class Untouched implements Loose.Bounds {
        private final List<Rect> others = spared.stream().filter(box -> !bridge.templated() || !box.equals(bridge.box())).toList();

        @Override
        public boolean aside(int x, int y, int z) {
            if (bridge.templated() && bridge.box().contains(x, z) && (blocks.isEmpty() || y <= bridge.deck() || own.contains(BlockPos.asLong(x, y, z)))) {
                return true;
            }
            for (Rect box : others) {
                if (box.contains(x, z)) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public boolean shut(ServerLevel level, int x, int z) {
            return roads.keepout().blocks(x, z) || Keepout.inStructure(structures(level, x, z), x, bridge.templated() ? bridge.deck()
                    : Paver.ground(level, x, z), z) || lived.computeIfAbsent(Raster.chunk(x >> 4, z >> 4), chunk -> livedIn(level, Set.of(chunk)));
        }
    }

    /** 引道的格子：桥上那一段归模板，不算。 */
    private static List<Raster.Cell> cells(Bridge bridge, RoadKind kind) {
        List<Raster.Cell> cells = new ArrayList<>();
        Raster.cells(bridge.line(), kind).values().forEach(cells::addAll);
        if (bridge.templated()) {
            Rect box = bridge.box();
            cells.removeIf(cell -> box.contains(cell.x(), cell.z()) || bridge.style() != BridgeStyle.FERRY && bridge.outside(cell.along()) == 0);
        }
        return cells;
    }

    private List<Column> columns() {
        Map<Long, Column> found = new LinkedHashMap<>();
        for (BridgeTemplates.Cell cell : blocks) {
            int[] at = bridge.place(cell.x(), cell.z());
            Column column = found.computeIfAbsent(Paver.key(at[0], at[1]), unused -> new Column(at[0], at[1]));
            int y = bridge.y() + cell.y();
            column.bottom = Math.min(column.bottom, y);
            column.top = Math.max(column.top, y);
            if (cell.y() <= bridge.style().ground && !cell.state().isAir() && y < column.lowest) {
                column.lowest = y;
                column.footing = cell.state();
            }
        }
        return List.copyOf(found.values());
    }

    @Override
    public String name() {
        return route.id + "#" + bridge.first();
    }

    @Override
    public Route route() {
        return route;
    }

    @Override
    public int stage() {
        return Paver.Job.STAGES + stage;
    }

    @Override
    public boolean loaded(ServerLevel level) {
        return ready(level, chunks);
    }

    static boolean ready(ServerLevel level, Set<Long> chunks) {
        return chunks.stream().allMatch(chunk -> level.getChunkSource().getChunkNow(Raster.chunkX(chunk), Raster.chunkZ(chunk)) != null);
    }

    @Override
    public boolean step(ServerLevel level) {
        switch (stage) {
            case CHECK -> check(level);
            case BASE -> {
                // 老存档的路在河底铺过一条沟，先把水填回去。
                int trench = span.late ? yielded.size() : 0;
                if (next < trench) {
                    refill(level, yielded.get(next++));
                } else if (next < trench + columns.size()) {
                    if (base(level, columns.get(next - trench))) {
                        next++;
                    }
                } else if (next < trench + columns.size() + cells.size()) {
                    Raster.Cell cell = cells.get(next++ - trench - columns.size());
                    unpost(level, cell.x(), cell.z());
                } else {
                    advance(BODY);
                }
            }
            case BODY -> {
                for (int i = 0; i < BLOCKS && next < blocks.size(); i++) {
                    place(level, blocks.get(next++));
                }
                if (next >= blocks.size()) {
                    advance(MEASURE);
                }
            }
            case MEASURE -> {
                if (next < cells.size()) {
                    Raster.Cell cell = cells.get(next++);
                    heights.put(Paver.key(cell.x(), cell.z()), Paver.ground(level, cell.x(), cell.z()));
                } else {
                    graded = grade(level);
                    advance(GRADE);
                }
            }
            case GRADE -> {
                if (next < cells.size()) {
                    pave(level, cells.get(next++));
                } else {
                    advance(TRIM);
                }
            }
            case TRIM -> {
                if (tips == null) {
                    gather();
                } else if (next < tips.size()) {
                    if (trim(level, tips.get(next))) {
                        next++;
                    }
                } else {
                    advance(LOOSE);
                }
            }
            case LOOSE -> {
                if (loose == null) {
                    loose = new Loose(new Untouched(), around(tips));
                } else if (loose.step(level)) {
                    span.tips = null;
                    span.state = Route.Span.BUILT;
                    return true;
                }
            }
            default -> {
                // 让出来的那段原路照铺：先量一遍，再逐格铺。
                if (next < yielded.size()) {
                    Raster.Cell cell = yielded.get(next++);
                    heights.put(Paver.key(cell.x(), cell.z()), Paver.ground(level, cell.x(), cell.z()));
                    if (next == yielded.size()) {
                        scarce = yielded.stream().filter(it -> it.center() && fluid(level.getBlockState(
                                new BlockPos(it.x(), heights.get(Paver.key(it.x(), it.z())), it.z())))).count() <= SCARCE;
                        restored = Paver.decked(level, route, yielded, Paver.filled(yielded, heights), heights, scarce);
                    }
                } else if (next < 2 * yielded.size()) {
                    Raster.Cell cell = yielded.get(next++ - yielded.size());
                    if (route.paved.contains(Raster.chunk(cell.x() >> 4, cell.z() >> 4))) {
                        Paver.cell(level, route, cell, restored, Backfill.FLAGS, roads.keepout(),
                                structures(level, cell.x(), cell.z()), scarce);
                    }
                } else {
                    // 补完才记「不放」：补到一半区块卸了，下回载入重新查、接着补。
                    span.state = Route.Span.REFUSED;
                    return true;
                }
            }
        }
        return false;
    }

    private void advance(int to) {
        stage = to;
        next = 0;
        if (to == RESTORE) {
            heights.clear();
        }
    }

    @Override
    public boolean finished(RoadStats stats) {
        (span.state == Route.Span.BUILT ? stats.bridgesBuilt : stats.bridgesRefused).incrementAndGet();
        return true;
    }

    /** 一份查一列：先查桥身占的，再查引道，最后查让出来的原路（玩家自己在断口上搭的桥多半顺着它）。 */
    private void check(ServerLevel level) {
        if (road == null) {
            if (span.late && livedIn(level, chunks)) {
                refuse("玩家在这几块区块里待过，老路不补桥");
                return;
            }
            road = new HashSet<>();
            for (long chunk : chunks) {
                roads.index.at(chunk).forEach(entry -> entry.route().cells().getOrDefault(chunk, List.of())
                        .forEach(cell -> road.add(Paver.key(cell.x(), cell.z()))));
            }
            posts = posts();
        }
        int at = next++;
        String trouble;
        if (at < columns.size()) {
            trouble = trouble(level, columns.get(at));
        } else if (at < columns.size() + cells.size()) {
            Raster.Cell cell = cells.get(at - columns.size());
            int ground = Paver.ground(level, cell.x(), cell.z());
            if (!bridge.templated()) {
                water += fluid(level.getBlockState(new BlockPos(cell.x(), ground, cell.z()))) ? 1 : 0;
            }
            int target = bridge.graded(ground, bridge.outside(cell.along()));
            trouble = trouble(level, cell.x(), cell.z(), Math.min(target, ground), ground);
        } else if (at < columns.size() + cells.size() + yielded.size()) {
            trouble = crossed(level, yielded.get(at - columns.size() - cells.size()));
        } else if (water < bridge.style().leastWater()) {
            trouble = "桥位上没有水，或水太窄（中线上 " + water + " 格）";
        } else {
            span.state = Route.Span.BUILDING;
            // 马上标脏：不存下「正在放」，放到一半关服，重进会撞上自己放的半座。
            RoadIndex.Entry entry = roads.index.byId(route.id);
            if (entry != null) {
                entry.owner().setDirty();
            }
            advance(BASE);
            return;
        }
        if (trouble != null) {
            refuse(trouble);
        }
    }

    /** 这几块（都已载入）里有没有玩家待够 {@link #LIVED_IN} 的。 */
    static boolean livedIn(ServerLevel level, Set<Long> chunks) {
        return chunks.stream().map(chunk -> level.getChunkSource().getChunkNow(Raster.chunkX(chunk), Raster.chunkZ(chunk)))
                .anyMatch(chunk -> chunk != null && chunk.getInhabitedTime() >= LIVED_IN);
    }

    /** 整座不放，去补回让出来的原路；老路没让过，不用补。 */
    private void refuse(String trouble) {
        Roads.LOGGER.info("铺路：{} 在 {} 的桥（{}）不放：{}", route.id, bridge.line().getFirst()[0] + "," + bridge.line().getFirst()[1],
                bridge.style(), trouble);
        advance(RESTORE);
        if (span.late) {
            next = 2 * yielded.size();
        }
    }

    private String trouble(ServerLevel level, Column column) {
        int[] lane = bridge.style().lengthwise ? new int[] {0, bridge.style().lane} : new int[] {bridge.style().lane, 0};
        int[] zero = bridge.place(lane[0], lane[1]);
        boolean center = bridge.turns() % 2 == 0 == bridge.style().lengthwise ? column.z == zero[1] : column.x == zero[0];
        int ground = Paver.ground(level, column.x, column.z);
        if (center && fluid(level.getBlockState(new BlockPos(column.x, ground, column.z)))) {
            water++;
        }
        return trouble(level, column.x, column.z, Math.min(column.bottom, bridge.deck()), Math.max(column.top, ground));
    }

    /** 这一列从 low 到 high 有没有不许动的东西；没有为 null。 */
    private String trouble(ServerLevel level, int x, int z, int low, int high) {
        if (roads.keepout().blocks(x, z)) {
            return x + "," + z + " 是剧情占地";
        }
        if (Keepout.inStructure(structures(level, x, z), x, bridge.deck(), z)) {
            return x + "," + z + " 是别的建筑";
        }
        boolean paved = road.contains(Paver.key(x, z));
        BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
        for (int y = low; y <= high; y++) {
            BlockState state = level.getBlockState(at.set(x, y, z));
            if (!wild(state) && !(paved && (ours(state) || state == Paver.plank(x, z))) && !(post(state) && posts.contains(Paver.key(x, z)))) {
                return x + "," + y + "," + z + " 有 " + state.getBlock().getName().getString();
            }
        }
        return null;
    }

    /** 让出来的原路，水面中间那一截上有没有别人搭的桥。 */
    private String crossed(ServerLevel level, Raster.Cell cell) {
        if (route.crossingWidth(cell.along() - SHORE) <= BridgeStyle.SLAB_WIDEST || route.crossingWidth(cell.along() + SHORE) <= BridgeStyle.SLAB_WIDEST) {
            return null;
        }
        if (!twin.isEmpty() && (bridge.box().contains(cell.x(), cell.z()) || twin.contains(Paver.key(cell.x(), cell.z())))) {
            return null;
        }
        int ground = Paver.ground(level, cell.x(), cell.z());
        BlockState state = level.getBlockState(new BlockPos(cell.x(), ground, cell.z()));
        if (span.late && trench(level, cell) > Integer.MIN_VALUE) {
            water += cell.center() ? 1 : 0;
            return null;
        }
        return wild(state) ? null : cell.x() + "," + ground + "," + cell.z() + " 水面上已经有 " + state.getBlock().getName().getString();
    }

    /**
     * 0.1.1 的路过水时铺在河底，还清掉了上面四格水：这一格是不是这样的沟。
     * 是就返回两边的水面有多高，不是为 {@link Integer#MIN_VALUE}。
     */
    private int trench(ServerLevel level, Raster.Cell cell) {
        if (route.crossingWidth(cell.along()) == 0) {
            return Integer.MIN_VALUE;
        }
        int bed = bed(level, cell.x(), cell.z());
        BlockState floor = level.getBlockState(new BlockPos(cell.x(), bed, cell.z()));
        if (!ours(floor) && !floor.is(Blocks.GRAVEL) && !floor.is(Blocks.COARSE_DIRT)) {
            return Integer.MIN_VALUE;
        }
        int surface = Integer.MIN_VALUE;
        for (int[] side : Paver.SIDES) {
            for (int away = 0; away <= BESIDE; away++) {
                int x = cell.x() + side[0] * away;
                int z = cell.z() + side[1] * away;
                if (!chunks.contains(Raster.chunk(x >> 4, z >> 4))) {
                    break;
                }
                int ground = Paver.ground(level, x, z);
                if (level.getFluidState(new BlockPos(x, ground, z)).isSource()) {
                    surface = Math.max(surface, ground);
                }
            }
        }
        if (surface <= bed) {
            return Integer.MIN_VALUE;
        }
        for (int y = bed + 1; y <= surface; y++) {
            if (drained(level.getBlockState(new BlockPos(cell.x(), y, cell.z())))) {
                return surface;
            }
        }
        return Integer.MIN_VALUE;
    }

    /** 水该在却不在的一格：空的、淌进来的、路自己铺的半砖。 */
    private static boolean drained(BlockState state) {
        return state.isAir() || state.getBlock() instanceof LiquidBlock && !state.getFluidState().isSource() || Paver.ownSlab(state);
    }

    /** 从地面往下穿过水、空气，到河底。 */
    private static int bed(ServerLevel level, int x, int z) {
        int top = Paver.ground(level, x, z);
        BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
        for (int y = top; y > top - PILE; y--) {
            BlockState state = level.getBlockState(at.set(x, y, z));
            if (!state.isAir() && state.getFluidState().isEmpty() && !Paver.ownSlab(state)) {
                return y;
            }
        }
        return top;
    }

    /** 把沟里的水填回到和两边一样高。 */
    private void refill(ServerLevel level, Raster.Cell cell) {
        int surface = trench(level, cell);
        for (int y = bed(level, cell.x(), cell.z()) + 1; y <= surface; y++) {
            BlockPos at = new BlockPos(cell.x(), y, cell.z());
            if (drained(level.getBlockState(at))) {
                level.setBlock(at, Blocks.WATER.defaultBlockState(), Backfill.FLAGS);
            }
        }
    }

    private List<BoundingBox> structures(ServerLevel level, int x, int z) {
        return structures.computeIfAbsent(Raster.chunk(x >> 4, z >> 4), chunk -> Keepout.structures(level, chunk));
    }

    private static boolean fluid(BlockState state) {
        return !state.getFluidState().isEmpty() || state.is(BlockTags.ICE);
    }

    /** 野地里本来就有的：空气、水、冰、草木、天然地面。去过皮的木头、木块是人放的。 */
    static boolean wild(BlockState state) {
        if (state.is(BlockTags.LOGS)) {
            String name = state.getBlock().getDescriptionId();
            return !name.contains("stripped") && !name.endsWith("_wood");
        }
        return state.isAir() || state.getBlock() instanceof LiquidBlock || state.is(BlockTags.ICE) || state.is(BlockTags.REPLACEABLE) || Paver.vegetation(state)
                || Paver.natural(state) || state.is(Blocks.SUGAR_CANE) || state.is(Blocks.KELP) || state.is(Blocks.KELP_PLANT)
                || state.is(Blocks.LILY_PAD) || state.is(Blocks.BAMBOO) || state.is(Blocks.CACTUS) || state.is(Blocks.PUMPKIN)
                || state.is(Blocks.MELON) || state.is(Blocks.BEE_NEST) || state.is(Blocks.RED_MUSHROOM_BLOCK)
                || state.is(Blocks.BROWN_MUSHROOM_BLOCK) || state.is(Blocks.MUSHROOM_STEM) || state.is(Blocks.MANGROVE_ROOTS)
                || state.is(Blocks.MUDDY_MANGROVE_ROOTS) || state.is(Blocks.MOSS_CARPET) || state.is(Blocks.MAGMA_BLOCK)
                || state.is(Blocks.CALCITE);
    }

    /** 铺路自己放过的。 */
    private static boolean ours(BlockState state) {
        return state.is(Blocks.COBBLESTONE) || state.is(Blocks.MOSSY_COBBLESTONE) || state.is(Blocks.DIRT_PATH)
                || state.is(Blocks.ROOTED_DIRT) || state.is(Blocks.COBBLESTONE_SLAB) || state.is(Blocks.MOSSY_COBBLESTONE_SLAB);
    }

    /**
     * 一列：头顶的树清掉，桥墩、桥头往下接到实地。水里只有桥墩这几列会动，别的水格不碰。
     * 高树、深水的一列要动几十格，一回只动 {@link #BLOCKS} 格左右，这一列做完返回 true。
     */
    private boolean base(ServerLevel level, Column column) {
        if (clearing > 0) {
            if (clearing == 1) {
                unpost(level, column.x, column.z);
            }
            clearing = Paver.clearAbove(level, new BlockPos(column.x, Math.max(bridge.deck(), column.bottom), column.z), Backfill.FLAGS,
                    clearing, BLOCKS);
            if (clearing > 0 || column.lowest < Integer.MAX_VALUE) {
                return false;
            }
        } else {
            int top = column.lowest - 1;
            int from = Math.min(piling, top);
            piling = pile(level, column.x, from, column.z, footing(column), Math.min(BLOCKS, PILE - (top - from)));
            if (piling < from && top - piling < PILE) {
                return false;
            }
        }
        clearing = 1;
        piling = Integer.MAX_VALUE;
        return true;
    }

    private List<Rect> spared() {
        Set<Rect> found = new HashSet<>();
        for (long chunk : chunks) {
            for (RoadIndex.Entry entry : roads.index.at(chunk)) {
                entry.route().spans().stream().filter(it -> it.bridge.templated() && it.state != Route.Span.REFUSED)
                        .forEach(it -> found.add(it.bridge.box()));
                entry.route().pavilion.map(Waysides::pavilionBox)
                        .ifPresent(box -> found.add(new Rect(box.minX(), box.minZ(), box.maxX(), box.maxZ())));
            }
        }
        return List.copyOf(found);
    }

    /**
     * 桥头一列：路面往上 {@link #TIP_HIGH} 格里的树干、树叶清掉（桥门前后和两侧的，清到门楣上面一格），别的方块不动。
     * 剧情占地、别的建筑、玩家待过的区块不碰。一回只动几格，这一列做完返回 true。
     */
    private boolean trim(ServerLevel level, Tip tip) {
        BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
        if (bridge.templated() && bridge.box().contains(tip.x(), tip.z())) {
            // 桥门底下、门楣上面：伸进来的树叶清掉，桥自己的木头不动。
            for (int y = bridge.deck() + 1; y <= bridge.deck() + gateHigh; y++) {
                BlockState state = level.getBlockState(at.set(tip.x(), y, tip.z()));
                if (tree(state) && !own.contains(at.asLong())) {
                    fell(level, at, state);
                }
            }
            return true;
        }
        if (trimming == Integer.MIN_VALUE) {
            int high = tip.gate() ? gateHigh : TIP_HIGH;
            int road = bridge.templated() && bridge.box().contains(tip.roadX(), tip.roadZ()) ? bridge.deck()
                    : Paver.ground(level, tip.roadX(), tip.roadZ());
            int ground = Paver.ground(level, tip.x(), tip.z());
            if (ground > road + high || spared.stream().anyMatch(box -> box.contains(tip.x(), tip.z()))
                    || roads.keepout().blocks(tip.x(), tip.z()) || Keepout.inStructure(structures(level, tip.x(), tip.z()), tip.x(), road, tip.z())
                    || livedIn(level, Set.of(Raster.chunk(tip.x() >> 4, tip.z() >> 4)))) {
                return true;
            }
            // 路边低下去的，从路面那一层起；高上来的，从它自己的地面起。桥门前的清到门楣上面一格。
            int top = tip.gate() ? Math.max(ground + TIP_HIGH, road + high) : Math.max(ground, road) + TIP_HIGH;
            boolean trunk = false;
            for (int y = Math.max(ground + 1, road); y <= top; y++) {
                BlockState state = level.getBlockState(at.set(tip.x(), y, tip.z()));
                if (tree(state)) {
                    trunk = state.is(BlockTags.LOGS);
                    fell(level, at, state);
                } else {
                    trunk = false;
                }
            }
            if (!trunk) {
                return true;
            }
            trimming = top + 1;
            return false;
        }
        for (int i = 0; i < BLOCKS; i++, trimming++) {
            BlockState state = level.getBlockState(at.set(tip.x(), trimming, tip.z()));
            if (!state.is(BlockTags.LOGS) || !tree(state)) {
                trimming = Integer.MIN_VALUE;
                return true;
            }
            fell(level, at, state);
        }
        return false;
    }

    /** 野生的树干、树叶：去过皮的、六面树皮的木头和手放的树叶（不会枯的）是人放的，不算。 */
    static boolean tree(BlockState state) {
        return state.is(BlockTags.LOGS) && wild(state)
                || state.is(BlockTags.LEAVES) && !state.getOptionalValue(BlockStateProperties.PERSISTENT).orElse(false);
    }

    /** 清掉一格树；泡在水里的留下水。 */
    static void fell(ServerLevel level, BlockPos at, BlockState state) {
        level.setBlock(at, state.getFluidState().createLegacyBlock(), Backfill.FLAGS);
    }

    /** 桥位所在的几块区块里，各条路立牌的列。 */
    private Set<Long> posts() {
        Set<Long> found = new HashSet<>();
        for (long chunk : chunks) {
            for (RoadIndex.Entry entry : roads.index.at(chunk)) {
                for (Waysides.Sign sign : entry.route().signs()) {
                    found.add(Paver.key(sign.x(), sign.z()));
                    found.add(Paver.key(sign.postX(), sign.postZ()));
                }
            }
        }
        return found;
    }

    /** 路自己立的指路牌、里程牌用的方块。 */
    private static boolean post(BlockState state) {
        return state.is(Blocks.SPRUCE_SIGN) || state.is(Blocks.OAK_WALL_SIGN) || state.is(Blocks.STRIPPED_OAK_LOG);
    }

    /** 立在桥位上的路牌拔掉：从上往下，挂牌先于桩，不掉东西。 */
    private void unpost(ServerLevel level, int x, int z) {
        if (posts == null) {
            posts = posts();
        }
        if (!posts.contains(Paver.key(x, z))) {
            return;
        }
        for (int y = bridge.deck() + POST_REACH; y >= bridge.deck() - POST_REACH; y--) {
            BlockPos at = new BlockPos(x, y, z);
            if (post(level.getBlockState(at))) {
                level.setBlock(at, Blocks.AIR.defaultBlockState(), Backfill.FLAGS);
            }
        }
    }

    private static void pile(ServerLevel level, int x, int top, int z, BlockState with) {
        pile(level, x, top, z, with, PILE);
    }

    /** 从 top 往下打桩，最多 most 格。返回接着该打哪一格；碰到实地、打完了返回 top。 */
    private static int pile(ServerLevel level, int x, int top, int z, BlockState with, int most) {
        BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
        for (int y = top; y > top - most; y--) {
            BlockState state = level.getBlockState(at.set(x, y, z));
            boolean open = state.isAir() || state.getBlock() instanceof LiquidBlock || Paver.vegetation(state) || state.is(BlockTags.ICE)
                    || state.is(BlockTags.REPLACEABLE)
                    || state.is(Blocks.KELP) || state.is(Blocks.KELP_PLANT);
            if (!open) {
                return top;
            }
            level.setBlock(at, with, Backfill.FLAGS);
        }
        return top - most;
    }

    /** 桩用什么：木桩接木桩，土接土，别的用圆石。 */
    private BlockState footing(Column column) {
        BlockState base = column.footing;
        if (base.getBlock() instanceof RotatedPillarBlock && base.is(BlockTags.LOGS)) {
            return base.rotate(rotation);
        }
        if (Paver.natural(base)) {
            return Blocks.DIRT.defaultBlockState();
        }
        return stone(column.x, column.z);
    }

    private static BlockState stone(int x, int z) {
        return Paver.hash(x, z) % 3 == 0 ? Blocks.MOSSY_COBBLESTONE.defaultBlockState() : Blocks.COBBLESTONE.defaultBlockState();
    }

    private void place(ServerLevel level, BridgeTemplates.Cell cell) {
        int[] column = bridge.place(cell.x(), cell.z());
        BlockPos at = new BlockPos(column[0], bridge.y() + cell.y(), column[1]);
        BlockState state = cell.state().rotate(rotation);
        BlockState old = level.getBlockState(at);
        if (state.isAir() && (old.isAir() || !old.getFluidState().isEmpty())) {
            return;
        }
        if (state.hasProperty(BlockStateProperties.WATERLOGGED)) {
            state = state.setValue(BlockStateProperties.WATERLOGGED, old.getFluidState().isSource()
                    && old.getFluidState().is(net.minecraft.tags.FluidTags.WATER));
        }
        level.setBlock(at, state, Backfill.FLAGS);
        if (cell.nbt() == null) {
            return;
        }
        // 逐格放的模板，方块实体的内容要自己装回去。
        BlockEntity entity = level.getBlockEntity(at);
        if (entity == null) {
            return;
        }
        entity.loadWithComponents(TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), cell.nbt()));
        entity.setChanged();
        if (entity instanceof SignBlockEntity && (bridge.style() == BridgeStyle.STONE || bridge.style() == BridgeStyle.STONE_LONG)) {
            // 模板碑上刻的都是同一个名字，路上不止一座，各取各的。
            Paver.write(level, at, List.of("", NAMES.get(Paver.hash(bridge.x(), bridge.z()) % NAMES.size()), "", ""), false);
        } else {
            level.sendBlockUpdated(at, state, state, Block.UPDATE_CLIENTS);
        }
    }

    /** 引道各格修成多高：离桥头近的跟桥头，远的跟地形；再削到相邻两格最多差一格。 */
    private Map<Long, Integer> grade(ServerLevel level) {
        Map<Long, Integer> made = new HashMap<>();
        for (Raster.Cell cell : cells) {
            long key = Paver.key(cell.x(), cell.z());
            int ground = heights.get(key);
            double outside = bridge.outside(cell.along());
            boolean wet = fluid(level.getBlockState(new BlockPos(cell.x(), ground, cell.z())));
            // 水上的格子垫在水面上一格，不填水。
            made.put(key, bridge.graded(wet ? ground + 1 : ground, outside));
            if (wet && made.get(key) <= ground) {
                made.put(key, ground + 1);
            }
        }
        boolean changed = true;
        for (int round = 0; round < 16 && changed; round++) {
            changed = false;
            for (Raster.Cell cell : cells) {
                long key = Paver.key(cell.x(), cell.z());
                for (int[] side : Paver.SIDES) {
                    Integer other = made.get(Paver.key(cell.x() + side[0], cell.z() + side[1]));
                    if (other != null && made.get(key) > other + 1) {
                        made.put(key, other + 1);
                        changed = true;
                    }
                }
            }
        }
        return made;
    }

    private void pave(ServerLevel level, Raster.Cell cell) {
        int x = cell.x();
        int z = cell.z();
        long key = Paver.key(x, z);
        int ground = heights.get(key);
        int y = graded.get(key);
        BlockPos at = new BlockPos(x, y, z);
        if (fluid(level.getBlockState(new BlockPos(x, ground, z)))) {
            // 石板架在水面上，底下的水不动；宽一点的在正中立一个墩。
            level.setBlock(at, Paver.plank(x, z), Backfill.FLAGS);
            Paver.clearAbove(level, at, Backfill.FLAGS);
            int wide = bridge.to() - bridge.from();
            if (!bridge.templated() && wide >= SLAB_PIER && Math.abs(cell.along() - (bridge.from() + bridge.to()) / 2f) <= 0.5f) {
                pile(level, x, y - 1, z, stone(x, z));
            }
        } else if (y != ground || level.getBlockState(at) != Paver.plank(x, z)) {
            for (int fill = ground + 1; fill < y; fill++) {
                level.setBlock(new BlockPos(x, fill, z), Blocks.DIRT.defaultBlockState(), Backfill.FLAGS);
            }
            Paver.clearAbove(level, new BlockPos(x, Math.max(y, ground), z), Backfill.FLAGS);
            for (int cut = Math.max(y, ground); cut > y; cut--) {
                level.setBlock(new BlockPos(x, cut, z), Blocks.AIR.defaultBlockState(), Backfill.FLAGS);
            }
            boolean soft = route.soft(x, z);
            level.setBlock(at, Paver.surface(level, route.kind, at, soft), Backfill.FLAGS);
            BlockState above = level.getBlockState(at.above());
            if (!above.isAir() && Paver.vegetation(above)) {
                level.setBlock(at.above(), Blocks.AIR.defaultBlockState(), Backfill.FLAGS);
            }
        }
        for (int[] side : Paver.SIDES) {
            if (height(level, x + side[0], z + side[1]) == y + 1 && level.getBlockState(at.above()).isAir()) {
                level.setBlock(at.above(), Paver.slab(x, z), Backfill.FLAGS);
                break;
            }
        }
    }

    /** 挨着的那格路面多高：引道自己的、桥头的、接着的原路的；都不是为最小值。 */
    private int height(ServerLevel level, int x, int z) {
        Integer own = graded.get(Paver.key(x, z));
        if (own != null) {
            return own;
        }
        if (bridge.templated() && bridge.box().contains(x, z)) {
            return bridge.deck();
        }
        long chunk = Raster.chunk(x >> 4, z >> 4);
        boolean joined = chunks.contains(chunk) && route.cells().getOrDefault(chunk, List.of()).stream()
                .anyMatch(cell -> cell.x() == x && cell.z() == z && !route.within(bridge, cell.along()));
        return joined ? Paver.ground(level, x, z) : Integer.MIN_VALUE;
    }
}
