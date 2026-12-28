package dev.kizuna.meridian.roads.world;

import dev.kizuna.meridian.roads.api.RoadTowns;
import dev.kizuna.meridian.roads.plan.Rect;
import dev.kizuna.meridian.wildhouses.api.SettlementSource;
import dev.kizuna.meridian.wildhouses.api.SitePlacement;
import dev.kizuna.meridian.wildhouses.api.WildHouse;
import dev.kizuna.meridian.wildhouses.api.WildSettlement;
import dev.kizuna.meridian.wildhouses.api.WildSettlements;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.BiConsumer;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;

/**
 * 推算一块区域里会长出哪些聚落，不建区块：照原版的结构集散布（间距、隔离、盐、频率）找候选区块，
 * 再照原版 {@code ChunkGenerator.createStructures} 的挑法（同一条随机序列）在候选区块上走结构自己的判定和拼装，
 * 拼出的结构块就是将来真生成的那一份。地形只问生成器。线程安全：只读，可在后台线程跑。
 */
public final class Forecast {
    /** 区域边长（格），规划和存档都按区域分块。 */
    public static final int REGION = 2048;
    static final int REGION_CHUNKS = REGION / 16;
    static final ResourceKey<StructureSet> VILLAGES = ResourceKey.create(Registries.STRUCTURE_SET,
            Identifier.withDefaultNamespace("villages"));
    static final ResourceKey<StructureSet> HAMLETS = ResourceKey.create(Registries.STRUCTURE_SET,
            WildSettlements.CHAIJIA_VILLAGE);
    static final ResourceKey<StructureSet> POSTS = ResourceKey.create(Registries.STRUCTURE_SET,
            WildSettlements.YINMA_POST);
    /**
     * 路和桥整片绕开的结构集（Forge 的陨坑这类：不接路，占地却大，路铺到边上会断）。
     * 别的仓要路绕开自己的结构，往标签 {@code data/meridian_roads/tags/worldgen/structure_set/avoid.json} 里添一行就行。
     */
    static final TagKey<StructureSet> AVOID = TagKey.create(Registries.STRUCTURE_SET,
            Identifier.fromNamespaceAndPath("meridian_roads", "avoid"));
    /** 绕开时在结构占地外再让出这么多格（四周接坡的那一圈）。 */
    static final int AVOID_MARGIN = 6;
    /** 驿站官道口在占地外几格。 */
    private static final int POST_MOUTH = 2;
    /** 驿站占地两头为官道口开的缺口：深几格，官道线两侧各宽几格。 */
    static final int POST_ENTRY = 4;
    /** 柴家村的路接到晒场：晒场中心往外这么多格。 */
    private static final int THRESHING_FLOOR = 2;

    /** 推算要用的世界生成部件；都是只读的。 */
    public record Sources(RegistryAccess registries, ChunkGenerator generator, RandomState random,
                          ChunkGeneratorStructureState structures, StructureTemplateManager templates,
                          LevelHeightAccessor heights, long seed) {
        public static Sources of(ServerLevel level) {
            var chunks = level.getChunkSource();
            return new Sources(level.registryAccess(), chunks.getGenerator(), chunks.randomState(),
                    chunks.getGeneratorState(), level.getStructureManager(), level, level.getSeed());
        }
    }

    private Forecast() { }

    public static long region(int regionX, int regionZ) {
        return ChunkPos.pack(regionX, regionZ);
    }

    public static int regionOf(int block) {
        return Math.floorDiv(block, REGION);
    }

    /** 村：原版村庄和柴家村（要拼装整座村子，贵）。 */
    static final List<ResourceKey<StructureSet>> VILLAGE_SETS = List.of(VILLAGES, HAMLETS);
    /** 驿站（官道的两头）。 */
    static final List<ResourceKey<StructureSet>> POST_SETS = List.of(POSTS);

    /** 官道端点：驿站，加上别的仓登记的镇。 */
    static List<ResourceKey<StructureSet>> hubSets() {
        List<RoadTowns.Town> towns = RoadTowns.all();
        if (towns.isEmpty()) {
            return POST_SETS;
        }
        List<ResourceKey<StructureSet>> sets = new ArrayList<>(POST_SETS);
        towns.forEach(town -> sets.add(town.set()));
        return List.copyOf(sets);
    }

    /** 区域 (regionX, regionZ) 里起点区块落在里头的聚落。 */
    public static List<Settlement> region(Sources sources, int regionX, int regionZ) {
        List<Settlement> found = new ArrayList<>(region(sources, regionX, regionZ, VILLAGE_SETS));
        found.addAll(region(sources, regionX, regionZ, hubSets()));
        return found;
    }

    /** 同上，只看给定的几个结构集。 */
    static List<Settlement> region(Sources sources, int regionX, int regionZ, List<ResourceKey<StructureSet>> keys) {
        List<Settlement> found = new ArrayList<>();
        var sets = sources.registries().lookupOrThrow(Registries.STRUCTURE_SET);
        for (var key : keys) {
            sets.get(key).ifPresent(set -> scan(sources, set, regionX, regionZ, found));
        }
        return found;
    }

    /** 标签 {@link #AVOID} 里的结构集；装着的模组都没有时为空。 */
    static List<Holder<StructureSet>> avoidSets(Sources sources) {
        return sources.registries().lookupOrThrow(Registries.STRUCTURE_SET).get(AVOID)
                .map(tagged -> tagged.stream().toList()).orElse(List.of());
    }

    /** 区域里起点区块落在里头、路要绕开的结构占地（连外圈）。 */
    static List<Rect> avoided(Sources sources, int regionX, int regionZ, List<Holder<StructureSet>> sets) {
        List<Rect> found = new ArrayList<>();
        for (Holder<StructureSet> set : sets) {
            scan(sources, set, regionX, regionZ, (start, cell) -> found.add(rect(start.getBoundingBox()).inflate(AVOID_MARGIN)));
        }
        return found;
    }

    private static void scan(Sources sources, Holder<StructureSet> set, int regionX, int regionZ, List<Settlement> found) {
        scan(sources, set, regionX, regionZ,
                (start, cell) -> describe(start, start.getChunkPos(), cell, sources.seed()).ifPresent(found::add));
    }

    /** 一个结构集在这块区域里长出来的每一座，连它的结构格子坐标。 */
    private static void scan(Sources sources, Holder<StructureSet> set, int regionX, int regionZ,
                             BiConsumer<StructureStart, int[]> found) {
        int fromX = regionX * REGION_CHUNKS;
        int fromZ = regionZ * REGION_CHUNKS;
        if (set.value().placement() instanceof SitePlacement sites) {
            // 定点散布（镇）：能落的点由种子和存档的镇址账定（老存档作废的去掉、全作废时是外圈），一个个看落没落在本区域。
            for (ChunkPos chunk : sites.open(sources.structures().getLevelSeed())) {
                boolean inside = chunk.x() >= fromX && chunk.x() < fromX + REGION_CHUNKS
                        && chunk.z() >= fromZ && chunk.z() < fromZ + REGION_CHUNKS;
                if (inside && sites.isStructureChunk(sources.structures(), chunk.x(), chunk.z())) {
                    start(sources, set.value(), chunk).ifPresent(start -> found.accept(start, new int[] {chunk.x(), chunk.z()}));
                }
            }
            return;
        }
        if (!(set.value().placement() instanceof RandomSpreadStructurePlacement spread)) {
            return;
        }
        int spacing = spread.spacing();
        for (int cellX = Math.floorDiv(fromX, spacing); cellX <= Math.floorDiv(fromX + REGION_CHUNKS - 1, spacing); cellX++) {
            for (int cellZ = Math.floorDiv(fromZ, spacing); cellZ <= Math.floorDiv(fromZ + REGION_CHUNKS - 1, spacing); cellZ++) {
                ChunkPos chunk = spread.getPotentialStructureChunk(sources.seed(), cellX * spacing, cellZ * spacing);
                boolean inside = chunk.x() >= fromX && chunk.x() < fromX + REGION_CHUNKS
                        && chunk.z() >= fromZ && chunk.z() < fromZ + REGION_CHUNKS;
                if (inside && spread.isStructureChunk(sources.structures(), chunk.x(), chunk.z())) {
                    int x = cellX;
                    int z = cellZ;
                    start(sources, set.value(), chunk).ifPresent(start -> found.accept(start, new int[] {x, z}));
                }
            }
        }
    }

    /** 照原版 createStructures 在一个候选区块上挑结构、拼装：集里多种结构时按权重随机，拼不成换下一种。 */
    static Optional<StructureStart> start(Sources sources, StructureSet set, ChunkPos chunk) {
        List<StructureSet.StructureSelectionEntry> left = new ArrayList<>(set.structures());
        WorldgenRandom random = new WorldgenRandom(new LegacyRandomSource(0L));
        random.setLargeFeatureSeed(sources.structures().getLevelSeed(), chunk.x(), chunk.z());
        int total = left.stream().mapToInt(StructureSet.StructureSelectionEntry::weight).sum();
        while (!left.isEmpty()) {
            int pick = 0;
            if (left.size() > 1 || set.structures().size() > 1) {
                int roll = random.nextInt(total);
                for (var entry : left) {
                    roll -= entry.weight();
                    if (roll < 0) {
                        break;
                    }
                    pick++;
                }
            }
            var entry = left.get(pick);
            var structure = entry.structure();
            StructureStart start = generate(sources, structure, chunk);
            if (start.isValid()) {
                return Optional.of(start);
            }
            left.remove(pick);
            total -= entry.weight();
        }
        return Optional.empty();
    }

    /** 推算线程互相、也和原版生成线程之间只在这里排队：撞上模板缓存的并发写时，拿着锁从头再拼一次。 */
    private static final Object RETRY = new Object();

    /**
     * 原版拼装。模板的方块缓存（StructureTemplate.Palette）是普通 HashMap，几个线程第一次用同一个模板时会撞上
     * ConcurrentModificationException；缓存里只存按模板算出的定值，丢了会重算，所以撞上了重拼一次结果不变。
     * 重拼拿锁，同一时刻只有一个推算线程在重拼；原版线程不走这把锁，所以最多重拼几次再报错。
     */
    private static StructureStart generate(Sources sources, Holder<Structure> structure, ChunkPos chunk) {
        for (int attempt = 0; ; attempt++) {
            try {
                if (attempt == 0) {
                    return generateOnce(sources, structure, chunk);
                }
                synchronized (RETRY) {
                    return generateOnce(sources, structure, chunk);
                }
            } catch (java.util.ConcurrentModificationException e) {
                if (attempt >= 4) {
                    throw e;
                }
                Roads.LOGGER.debug("铺路推算：区块 {},{} 拼装撞上模板缓存并发写，重拼", chunk.x(), chunk.z());
            }
        }
    }

    private static StructureStart generateOnce(Sources sources, Holder<Structure> structure, ChunkPos chunk) {
        return structure.value().generate(structure, Level.OVERWORLD, sources.registries(),
                sources.generator(), sources.generator().getBiomeSource(), sources.random(), sources.templates(),
                sources.structures().getLevelSeed(), chunk, 0, sources.heights(), structure.value().biomes()::contains);
    }

    /** cell 是结构格子坐标，按它给聚落起名（附近几格不重名，见 Signage）。 */
    private static Optional<Settlement> describe(StructureStart start, ChunkPos chunk, int[] cell, long seed) {
        var structure = start.getStructure();
        List<StructurePiece> pieces = start.getPieces();
        if (structure instanceof SettlementSource wild) {
            return wild.describe(pieces).map(settlement -> wildSettlement(settlement, chunk, cell, seed));
        }
        // 原版村庄：街道块是路接进来的地方，其余块是房子、灯柱、田，路不穿。
        List<Rect> streets = new ArrayList<>();
        List<Rect> buildings = new ArrayList<>();
        for (StructurePiece piece : pieces) {
            boolean street = piece instanceof PoolElementStructurePiece pool && pool.getElement().toString().contains("/streets/");
            (street ? streets : buildings).add(rect(piece.getBoundingBox()));
        }
        BoundingBox first = pieces.getFirst().getBoundingBox();
        int x = (first.minX() + first.maxX()) / 2;
        int z = (first.minZ() + first.maxZ()) / 2;
        if (streets.isEmpty()) {
            streets.add(Rect.around(x, z, THRESHING_FLOOR));
        }
        return Optional.of(new Settlement("village@" + chunk.x() + "," + chunk.z(), Settlement.Kind.VILLAGE,
                Signage.name(Settlement.Kind.VILLAGE, cell[0], cell[1], seed),
                x, z, rect(start.getBoundingBox()), buildings, streets));
    }

    private static Settlement wildSettlement(WildSettlement settlement, ChunkPos chunk, int[] cell, long seed) {
        int x = settlement.center().getX();
        int z = settlement.center().getZ();
        Rect bounds = rect(settlement.bounds());
        Optional<RoadTowns.Town> town = RoadTowns.all().stream().filter(t -> t.kind().equals(settlement.kind())).findFirst();
        if (town.isPresent()) {
            return town(settlement, town.get(), chunk, bounds);
        }
        if (settlement.kind().equals(WildSettlements.YINMA_POST)) {
            return new Settlement("post@" + chunk.x() + "," + chunk.z(), Settlement.Kind.POST,
                    Signage.name(Settlement.Kind.POST, cell[0], cell[1], seed), x, z, bounds,
                    blocks(settlement, bounds), mouths(settlement, bounds));
        }
        List<Rect> houses = settlement.houses().stream().map(house -> rect(house.bounds())).toList();
        return new Settlement("hamlet@" + chunk.x() + "," + chunk.z(), Settlement.Kind.HAMLET,
                Signage.name(Settlement.Kind.HAMLET, cell[0], cell[1], seed), x, z, bounds,
                houses, List.of(Rect.around(x, z, THRESHING_FLOOR)));
    }

    /** 城门外引道多长：路先找到城门外这么远的一点，再笔直接进城门正中（orch 12-16：路头接门洞正中，和门内大街对齐）。 */
    static final int GATE_LEAD = 8;

    /**
     * 镇：整片占地都挡着（镇里的街是镇自己的，路网不进城），路接到各城门外。没写城门的镇按占地四边正中各开一个。
     * 路口是城门往外 {@link #GATE_LEAD} 格那一点（规划完由 {@link #gateOf} 补上最后笔直的一段）。
     */
    static Settlement town(WildSettlement settlement, RoadTowns.Town town, ChunkPos chunk, Rect bounds) {
        List<Rect> gates = new ArrayList<>();
        settlement.gates().forEach(gate -> {
            int[] lead = lead(bounds, gate.getX(), gate.getZ());
            gates.add(Rect.around(lead[0], lead[1], 1));
        });
        if (gates.isEmpty()) {
            int cx = bounds.centerX();
            int cz = bounds.centerZ();
            gates.add(Rect.around(cx, bounds.minZ() - POST_MOUTH, 1));
            gates.add(Rect.around(cx, bounds.maxZ() + POST_MOUTH, 1));
            gates.add(Rect.around(bounds.minX() - POST_MOUTH, cz, 1));
            gates.add(Rect.around(bounds.maxX() + POST_MOUTH, cz, 1));
        }
        return new Settlement("town@" + chunk.x() + "," + chunk.z(), Settlement.Kind.TOWN, town.name(),
                settlement.center().getX(), settlement.center().getZ(), bounds, List.of(bounds), gates);
    }

    /** 城门 (x, z) 在镇界哪一边，就往那边外推 {@link #GATE_LEAD} 格。 */
    static int[] lead(Rect bounds, int x, int z) {
        int[] out = outward(bounds, x, z);
        return new int[] {x + out[0] * GATE_LEAD, z + out[1] * GATE_LEAD};
    }

    /** 镇的路口（{@link #town} 给的）往回 {@link #GATE_LEAD} 格就是城门正中。 */
    static int[] gateOf(Rect bounds, Rect door) {
        int[] out = outward(bounds, door.centerX(), door.centerZ());
        return new int[] {door.centerX() - out[0] * GATE_LEAD, door.centerZ() - out[1] * GATE_LEAD};
    }

    /** 镇界外一点朝外的方向（北南西东）。 */
    private static int[] outward(Rect bounds, int x, int z) {
        if (z < bounds.minZ()) {
            return new int[] {0, -1};
        }
        if (z > bounds.maxZ()) {
            return new int[] {0, 1};
        }
        return x < bounds.minX() ? new int[] {-1, 0} : new int[] {1, 0};
    }

    /**
     * 驿站两头的官道口。官道在模板里东西穿过驿站正中，夹在北排（驿馆 post_house）和南排（客栈 inn）之间；
     * 转向以后看这两间屋在哪条轴上分开，官道就顺另一条轴，落在两排之间的空当正中。
     */
    static List<Rect> mouths(WildSettlement settlement, Rect bounds) {
        Optional<WildHouse> north = settlement.house("post_house");
        Optional<WildHouse> south = settlement.house("inn");
        if (north.isEmpty() || south.isEmpty()) {
            return List.of(Rect.around(bounds.centerX(), bounds.centerZ(), POST_MOUTH));
        }
        BoundingBox a = north.get().bounds();
        BoundingBox b = south.get().bounds();
        boolean apartInZ = a.maxZ() < b.minZ() || b.maxZ() < a.minZ();
        if (apartInZ) {
            int road = (Math.min(a.maxZ(), b.maxZ()) + Math.max(a.minZ(), b.minZ())) / 2;
            return List.of(Rect.around(bounds.minX() - POST_MOUTH, road, 1), Rect.around(bounds.maxX() + POST_MOUTH, road, 1));
        }
        int road = (Math.min(a.maxX(), b.maxX()) + Math.max(a.minX(), b.minX())) / 2;
        return List.of(Rect.around(road, bounds.minZ() - POST_MOUTH, 1), Rect.around(road, bounds.maxZ() + POST_MOUTH, 1));
    }

    /**
     * 驿站里路不能压的地方。官道口紧贴占地边，路面接上驿站自己的官道时，边上几格会落进占地；所以占地两头
     * 在官道那条线上各开一个口：深 {@link #POST_ENTRY} 格、官道线两侧各 {@link #POST_ENTRY} 格。口以外的占地
     * 照旧全挡（路不会穿过驿站、重铺驿站自己的路），每间屋也单独挡着，屋要是伸到了口上，口那块仍算屋。
     * 认不出两排屋时整块占地都算。
     */
    static List<Rect> blocks(WildSettlement settlement, Rect bounds) {
        Optional<WildHouse> north = settlement.house("post_house");
        Optional<WildHouse> south = settlement.house("inn");
        if (north.isEmpty() || south.isEmpty()) {
            return List.of(bounds);
        }
        BoundingBox a = north.get().bounds();
        BoundingBox b = south.get().bounds();
        int e = POST_ENTRY;
        List<Rect> blocks = new ArrayList<>();
        if (a.maxZ() < b.minZ() || b.maxZ() < a.minZ()) {
            // 官道东西走向，口在西头和东头。
            int road = (Math.min(a.maxZ(), b.maxZ()) + Math.max(a.minZ(), b.minZ())) / 2;
            blocks.add(new Rect(bounds.minX() + e, bounds.minZ(), bounds.maxX() - e, bounds.maxZ()));
            for (int[] end : new int[][] {{bounds.minX(), bounds.minX() + e - 1}, {bounds.maxX() - e + 1, bounds.maxX()}}) {
                blocks.add(new Rect(end[0], bounds.minZ(), end[1], road - e - 1));
                blocks.add(new Rect(end[0], road + e + 1, end[1], bounds.maxZ()));
            }
        } else {
            int road = (Math.min(a.maxX(), b.maxX()) + Math.max(a.minX(), b.minX())) / 2;
            blocks.add(new Rect(bounds.minX(), bounds.minZ() + e, bounds.maxX(), bounds.maxZ() - e));
            for (int[] end : new int[][] {{bounds.minZ(), bounds.minZ() + e - 1}, {bounds.maxZ() - e + 1, bounds.maxZ()}}) {
                blocks.add(new Rect(bounds.minX(), end[0], road - e - 1, end[1]));
                blocks.add(new Rect(road + e + 1, end[0], bounds.maxX(), end[1]));
            }
        }
        settlement.houses().forEach(house -> blocks.add(rect(house.bounds())));
        return blocks;
    }

    static Rect rect(BoundingBox box) {
        return new Rect(box.minX(), box.minZ(), box.maxX(), box.maxZ());
    }
}
