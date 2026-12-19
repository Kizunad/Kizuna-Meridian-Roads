package dev.kizuna.meridian.roads.world;

import dev.kizuna.meridian.roads.plan.Raster;
import dev.kizuna.meridian.roads.plan.Rect;
import dev.kizuna.meridian.roads.town.TestTown;
import dev.kizuna.meridian.roads.town.TownLayout;
import dev.kizuna.meridian.story.api.JianghuSites;
import dev.kizuna.meridian.wildhouses.api.WildHouse;
import dev.kizuna.meridian.wildhouses.api.WildSettlement;
import dev.kizuna.meridian.wildhouses.api.WildSettlements;
import dev.kizuna.meridian.wildhouses.api.WildWorldgen;
import dev.kizuna.meridian.roads.town.TownTerrace;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.pieces.PiecesContainer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 原型镇（占位空壳屋，不算建筑）：落地后登记成聚落、锚点找得到、城门在镇外；选址让开江湖布局；路网的路接到城门、不进城。
 * 镇的代码在 {@code roads.town}，等镇仓建了搬过去。
 */
public final class TownGameTest {
    private static final Logger LOGGER = LoggerFactory.getLogger("meridian_roads");
    /** 落镇的地方：离夹具和别的用例都远。 */
    private static final int FAR = 52_000;
    private static final long LAYOUT_SEED = 20261215L;
    /** 每种空壳屋模板里的锚点（不算 door）：和 town-range/shells/make_shells.py 一致。 */
    private static final Map<String, List<String>> ANCHORS = Map.of(
            "shop_small", List.of("counter", "walk", "walk"),
            "shop_large", List.of("counter", "counter", "walk", "walk"),
            "home_small", List.of("bed", "walk"),
            "home_large", List.of("bed", "bed", "walk"),
            "inn", List.of("counter", "seat", "seat", "walk"),
            "board_post", List.of("board", "walk"));
    private static final long[] SEEDS = {20261203L, 7L, 42L};
    private static final int PLAN_TICKS = 100_000_000;
    private static final long PLAN_WALL_NANOS = 30L * 60 * 1_000_000_000L;

    /** 镇落地：每块地一间空壳屋，登记进野外聚落；屋不重叠、锚点都在、落块时标记方块扔掉、城门在镇外。 */
    @GameTest(maxTicks = 2400)
    public void placeholderTownStandsAndRegistersAnchorsAndGates(GameTestHelper test) {
        ServerLevel level = test.getLevel();
        TestTown town = (TestTown) level.registryAccess().lookupOrThrow(Registries.STRUCTURE).getValue(TestTown.KIND);
        test.assertTrue(town != null, "原型镇的结构没注册上");
        ChunkPos chunk = new ChunkPos(FAR >> 4, FAR >> 4);
        TownLayout.Box area = TestTown.area(chunk);
        for (int cx = (area.x0() >> 4) - 1; cx <= (area.x1() >> 4) + 1; cx++) {
            for (int cz = (area.z0() >> 4) - 1; cz <= (area.z1() >> 4) + 1; cz++) {
                level.getChunk(cx, cz);
            }
        }
        int baseY = level.getHeight(Heightmap.Types.WORLD_SURFACE, chunk.getMiddleBlockX(), chunk.getMiddleBlockZ()) - 1;
        BlockPos origin = new BlockPos(area.x0(), baseY, area.z0());
        var pieces = TestTown.assemble(level.getStructureManager(), town.shells(), LAYOUT_SEED, origin);
        StructureStart start = new StructureStart(town, chunk, 0, new PiecesContainer(pieces));
        BoundingBox all = start.getBoundingBox();
        test.assertTrue(all.minX() >> 4 >= chunk.x() - TownLayout.REACH && all.maxX() >> 4 <= chunk.x() + TownLayout.REACH
                && all.minZ() >> 4 >= chunk.z() - TownLayout.REACH && all.maxZ() >> 4 <= chunk.z() + TownLayout.REACH,
                "小镇超出了起点 ±8 区块：" + all);
        for (int cx = all.minX() >> 4; cx <= all.maxX() >> 4; cx++) {
            for (int cz = all.minZ() >> 4; cz <= all.maxZ() >> 4; cz++) {
                BoundingBox column = new BoundingBox(cx * 16, level.getMinY() + 1, cz * 16, cx * 16 + 15, level.getMaxY(), cz * 16 + 15);
                start.placeInChunk(level, level.structureManager(), level.getChunkSource().getGenerator(),
                        RandomSource.create(LAYOUT_SEED), column, new ChunkPos(cx, cz));
            }
        }
        String id = town.describe(pieces).orElseThrow().id();
        // 老存档里早先规划的路穿过后来落下的镇：铺路按结构部件的包围盒避让（Keepout 第三条），镇的占地标记撑满整座镇，
        // 所以老路铺到镇界就停、出了镇再接上，不会压进镇里。把起点挂进区块，像世界生成那样，再问铺路看不看得见。
        level.getChunk(chunk.x(), chunk.z()).setStartForStructure(town, start);
        for (int cx = all.minX() >> 4; cx <= all.maxX() >> 4; cx++) {
            for (int cz = all.minZ() >> 4; cz <= all.maxZ() >> 4; cz++) {
                level.getChunk(cx, cz).addReferenceForStructure(town, chunk.pack());
            }
        }
        int ground = baseY + 1;
        for (int[] probe : new int[][] {{area.x0() + 1, area.z0() + 1}, {area.cx(), area.cz()}, {area.x1() - 1, area.z1() - 1}}) {
            var boxes = Keepout.structures(level, ChunkPos.pack(probe[0] >> 4, probe[1] >> 4));
            test.assertTrue(Keepout.inStructure(boxes, probe[0], ground, probe[1]),
                    "铺路看不见镇：镇里 " + probe[0] + "," + probe[1] + " 照样会铺");
        }
        level.getChunk((area.x1() + 20) >> 4, area.cz() >> 4);
        test.assertFalse(Keepout.inStructure(Keepout.structures(level, ChunkPos.pack((area.x1() + 20) >> 4, area.cz() >> 4)),
                area.x1() + 20, ground, area.cz()), "镇外 20 格也被当成镇里");
        test.startSequence()
                .thenWaitUntil(() -> test.assertTrue(WildSettlements.byId(level, id).isPresent(), "镇还没登记"))
                .thenExecute(() -> {
                    WildSettlement settlement = WildSettlements.byId(level, id).orElseThrow();
                    List<String> problems = new ArrayList<>();
                    check(level, settlement, (int) pieces.stream().filter(WildWorldgen::isHouse).count(), problems);
                    LOGGER.info("原型镇：{} 间空壳屋，锚点 {} 个，城门 {}", settlement.houses().size(),
                            settlement.houses().stream().mapToInt(house -> house.anchors().size()).sum(), settlement.gates());
                    if (!problems.isEmpty()) {
                        test.fail(String.join("；", problems.subList(0, Math.min(12, problems.size()))));
                    }
                })
                .thenSucceed();
    }

    /** 分台落镇的地方：和上面那座隔开（镇加外圈 240 格）。 */
    private static final int TERRACED = FAR + 1024;

    /**
     * 分台落镇（orch 12-16，12-17 ②）：按真地形分台，相邻两区高差不过 TownTerrace.STEP，每间屋垫在它那级台面上，地基不悬空、不埋地；大街相邻两格高差不过 1，
     * 城门外平台和门内大街一样高；镇外一圈接坡，记下接不上的陡坎格数。
     */
    @GameTest(maxTicks = 2400)
    public void terracedTownSitsEveryHouseOnItsTerrace(GameTestHelper test) {
        ServerLevel level = test.getLevel();
        TestTown town = (TestTown) level.registryAccess().lookupOrThrow(Registries.STRUCTURE).getValue(TestTown.KIND);
        ChunkPos chunk = new ChunkPos(TERRACED >> 4, FAR >> 4);
        TownLayout.Box area = TestTown.area(chunk);
        int ring = TownTerrace.RING;
        for (int cx = (area.x0() - ring >> 4) - 1; cx <= (area.x1() + ring >> 4) + 1; cx++) {
            for (int cz = (area.z0() - ring >> 4) - 1; cz <= (area.z1() + ring >> 4) + 1; cz++) {
                level.getChunk(cx, cz);
            }
        }
        BlockPos origin = new BlockPos(area.x0(), 0, area.z0());
        var generator = level.getChunkSource().getGenerator();
        // GameTest 世界是超平坦，先在镇加外圈上堆一面东高西低、南北起伏的坡（起伏约 20 格），分台才有得分。
        int base = level.getHeight(Heightmap.Types.WORLD_SURFACE, area.x0(), area.z0()) - 1;
        int span = area.x1() - area.x0() + 2 * ring;
        for (int x = area.x0() - ring - 4; x <= area.x1() + ring + 4; x++) {
            for (int z = area.z0() - ring - 4; z <= area.z1() + ring + 4; z++) {
                int top = base + slope(x - (area.x0() - ring), z - area.z0(), span);
                for (int y = base + 1; y <= top; y++) {
                    level.setBlock(new BlockPos(x, y, z), y == top ? Blocks.GRASS_BLOCK.defaultBlockState()
                            : y > top - 3 ? Blocks.DIRT.defaultBlockState() : Blocks.STONE.defaultBlockState(), 2);
                }
            }
        }
        TownTerrace.Heights heights = (x, z) -> {
            int y = level.getHeight(Heightmap.Types.WORLD_SURFACE, origin.getX() + x, origin.getZ() + z) - 1;
            return new int[] {y, y};
        };
        var pieces = TestTown.assemble(level.getStructureManager(), town.shells(), LAYOUT_SEED, origin,
                plan -> TownTerrace.plan(plan, heights), level.getMinY());
        StructureStart start = new StructureStart(town, chunk, 0, new PiecesContainer(pieces));
        BoundingBox all = start.getBoundingBox();
        test.assertTrue(all.minX() >> 4 >= chunk.x() - TownLayout.REACH && all.maxX() >> 4 <= chunk.x() + TownLayout.REACH
                && all.minZ() >> 4 >= chunk.z() - TownLayout.REACH && all.maxZ() >> 4 <= chunk.z() + TownLayout.REACH,
                "镇加外圈超出了起点 ±8 区块：" + all);
        for (int cx = all.minX() >> 4; cx <= all.maxX() >> 4; cx++) {
            for (int cz = all.minZ() >> 4; cz <= all.maxZ() >> 4; cz++) {
                // 和原版 ChunkGenerator.getWritableArea 一样从 minY+1 起：整地块包围盒压在 minY 时这里会和世界生成一样落不下来。
                BoundingBox column = new BoundingBox(cx * 16, level.getMinY() + 1, cz * 16, cx * 16 + 15, level.getMaxY(), cz * 16 + 15);
                start.placeInChunk(level, level.structureManager(), generator, RandomSource.create(LAYOUT_SEED), column, new ChunkPos(cx, cz));
            }
        }
        TownTerrace.Ground ground = pieces.stream().filter(dev.kizuna.meridian.roads.town.TownGround.class::isInstance)
                .map(dev.kizuna.meridian.roads.town.TownGround.class::cast).findFirst().orElseThrow().ground();
        List<String> problems = new ArrayList<>();
        int levels = ground.levels().length;
        if (levels < 2) {
            problems.add("台面 " + levels + " 级");
        }
        // 相邻两区台面高差不过 STEP（orch 12-17 ②：山地级数放开、每级不过 4 格）。
        List<TownLayout.Box> zoneBoxes = ground.zones().stream().map(TownTerrace.Zone::box).toList();
        for (int[] pair : TownTerrace.neighbours(zoneBoxes)) {
            int a = ground.zones().get(pair[0]).level();
            int b = ground.zones().get(pair[1]).level();
            if (Math.abs(a - b) > TownTerrace.STEP) {
                problems.add("相邻两区 " + zoneBoxes.get(pair[0]) + "、" + zoneBoxes.get(pair[1]) + " 差 " + Math.abs(a - b) + " 格");
            }
        }
        // 地基：每间屋圆石轮廓下面不空，地面层上一格没有实心地形。
        int floating = 0;
        int buried = 0;
        int houses = 0;
        java.util.Map<Integer, Integer> perLevel = new java.util.TreeMap<>();
        for (var piece : pieces) {
            if (!WildWorldgen.isHouse(piece)) {
                continue;
            }
            houses++;
            BoundingBox box = piece.getBoundingBox();
            int y = box.minY();
            perLevel.merge(y, 1, Integer::sum);
            int rx = box.getCenter().getX() - area.x0();
            int rz = box.getCenter().getZ() - area.z0();
            if (ground.at(rx, rz) != y) {
                problems.add("屋 " + box + " 没垫在它那级台面 " + ground.at(rx, rz) + " 上");
            }
            for (int x = box.minX(); x <= box.maxX(); x++) {
                for (int z = box.minZ(); z <= box.maxZ(); z++) {
                    BlockPos at = new BlockPos(x, y, z);
                    if (level.getBlockState(at).is(Blocks.COBBLESTONE)) {
                        var below = level.getBlockState(at.below());
                        if (below.isAir() || !below.getFluidState().isEmpty()) {
                            floating++;
                        }
                    }
                    var above = level.getBlockState(at.above());
                    if (!above.isAir() && above.isSolidRender()) {
                        buried++;
                    }
                }
            }
        }
        if (floating > 0 || buried > 0) {
            problems.add("地基悬空 " + floating + " 格、埋地 " + buried + " 格");
        }
        int side = ground.side();
        // 屋占的地以外，镇里相邻两格地面高差不过 STEP（orch 12-18 ①：镇角空地曾在两级台碰头的斜缝上一步高 8 格）。
        boolean[] lot = new boolean[side * side];
        for (TownLayout.Box box : ground.lots()) {
            for (int z = box.z0(); z <= box.z1(); z++) {
                java.util.Arrays.fill(lot, z * side + box.x0(), z * side + box.x1() + 1, true);
            }
        }
        for (int z = 0; z < side; z++) {
            for (int x = 0; x < side; x++) {
                for (int[] next : new int[][] {{x + 1, z}, {x, z + 1}}) {
                    if (next[0] < side && next[1] < side && !lot[z * side + x] && !lot[next[1] * side + next[0]]
                            && Math.abs(ground.at(x, z) - ground.at(next[0], next[1])) > TownTerrace.STEP) {
                        problems.add("镇里 " + x + "," + z + " 一步高 " + Math.abs(ground.at(x, z) - ground.at(next[0], next[1])) + " 格");
                    }
                }
            }
        }
        // 大街：相邻两格的地面高最多差 1；城门外平台和门内大街头一样高。
        int mid = side / 2;
        int steep = 0;
        for (int t = 1; t < side; t++) {
            steep += Math.abs(surface(level, area.x0() + mid, area.z0() + t) - surface(level, area.x0() + mid, area.z0() + t - 1)) > 1 ? 1 : 0;
            steep += Math.abs(surface(level, area.x0() + t, area.z0() + mid) - surface(level, area.x0() + t - 1, area.z0() + mid)) > 1 ? 1 : 0;
        }
        if (steep > 0) {
            problems.add("大街上有 " + steep + " 处一步高过 1 格");
        }
        for (int k = 1; k <= TownTerrace.APRON; k++) {
            int[][] spots = {{mid, -k, mid, 0}, {mid, side - 1 + k, mid, side - 1}, {-k, mid, 0, mid}, {side - 1 + k, mid, side - 1, mid}};
            for (int[] spot : spots) {
                int out = surface(level, area.x0() + spot[0], area.z0() + spot[1]);
                int in = surface(level, area.x0() + spot[2], area.z0() + spot[3]);
                if (out != in) {
                    problems.add("城门外平台 " + (area.x0() + spot[0]) + "," + (area.z0() + spot[1]) + " 高 " + out + "，门内 " + in);
                }
            }
        }
        // 引道（orch 12-19）：四扇城门各一条，从平台外沿起至少 16 格，落地后每一步都不过 1 格，末端接平外头的自然地面。
        if (ground.leads().size() != 4) {
            problems.add("引道 " + ground.leads().size() + " 条");
        }
        for (int[] lead : ground.leads()) {
            if (lead.length < 3 * (ring - TownTerrace.APRON)) {
                problems.add("引道只有 " + lead.length / 3 + " 格");
            }
            int last = Integer.MIN_VALUE;
            int lx = 0;
            int lz = 0;
            for (int i = 0; i < lead.length; i += 3) {
                lx = lead[i];
                lz = lead[i + 1];
                int here = surface(level, area.x0() + lx, area.z0() + lz);
                if (here != lead[i + 2] || last != Integer.MIN_VALUE && Math.abs(here - last) > 1) {
                    problems.add("引道 " + lx + "," + lz + " 高 " + here + "，该是 " + lead[i + 2] + "，上一格 " + last);
                }
                last = here;
            }
            int ox = lx <= -ring ? -1 : lx >= side - 1 + ring ? 1 : 0;
            int oz = ox != 0 ? 0 : lz < 0 ? -1 : 1;
            int beyond = surface(level, area.x0() + lx + ox, area.z0() + lz + oz);
            if (Math.abs(beyond - last) > 1) {
                problems.add("引道末端 " + lx + "," + lz + " 高 " + last + "，外头自然地面 " + beyond);
            }
        }
        // 镇外接坡：镇边往外一格一格看，一步高过 1 的记为陡坎（原地形比坡还陡、超出 24 格的才会有）。
        int cliffs = 0;
        for (int t = -ring; t < side + ring; t++) {
            for (int d = 0; d < ring; d++) {
                int[][] pairs = {{t, -d, t, -d - 1}, {t, side - 1 + d, t, side + d}, {-d, t, -d - 1, t}, {side - 1 + d, t, side + d, t}};
                for (int[] p : pairs) {
                    int a = surface(level, area.x0() + p[0], area.z0() + p[1]);
                    int b = surface(level, area.x0() + p[2], area.z0() + p[3]);
                    cliffs += Math.abs(a - b) > 1 ? 1 : 0;
                }
            }
        }
        LOGGER.info("分台原型镇：{} 间，台面 {}（每级几间 {}），区高起伏 {}，落水取样 {}；悬空 {}、埋地 {}；大街陡步 {}；镇外接坡陡坎 {} 格",
                houses, java.util.Arrays.toString(ground.levels()), perLevel, ground.relief(), ground.wet(), floating, buried, steep, cliffs);
        if (!problems.isEmpty()) {
            test.fail(String.join("；", problems.subList(0, Math.min(12, problems.size()))));
        }
        test.succeed();
    }

    /** 人工坡：往东抬 16 格，南北再按正弦起伏 ±4（总在超平坦地面之上）。 */
    private static int slope(int east, int south, int span) {
        int rise = Math.max(0, Math.min(span, east)) * 16 / span;
        return 5 + rise + (int) Math.round(4 * Math.sin(south / 37.0));
    }

    /**
     * 挑走查种子用（只有 -Proads.townScan=起-止 时才跑，平时直接过）：逐个种子推算原型镇落在哪个候选点、那块地的
     * 区高起伏、落水取样、分几级台、镇心群系，每个种子一行日志「镇址摸底|…」。不建区块，后台线程算。
     */
    @GameTest(maxTicks = 20 * 60 * 30)
    public void siteScanForPickingWalkSeeds(GameTestHelper test) {
        String range = System.getProperty("meridian.roads.townScan");
        if (range == null || range.isBlank()) {
            test.succeed();
            return;
        }
        ServerLevel level = test.getLevel();
        TestTown town = (TestTown) level.registryAccess().lookupOrThrow(Registries.STRUCTURE).getValue(TestTown.KIND);
        String[] ends = range.split("-");
        long from = Long.parseLong(ends[0].strip());
        long to = Long.parseLong(ends[ends.length - 1].strip());
        List<String> lines = java.util.Collections.synchronizedList(new ArrayList<>());
        CompletableFuture<Void> done = CompletableFuture.runAsync(() -> {
            for (long seed = from; seed <= to; seed++) {
                Forecast.Sources sources = RoadsGameTest.overworld(level, seed);
                var chosen = TestTown.choose(TestTown.candidates(seed), sources.generator(), sources.heights(), sources.random(),
                        Optional.empty());
                if (chosen.isEmpty()) {
                    lines.add("镇址摸底|" + seed + "|无");
                    continue;
                }
                ChunkPos chunk = chosen.get().getKey();
                TownLayout.Box area = TestTown.area(chunk);
                BlockPos origin = new BlockPos(area.x0(), 0, area.z0());
                var plan = TownLayout.plan(seed * 31 + chunk.pack(), TestTown.SIZE, TestTown.houses(level.getStructureManager(), town.shells()));
                TownTerrace.Ground ground = TownTerrace.plan(plan, TestTown.heights(sources.generator(), sources.heights(), sources.random(), origin));
                int qx = chunk.getMiddleBlockX() >> 2;
                int qz = chunk.getMiddleBlockZ() >> 2;
                String biome = sources.generator().getBiomeSource().getNoiseBiome(qx, chosen.get().getValue() >> 2, qz,
                        sources.random().sampler()).unwrapKey().map(key -> key.identifier().getPath()).orElse("?");
                String line = String.format(java.util.Locale.ROOT, "镇址摸底|%d|镇心 %d,%d|地面 %d|起伏 %d|落水 %d|台面 %s|群系 %s", seed,
                        chunk.getMiddleBlockX(), chunk.getMiddleBlockZ(), chosen.get().getValue(), ground.relief(), ground.wet(),
                        java.util.Arrays.toString(ground.levels()), biome);
                lines.add(line);
                LOGGER.info(line);
            }
        });
        test.succeedWhen(() -> test.assertTrue(done.isDone(), "镇址摸底还在算：" + lines.size() + " 个种子"));
    }

    /** 一列地面（不算树叶、草花）的高。 */
    private static int surface(ServerLevel level, int x, int z) {
        return level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
    }

    private static void check(ServerLevel level, WildSettlement town, int expected, List<String> problems) {
        if (town.houses().size() != expected) {
            problems.add("登记了 " + town.houses().size() + " 间，拼了 " + expected + " 间");
        }
        if (town.houses().size() < 40) {
            problems.add("小镇才 " + town.houses().size() + " 间，第一座边镇要 50–60 个模板的量");
        }
        var counted = new java.util.HashMap<String, Integer>();
        for (int i = 0; i < town.houses().size(); i++) {
            WildHouse house = town.houses().get(i);
            String shell = house.id().substring(0, house.id().indexOf('#'));
            List<String> want = ANCHORS.get(shell);
            List<String> got = house.anchors().stream().map(WildHouse.Anchor::name).sorted().toList();
            if (want == null || !got.equals(want.stream().sorted().toList())) {
                problems.add(house.id() + " 的锚点 " + got + "，模板里是 " + want);
            }
            counted.merge(shell, 1, Integer::sum);
            for (WildHouse.Anchor anchor : house.anchors()) {
                if (!house.contains(anchor.pos())) {
                    problems.add(house.id() + " 的锚点 " + anchor.name() + " 在屋外：" + anchor.pos());
                }
                if (level.getBlockState(anchor.pos()).is(Blocks.STRUCTURE_BLOCK)) {
                    problems.add(house.id() + " 的锚点 " + anchor.name() + " 留下了结构方块");
                }
            }
            if (!house.contains(house.entrance())) {
                problems.add(house.id() + " 的入口不在屋里：" + house.entrance());
            }
            BoundingBox box = house.bounds();
            BlockPos corner = new BlockPos(box.minX(), box.minY(), box.minZ());
            if (!level.getBlockState(corner).is(Blocks.COBBLESTONE)) {
                problems.add(house.id() + " 的地基轮廓角上不是圆石：" + level.getBlockState(corner));
            }
            for (int j = 0; j < i; j++) {
                if (box.intersects(town.houses().get(j).bounds())) {
                    problems.add(house.id() + " 和 " + town.houses().get(j).id() + " 压在一起");
                }
            }
            if (!town.bounds().isInside(box.getCenter())) {
                problems.add(house.id() + " 在镇界外");
            }
        }
        if (counted.getOrDefault("board_post", 0) == 0) {
            problems.add("一块告示板位也没有：" + counted);
        }
        if (town.gates().size() != 4) {
            problems.add("城门 " + town.gates().size() + " 个");
        }
        for (BlockPos gate : town.gates()) {
            if (town.bounds().isInside(gate.atY(town.center().getY()))) {
                problems.add("城门在镇里：" + gate);
            }
        }
    }

    /** 选址：候选点只由种子定；压了江湖布局的据点、路亭就让给下一个候选点。 */
    @GameTest
    public void townSitesComeFromTheSeedAndYieldToTheStoryLayout(GameTestHelper test) {
        List<ChunkPos> sites = TestTown.candidates(LAYOUT_SEED);
        test.assertTrue(sites.equals(TestTown.candidates(LAYOUT_SEED)), "同一种子的候选点不一样");
        test.assertTrue(new HashSet<>(sites).size() == sites.size(), "候选点有重复：" + sites);
        TownLayout.Box first = TestTown.area(sites.get(0));
        BoundingBox inn = new BoundingBox(first.cx() - 20, 60, first.cz() - 20, first.cx() + 20, 90, first.cz() + 20);
        BoundingBox kiosk = new BoundingBox(first.x1() + 1, 60, first.z0(), first.x1() + 9, 70, first.z0() + 8);
        var layout = Optional.of(new JianghuSites.Layout(
                List.of(new JianghuSites.Site("hui_zhan", "灰栈", inn.getCenter(), Optional.of(inn), false)),
                List.of(), List.of(new JianghuSites.Wayside("pavilion", "pavilion_tea_stall", 0, kiosk, Rotation.NONE, false)),
                List.of()));
        test.assertFalse(TestTown.clearOfStory(first, layout), "压着灰栈的候选点不该放镇");
        test.assertTrue(TestTown.clearOfStory(first, Optional.empty()), "布局还没定时不该挡");
        var kioskOnly = Optional.of(new JianghuSites.Layout(List.of(), List.of(),
                List.of(new JianghuSites.Wayside("pavilion", "pavilion_tea_stall", 0, kiosk, Rotation.NONE, false)), List.of()));
        test.assertTrue(TestTown.clearOfStory(first, kioskOnly), "贴着镇界外的路亭不算压");
        test.assertTrue(TestTown.clearOfStory(TestTown.area(sites.get(1)), layout), "离得远的候选点不该被挡");
        test.succeed();
    }

    /**
     * 路网接镇（后台线程，真实地形）：推算出镇、镇是官道端点；规划镇所在的区域，有路接到城门外，没有路面落进镇里。
     * 几颗种子里只要有一颗的候选点放得下镇就验；全放不下算失败。
     */
    @GameTest(maxTicks = PLAN_TICKS)
    public void roadsReachTheTownGatesAndStayOutside(GameTestHelper test) {
        ServerLevel level = test.getLevel();
        List<String> problems = java.util.Collections.synchronizedList(new ArrayList<>());
        long started = System.nanoTime();
        CompletableFuture<Void> job = CompletableFuture.runAsync(() -> {
            for (long seed : SEEDS) {
                if (plan(level, seed, problems)) {
                    return;
                }
            }
            problems.add("几颗种子的候选点都放不下镇：" + java.util.Arrays.toString(SEEDS));
        });
        test.startSequence()
                .thenWaitUntil(() -> test.assertTrue(job.isDone() || System.nanoTime() - started > PLAN_WALL_NANOS, "规划还在算"))
                .thenExecute(() -> {
                    if (!job.isDone()) {
                        test.fail("接镇规划 30 分钟墙钟没算完");
                    }
                    try {
                        job.join();
                    } catch (RuntimeException error) {
                        LOGGER.error("接镇 GameTest：规划出错", error);
                        test.fail("规划出错：" + error);
                    }
                    if (!problems.isEmpty()) {
                        test.fail(String.join("；", problems));
                    }
                })
                .thenSucceed();
    }

    /** 一颗种子：推算镇；推不出返回 false。推出了就规划并验，返回 true。 */
    private static boolean plan(ServerLevel level, long seed, List<String> problems) {
        Forecast.Sources sources = RoadsGameTest.overworld(level, seed);
        int region = TestTown.SITE_REGION;
        List<Settlement> towns = Forecast.region(sources, region, region).stream()
                .filter(settlement -> settlement.kind() == Settlement.Kind.TOWN).toList();
        LOGGER.info("接镇 GameTest：种子 {} 推算出 {} 座镇", seed, towns.size());
        if (towns.isEmpty()) {
            return false;
        }
        if (towns.size() != 1) {
            problems.add("种子 " + seed + " 推算出 " + towns.size() + " 座镇，每个世界应当只有一座");
        }
        Settlement town = towns.getFirst();
        if (town.doors().size() != 4 || town.doors().stream().anyMatch(door -> door.intersects(town.bounds()))) {
            problems.add("镇的城门不对：" + town.doors() + "，镇界 " + town.bounds());
        }
        Planner planner = new Planner(sources, new RoadStats());
        Planner.Result result = planner.region(region, region, List.of());
        int reaching = 0;
        Rect inside = town.bounds().inflate(-1);
        for (Planner.Planned planned : result.routes()) {
            Route route = planned.route();
            if (route.failed()) {
                continue;
            }
            List<int[]> points = route.points();
            for (boolean atEnd : new boolean[] {false, true}) {
                int[] end = atEnd ? points.getLast() : points.getFirst();
                int[] before = atEnd ? points.get(points.size() - 2) : points.get(1);
                for (Rect door : town.doors()) {
                    int[] gate = Forecast.gateOf(town.bounds(), door);
                    if (end[0] != gate[0] || end[1] != gate[1]) {
                        continue;
                    }
                    reaching++;
                    // 最后一段笔直对着城门：和城门同一条南北线或东西线，至少引道那么长。
                    boolean straight = before[0] == gate[0] || before[1] == gate[1];
                    if (!straight || Math.hypot(before[0] - gate[0], before[1] - gate[1]) < Forecast.GATE_LEAD) {
                        problems.add(route.id + " 进城门的最后一段不直：" + before[0] + "," + before[1] + " → " + gate[0] + "," + gate[1]);
                    }
                }
            }
            for (List<Raster.Cell> cells : route.cells().values()) {
                for (Raster.Cell cell : cells) {
                    if (inside.contains(cell.x(), cell.z())) {
                        problems.add(route.id + " 的路面进了镇：" + cell.x() + "," + cell.z());
                        break;
                    }
                }
            }
        }
        LOGGER.info("接镇 GameTest：种子 {} 镇在 {},{}，区域里 {} 条路，接到城门的路头 {} 个", seed, town.x(), town.z(),
                result.routes().size(), reaching);
        if (reaching == 0) {
            problems.add("种子 " + seed + " 没有一条路接到镇的城门（区域里 " + result.routes().size() + " 条路）");
        }
        return true;
    }
}
