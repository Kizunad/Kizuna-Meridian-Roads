package dev.kizuna.meridian.roads.world;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import dev.kizuna.meridian.roads.plan.Bridge;
import dev.kizuna.meridian.roads.plan.BridgeStyle;
import dev.kizuna.meridian.roads.plan.Raster;
import dev.kizuna.meridian.roads.plan.Rect;
import dev.kizuna.meridian.roads.plan.RoadKind;
import dev.kizuna.meridian.roads.plan.Smoother;
import dev.kizuna.meridian.roads.plan.Stretches;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Rotation;

/**
 * 一条定下的路：两头是谁、走哪条折线、半道的路亭；存档里只存这些和已经铺过的区块。
 * 路面格子由折线现算（{@link Raster}），不进存档。已铺区块的集合可在世界生成线程上并发加。
 */
public final class Route {
    static final String OK = "";
    /** 桥面比桥头高出至多这么多格。 */
    private static final int ON_BRIDGE = 9;
    private static final Codec<Pavilion> PAVILION = RecordCodecBuilder.create(builder -> builder.group(
            Identifier.CODEC.fieldOf("template").forGetter(Pavilion::template),
            BlockPos.CODEC.fieldOf("origin").forGetter(Pavilion::origin),
            Rotation.CODEC.fieldOf("rotation").forGetter(Pavilion::rotation),
            BlockPos.CODEC.fieldOf("size").forGetter(Pavilion::size)
    ).apply(builder, Pavilion::new));
    static final Codec<Route> CODEC = RecordCodecBuilder.create(builder -> builder.group(
            Codec.STRING.fieldOf("id").forGetter(route -> route.id),
            Codec.STRING.xmap(RoadKind::valueOf, RoadKind::name).fieldOf("kind").forGetter(route -> route.kind),
            Codec.STRING.fieldOf("from").forGetter(route -> route.from),
            Codec.STRING.fieldOf("to").forGetter(route -> route.to),
            Codec.INT_STREAM.xmap(IntStream::toArray, Arrays::stream).fieldOf("points").forGetter(route -> route.flat),
            Codec.STRING.optionalFieldOf("failure", OK).forGetter(route -> route.failure),
            PAVILION.optionalFieldOf("pavilion").forGetter(route -> route.pavilion),
            Codec.INT_STREAM.xmap(IntStream::toArray, Arrays::stream).optionalFieldOf("crossings", new int[0])
                    .forGetter(route -> route.crossings),
            Codec.LONG_STREAM.xmap(LongStream::toArray, Arrays::stream).fieldOf("paved")
                    .forGetter(route -> route.paved.stream().mapToLong(Long::longValue).sorted().toArray()),
            Codec.INT_STREAM.xmap(IntStream::toArray, Arrays::stream).optionalFieldOf("soft", new int[0])
                    .forGetter(route -> route.soft),
            Span.CODEC.listOf().optionalFieldOf("bridges").forGetter(route -> Optional.ofNullable(route.spans))
    ).apply(builder, Route::new));

    /** 一座桥和它放没放。放没放只在主线程改。 */
    static final class Span {
        /** 还没放：等桥位上的区块都载入。 */
        static final int WAITING = 0;
        static final int BUILT = 1;
        /** 桥位上有玩家盖的东西、剧情占地或别的建筑，整座不放，原路照铺。 */
        static final int REFUSED = 2;
        /** 查过了、正在放：中途停下的，下回接着放，不再查（查会碰上自己放的那半座）。 */
        static final int BUILDING = 3;
        static final Codec<Span> CODEC = RecordCodecBuilder.create(builder -> builder.group(
                Codec.STRING.xmap(BridgeStyle::valueOf, BridgeStyle::name).fieldOf("style").forGetter(span -> span.bridge.style()),
                Codec.INT_STREAM.xmap(IntStream::toArray, Arrays::stream).fieldOf("at").forGetter(Span::numbers),
                Codec.INT_STREAM.xmap(IntStream::toArray, Arrays::stream).fieldOf("line").forGetter(span -> flatten(span.bridge.line())),
                Codec.INT.optionalFieldOf("state", WAITING).forGetter(span -> span.state),
                Codec.BOOL.optionalFieldOf("late", false).forGetter(span -> span.late)
        ).apply(builder, Span::read));

        final Bridge bridge;
        /** 老存档的路后补的桥：原路早就铺到水边了，照旧留着，不让、也不补。 */
        final boolean late;
        volatile int state;
        /** 要用到的区块，{@link BridgeJob#chunks} 头一次用时算好。 */
        volatile Set<Long> chunks;
        /** 桥头要清树的列，和 {@link #chunks} 一起算好；桥放完就不留了。 */
        volatile List<BridgeJob.Tip> tips;
        /** 桥面和引道的格子，{@link Route#lane} 头一次用时算好。 */
        private volatile Map<Long, List<Raster.Cell>> lane;

        Span(Bridge bridge, int state, boolean late) {
            this.bridge = bridge;
            this.late = late;
            this.state = state;
        }

        private int[] numbers() {
            return new int[] {bridge.first(), bridge.last(), bridge.x(), bridge.y(), bridge.z(), bridge.turns(), bridge.deck(),
                    bridge.from(), bridge.to()};
        }

        private static Span read(BridgeStyle style, int[] at, int[] line, int state, boolean late) {
            return new Span(new Bridge(style, at[0], at[1], at[2], at[3], at[4], at[5], at[6], at[7], at[8], unflatten(line)), state, late);
        }
    }

    /**
     * 半道的路亭：用户搭的三种之一，长边顺着路。
     * @param origin 模板原点在世界里的位置，y 是地面那一层
     * @param size   模板转向前的尺寸
     */
    public record Pavilion(Identifier template, BlockPos origin, Rotation rotation, BlockPos size) { }

    final String id;
    final RoadKind kind;
    final String from;
    final String to;
    private final int[] flat;
    final String failure;
    final Optional<Pavilion> pavilion;
    /** 过水的几段：每段三个数，沿路从第几格到第几格、水面多宽。 */
    final int[] crossings;
    /**
     * 软地带：两头村子四周论剑观武台的候选地。每段八个数，外框（村子外框外扩 {@link #SOFT_REACH}）和内框（外扩
     * {@link #SOFT_INNER}，台不会定在这么近）各四个数 minX、minZ、maxX、maxZ。外框里、内框外的格子路照铺，
     * 只用剧情不当成「有人盖过」的材料，不补半砖、不立牌、不落路亭。
     */
    final int[] soft;
    final Set<Long> paved = ConcurrentHashMap.newKeySet();
    /** 路上的桥；null 是还没配过（0.1.1 的老存档），配过没有桥是空表。 */
    private volatile List<Span> spans;
    private volatile double[] along;
    private volatile Map<Long, List<Raster.Cell>> cells;
    private volatile List<Waysides.Sign> signs;

    Route(String id, RoadKind kind, String from, String to, int[] flat, String failure, Optional<Pavilion> pavilion,
          int[] crossings, long[] paved, int[] soft, Optional<List<Span>> spans) {
        this.id = id;
        this.spans = spans.map(List::copyOf).orElse(null);
        this.soft = soft;
        this.kind = kind;
        this.from = from;
        this.to = to;
        this.flat = flat;
        this.failure = failure;
        this.pavilion = pavilion;
        this.crossings = crossings;
        for (long chunk : paved) {
            this.paved.add(chunk);
        }
    }

    /** 论剑观武台离村子外框最远多少格还算近处（候选 16 到 48 格，台进深 50 格，量地另看四周 8 格）：软地带的外框。 */
    static final int SOFT_REACH = 106;
    /** 台离村子外框至少 16 格、量地往外多看 8 格，7 格以内碰不到：这以内照常铺。 */
    static final int SOFT_INNER = 7;

    static Route planned(String id, RoadKind kind, String from, String to, List<int[]> points, Optional<Pavilion> pavilion,
                         int[] crossings) {
        return planned(id, kind, from, to, points, pavilion, crossings, List.of());
    }

    /** villages：两头里是村子（原版村庄、柴家村、起点村）的外框，各给一段软地带。 */
    static Route planned(String id, RoadKind kind, String from, String to, List<int[]> points, Optional<Pavilion> pavilion,
                         int[] crossings, List<Rect> villages) {
        int[] soft = new int[villages.size() * 8];
        for (int i = 0; i < villages.size(); i++) {
            Rect outer = villages.get(i).inflate(SOFT_REACH);
            Rect inner = villages.get(i).inflate(SOFT_INNER);
            System.arraycopy(new int[] {outer.minX(), outer.minZ(), outer.maxX(), outer.maxZ(),
                    inner.minX(), inner.minZ(), inner.maxX(), inner.maxZ()}, 0, soft, i * 8, 8);
        }
        return new Route(id, kind, from, to, flatten(points), OK, pavilion, crossings, new long[0], soft, Optional.empty());
    }

    private static int[] flatten(List<int[]> points) {
        return points.stream().flatMapToInt(Arrays::stream).toArray();
    }

    private static List<int[]> unflatten(int[] flat) {
        List<int[]> points = new ArrayList<>(flat.length / 2);
        for (int i = 0; i + 1 < flat.length; i += 2) {
            points.add(new int[] {flat[i], flat[i + 1]});
        }
        return points;
    }

    /** 配上桥；之后路面格子、路牌都让开桥顶替掉的那几段。late 是给老存档的路后补的，原路不让。 */
    void bridge(List<Bridge> bridges, boolean late) {
        signs = null;
        spans = bridges.stream().map(bridge -> new Span(bridge, Span.WAITING, late)).toList();
    }

    boolean bridgeless() {
        return spans == null;
    }

    List<Span> spans() {
        var known = spans;
        return known == null ? List.of() : known;
    }

    /** 沿路 at 处是不是让给桥了（桥不放的不算，原路照铺）。 */
    boolean yielded(float at) {
        for (Span span : spans()) {
            if (!span.late && span.state != Span.REFUSED && within(span.bridge, at)) {
                return true;
            }
        }
        return false;
    }

    /** 走得通的折线：桥放好了的地方改走桥。open 和点一一对应，断着的水、还没铺的为 false。 */
    record Walk(List<int[]> points, boolean[] open) { }

    Walk walk() {
        List<int[]> raw = points();
        double[] at = Stretches.along(raw);
        List<int[]> line = new ArrayList<>();
        List<Boolean> open = new ArrayList<>();
        int i = 0;
        for (Span span : spans()) {
            if (span.state != Span.BUILT) {
                continue;
            }
            for (; i <= span.bridge.first(); i++) {
                line.add(raw.get(i));
                open.add(open(raw.get(i), at[i]));
            }
            List<int[]> over = Smoother.plain(span.bridge.line());
            for (int[] point : over.subList(1, over.size() - 1)) {
                line.add(point);
                open.add(true);
            }
            i = Math.max(i, span.bridge.last());
        }
        for (; i < raw.size(); i++) {
            line.add(raw.get(i));
            open.add(open(raw.get(i), at[i]));
        }
        boolean[] flags = new boolean[open.size()];
        for (int k = 0; k < flags.length; k++) {
            flags[k] = open.get(k);
        }
        return new Walk(line, flags);
    }

    private boolean open(int[] point, double at) {
        return paved.contains(Raster.chunk(point[0] >> 4, point[1] >> 4)) && crossingWidth((float) at) == 0 && !yielded((float) at);
    }

    /** 一座桥的桥面和引道，按区块分好；头一次用时现算。 */
    Map<Long, List<Raster.Cell>> lane(Span span) {
        var known = span.lane;
        if (known == null) {
            known = Raster.cells(span.bridge.line(), kind);
            span.lane = known;
        }
        return known;
    }

    /** (x, z) 在不在放好的桥面或引道上，y 是脚下。 */
    boolean onBridge(int x, int y, int z) {
        for (Span span : spans()) {
            Bridge bridge = span.bridge;
            if (span.state == Span.BUILT && Math.abs(y - bridge.deck()) <= ON_BRIDGE
                    && lane(span).getOrDefault(Raster.chunk(x >> 4, z >> 4), List.of()).stream()
                    .anyMatch(cell -> cell.x() == x && cell.z() == z)) {
                return true;
            }
        }
        return false;
    }

    /** (x, z) 是不是桥身或引道的地方（定了不放的不算）：别的路不往这里立牌。 */
    boolean bridging(int x, int z) {
        for (Span span : spans()) {
            if (span.state != Span.REFUSED && (span.bridge.templated() && span.bridge.box().contains(x, z)
                    || lane(span).getOrDefault(Raster.chunk(x >> 4, z >> 4), List.of()).stream()
                    .anyMatch(cell -> cell.x() == x && cell.z() == z))) {
                return true;
            }
        }
        return false;
    }

    /** 沿路 at 处在不在 bridge 顶替掉的那一段里。 */
    boolean within(Bridge bridge, float at) {
        var known = along;
        if (known == null) {
            known = Stretches.along(points());
            along = known;
        }
        return at > known[bridge.first()] && at < known[bridge.last()];
    }

    /** 沿路 at 处在不在 bridge 接回原路的地方往外 reach 格以内（顶替掉的那一段不算）。 */
    boolean beside(Bridge bridge, float at, int reach) {
        return !within(bridge, at) && at >= along[bridge.first()] - reach && at <= along[bridge.last()] + reach;
    }

    /** 没修成的路：只记一个点（起头那处的中心），调试命令按它找附近的。 */
    static Route failed(String id, RoadKind kind, String from, String to, int[] anchor, String failure) {
        return new Route(id, kind, from, to, anchor.clone(), failure, Optional.empty(), new int[0], new long[0], new int[0],
                Optional.of(List.of()));
    }

    public String id() {
        return id;
    }

    public RoadKind kind() {
        return kind;
    }

    public boolean failed() {
        return !failure.isEmpty();
    }

    public List<int[]> points() {
        return unflatten(flat);
    }

    /** 沿路 along 处过水的那一段水面宽；不在过水段里为 0。 */
    public int crossingWidth(float along) {
        for (int i = 0; i + 2 < crossings.length; i += 3) {
            if (along >= crossings[i] && along <= crossings[i + 1]) {
                return crossings[i + 2];
            }
        }
        return 0;
    }

    /** (x, z) 在不在软地带里。 */
    boolean soft(int x, int z) {
        for (int i = 0; i + 7 < soft.length; i += 8) {
            boolean outer = x >= soft[i] && z >= soft[i + 1] && x <= soft[i + 2] && z <= soft[i + 3];
            boolean inner = x >= soft[i + 4] && z >= soft[i + 5] && x <= soft[i + 6] && z <= soft[i + 7];
            if (outer && !inner) {
                return true;
            }
        }
        return false;
    }

    /** 一块矩形碰不碰软地带（路亭用）。 */
    boolean soft(Rect area) {
        for (int i = 0; i + 7 < soft.length; i += 8) {
            Rect outer = new Rect(soft[i], soft[i + 1], soft[i + 2], soft[i + 3]);
            Rect inner = new Rect(soft[i + 4], soft[i + 5], soft[i + 6], soft[i + 7]);
            boolean insideInner = area.minX() >= inner.minX() && area.maxX() <= inner.maxX()
                    && area.minZ() >= inner.minZ() && area.maxZ() <= inner.maxZ();
            if (outer.intersects(area) && !insideInner) {
                return true;
            }
        }
        return false;
    }

    public int crossingCount() {
        return crossings.length / 3;
    }

    public double length() {
        return Smoother.length(points());
    }

    /** 按区块分好的路面格子，第一次用时现算。 */
    public Map<Long, List<Raster.Cell>> cells() {
        var known = cells;
        if (known == null) {
            known = failed() ? Map.of() : Raster.cells(points(), kind);
            cells = known;
        }
        return known;
    }

    /** 路边的指路牌、里程牌，第一次用时现算（规划线程上先算好，补铺时不在主线程算字）。 */
    List<Waysides.Sign> signs() {
        var known = signs;
        if (known == null) {
            known = List.copyOf(Waysides.signs(this));
            signs = known;
        }
        return known;
    }

    /** 铺路要去的区块，加上桥和引道占的。 */
    Set<Long> allChunks() {
        Set<Long> all = chunks();
        spans().forEach(span -> all.addAll(BridgeJob.chunks(this, span)));
        return all;
    }

    /** 路亭占的区块也要铺：路面区块加路亭区块。 */
    public Set<Long> chunks() {
        Set<Long> all = new java.util.HashSet<>(cells().keySet());
        pavilion.ifPresent(found -> Waysides.pavilionChunks(found).forEach(all::add));
        signs().forEach(sign -> all.add(Raster.chunk(sign.x() >> 4, sign.z() >> 4)));
        return all;
    }

    /** 状态：已规划（一块没铺）、铺设中、铺完、失败。 */
    public String state() {
        if (failed()) {
            return "失败";
        }
        int total = chunks().size();
        int done = (int) chunks().stream().filter(paved::contains).count();
        return done == 0 ? "已规划" : done < total ? "铺设中" : "铺完";
    }
}
