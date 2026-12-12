package dev.kizuna.meridian.roads.world;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import dev.kizuna.meridian.roads.plan.Raster;
import dev.kizuna.meridian.roads.plan.Rect;
import dev.kizuna.meridian.roads.plan.RoadKind;
import dev.kizuna.meridian.roads.plan.Smoother;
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
                    .forGetter(route -> route.soft)
    ).apply(builder, Route::new));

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
    private volatile Map<Long, List<Raster.Cell>> cells;
    private volatile List<Waysides.Sign> signs;

    Route(String id, RoadKind kind, String from, String to, int[] flat, String failure, Optional<Pavilion> pavilion,
          int[] crossings, long[] paved, int[] soft) {
        this.id = id;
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
        int[] flat = new int[points.size() * 2];
        for (int i = 0; i < points.size(); i++) {
            flat[2 * i] = points.get(i)[0];
            flat[2 * i + 1] = points.get(i)[1];
        }
        return new Route(id, kind, from, to, flat, OK, pavilion, crossings, new long[0], soft);
    }

    /** 没修成的路：只记一个点（起头那处的中心），调试命令按它找附近的。 */
    static Route failed(String id, RoadKind kind, String from, String to, int[] anchor, String failure) {
        return new Route(id, kind, from, to, anchor.clone(), failure, Optional.empty(), new int[0], new long[0], new int[0]);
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
        List<int[]> points = new ArrayList<>(flat.length / 2);
        for (int i = 0; i + 1 < flat.length; i += 2) {
            points.add(new int[] {flat[i], flat[i + 1]});
        }
        return points;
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
