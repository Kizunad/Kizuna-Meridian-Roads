package dev.kizuna.meridian.roads.world;

import dev.kizuna.meridian.roads.plan.Raster;
import dev.kizuna.meridian.roads.plan.Rect;
import dev.kizuna.meridian.roads.plan.RoadKind;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.NbtOps;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 铺路的 GameTest。真实地形的用例用种子单造一份原版主世界生成器（测试世界本身是超平坦），只算不建区块；
 * 铺设的用例在离夹具很远的超平坦地上自己垫出坡、自己给路线。
 */
public final class RoadsGameTest {
    private static final Logger LOGGER = LoggerFactory.getLogger("meridian_roads");
    private static final long[] SEEDS = {20261203L, 7L};
    private static final int REMOTE = 40_000;
    /** 测试服不等墙钟，一刻很快（600000 刻只有两分钟墙钟），所以刻数给到够大，真正的时限按墙钟算。 */
    private static final int PLAN_TICKS = 100_000_000;
    /** 规划加重算的墙钟上限：每颗种子 20 分钟（排队机器忙时问地形会慢到平时的八九倍）。 */
    private static final long PLAN_WALL_NANOS = 20L * 60 * 1_000_000_000L * SEEDS.length;
    /** 规划的区域：离测试场地很远，规划期间这一片（连四周两圈区域）载入了哪块区块都算错。 */
    private static final int PLAN_REGION = 20;
    private static final java.util.concurrent.atomic.AtomicInteger WINDOW_LOADS = new java.util.concurrent.atomic.AtomicInteger();
    /** 补铺用例盯着的路上区块：载入时记下调用栈。 */
    private static final Map<Long, Boolean> WATCH = new java.util.concurrent.ConcurrentHashMap<>();
    /** 调用栈里有铺路代码的载入（就是为铺路去载入了区块）。 */
    private static final List<String> LOADED_BY_ROADS = java.util.Collections.synchronizedList(new ArrayList<>());
    private static final java.util.Set<String> ROAD_CODE = java.util.Set.of("Paver", "Backfill", "Roads", "Waysides", "RoadFeature");

    static {
        // 规划窗口里的区块一旦载入就记一次（别的用例的区块都不在这片里）。
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents.CHUNK_LOAD.register((level, chunk, generated) -> {
            int region = PLAN_REGION;
            int fromChunk = (region - 2) * Forecast.REGION_CHUNKS;
            int toChunk = (region + 3) * Forecast.REGION_CHUNKS;
            var pos = chunk.getPos();
            if (pos.x() >= fromChunk && pos.x() < toChunk && pos.z() >= fromChunk && pos.z() < toChunk) {
                WINDOW_LOADS.incrementAndGet();
            }
            if (WATCH.containsKey(Raster.chunk(pos.x(), pos.z()))) {
                List<String> frames = StackWalker.getInstance().walk(stack -> stack
                        .map(frame -> frame.getClassName().substring(frame.getClassName().lastIndexOf('.') + 1) + "." + frame.getMethodName())
                        .limit(40).toList());
                String trace = String.join(" < ", frames);
                LOGGER.info("铺路 GameTest：路上的区块 {},{} 载入了，调用栈 {}", pos.x(), pos.z(), trace);
                boolean ours = frames.stream().map(frame -> frame.substring(0, frame.indexOf('.')).split("\\$")[0])
                        .anyMatch(ROAD_CODE::contains);
                if (ours) {
                    LOADED_BY_ROADS.add(pos.x() + "," + pos.z() + "（" + trace + "）");
                }
            }
        });
    }

    /** 用种子造一份原版主世界的推算部件（不建世界、不建区块）。 */
    static Forecast.Sources overworld(ServerLevel level, long seed) {
        var registries = level.registryAccess();
        var biomes = MultiNoiseBiomeSource.createFromPreset(registries
                .lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST)
                .getOrThrow(MultiNoiseBiomeSourceParameterLists.OVERWORLD));
        var generator = new NoiseBasedChunkGenerator(biomes,
                registries.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD));
        var random = RandomState.create(registries, NoiseGeneratorSettings.OVERWORLD, seed);
        var structures = generator.createState(registries.lookupOrThrow(Registries.STRUCTURE_SET), random, seed);
        return new Forecast.Sources(registries, generator, random, structures, level.getStructureManager(), level, seed);
    }

    /**
     * 两个种子各规划一块区域（后台线程）：每个村都有一条路通出去（1500 格内确实什么都没有的除外）；
     * 路面不穿任何推算出的建筑；同一种子再算一遍，路线一模一样；规划期间这一片一块区块也没载入。
     */
    @GameTest(maxTicks = PLAN_TICKS)
    public void planningConnectsVillagesWithoutTouchingChunks(GameTestHelper test) {
        ServerLevel level = test.getLevel();
        int loadsBefore = WINDOW_LOADS.get();
        List<String> problems = java.util.Collections.synchronizedList(new ArrayList<>());
        long started = System.nanoTime();
        CompletableFuture<Void> job = CompletableFuture.runAsync(() -> {
            for (long seed : SEEDS) {
                LOGGER.info("铺路 GameTest：种子 {} 开始规划（已过 {} s）", seed, (System.nanoTime() - started) / 1_000_000_000L);
                problems.addAll(checkSeed(level, seed));
            }
        });
        // 按墙钟判：算完就验，过了时限就判没算完。不用 onEachTick：它按 maxTicks 预先给每一刻登记一项，一亿刻撑爆了堆。
        test.startSequence()
                .thenWaitUntil(() -> test.assertTrue(job.isDone() || System.nanoTime() - started > PLAN_WALL_NANOS,
                        "规划还在算"))
                .thenExecute(() -> {
                    if (!job.isDone()) {
                        test.fail("规划 " + PLAN_WALL_NANOS / 60_000_000_000L + " 分钟墙钟（每颗种子 20 分钟）还没算完（看日志里「铺路推算：」「铺路规划：」各行）");
                    }
                    try {
                        job.join();
                    } catch (RuntimeException error) {
                        LOGGER.error("铺路 GameTest：规划出错", error);
                        test.fail("规划出错：" + error);
                    }
                    LOGGER.info("铺路 GameTest：两颗种子共用了 {} s", (System.nanoTime() - started) / 1_000_000_000L);
                    if (WINDOW_LOADS.get() != loadsBefore) {
                        test.fail("规划期间这一片载入了 " + (WINDOW_LOADS.get() - loadsBefore) + " 块区块");
                    }
                    if (!problems.isEmpty()) {
                        test.fail(String.join("；", problems));
                    }
                })
                .thenSucceed();
    }

    private static List<String> checkSeed(ServerLevel level, long seed) {
        List<String> problems = new ArrayList<>();
        Forecast.Sources sources = overworld(level, seed);
        RoadStats stats = new RoadStats();
        Planner planner = new Planner(sources, stats);
        long started = System.nanoTime();
        Planner.Result result = planner.region(PLAN_REGION, PLAN_REGION, List.of());
        long millis = (System.nanoTime() - started) / 1_000_000;
        List<Settlement> near = planner.near(PLAN_REGION, PLAN_REGION);
        List<Settlement> villages = planner.villages(PLAN_REGION, PLAN_REGION).stream().filter(s -> s.kind().village()).toList();
        long posts = near.stream().filter(s -> s.kind() == Settlement.Kind.POST).count();
        LOGGER.info("铺路 GameTest：种子 {} 区域 20,20 规划 {} ms（推算聚落 {} ms，问地形 {} 列 {} ms），本区域 {} 个村，五乘五区域 {} 座驿站，{} 条路",
                seed, millis, stats.forecastNanos.get() / 1_000_000, stats.terrainSamples.get(),
                stats.terrainNanos.get() / 1_000_000, villages.size(), posts, result.routes().size());
        for (Planner.Planned planned : result.routes()) {
            Route route = planned.route();
            LOGGER.info("  {} {} — {}：{}", route.id, route.from, route.to,
                    route.failed() ? "失败 " + route.failure : Math.round(route.length()) + " 格，过水 " + route.crossingCount()
                            + " 处" + (route.pavilion.isPresent() ? "，路亭 " + route.pavilion.get().origin().toShortString() : ""));
        }
        String tag = "种子 " + seed + "：";
        // 连通：每个村都有一条以它开头（或以它为一头）的、修成了的路；修不成的只能是 1500 格内确实没有可连的。
        for (Settlement village : villages) {
            Optional<Route> out = result.routes().stream().map(Planner.Planned::route)
                    .filter(route -> route.id.contains(village.id()))
                    .min(java.util.Comparator.comparing(Route::failed));
            if (out.isEmpty()) {
                problems.add(tag + village.id() + " 没有路");
            } else if (out.get().failed()) {
                boolean lonely = near.stream().noneMatch(other -> other != village
                        && (other.kind().village() || other.kind() == Settlement.Kind.POST)
                        && village.distance(other.x(), other.z()) <= Planner.MAX_LINK);
                if (!lonely) {
                    problems.add(tag + village.id() + " 的路没修成：" + out.get().failure);
                }
            }
        }
        // 不穿建筑：路面格子不落在任何推算出的建筑里。建筑取路经过的各区域（连伸出边界 128 格的）里推算出的全部，
        // 不走规划器的分桶，自己按区域收。
        java.util.Set<Long> regions = new java.util.TreeSet<>();
        for (Planner.Planned planned : result.routes()) {
            for (int[] point : planned.route().points()) {
                for (int ox = -128; ox <= 128; ox += 128) {
                    for (int oz = -128; oz <= 128; oz += 128) {
                        regions.add(Forecast.region(Forecast.regionOf(point[0] + ox), Forecast.regionOf(point[1] + oz)));
                    }
                }
            }
        }
        List<Rect> buildings = regions.stream()
                .flatMap(region -> planner.forecast(Raster.chunkX(region), Raster.chunkZ(region)).stream())
                .flatMap(s -> s.buildings().stream()).toList();
        for (Planner.Planned planned : result.routes()) {
            for (List<Raster.Cell> cells : planned.route().cells().values()) {
                for (Raster.Cell cell : cells) {
                    for (Rect building : buildings) {
                        if (building.contains(cell.x(), cell.z())) {
                            problems.add(tag + planned.route().id + " 穿过建筑 " + building + " 于 " + cell.x() + "," + cell.z());
                            break;
                        }
                    }
                }
            }
        }
        // 稳定：换一个规划器（空缓存）重算，同样的路、同样的折线。
        LOGGER.info("铺路 GameTest：种子 {} 重算一遍查稳定", seed);
        // 推算是原版的结构判定，本身确定；这里查的是寻路和连法，所以新规划器共用推算结果，省掉再推算一遍。
        Planner.Result again = planner.sharingForecasts(new RoadStats()).region(PLAN_REGION, PLAN_REGION, List.of());
        if (again.routes().size() != result.routes().size()) {
            problems.add(tag + "重算后路数从 " + result.routes().size() + " 变成 " + again.routes().size());
        } else {
            for (int i = 0; i < again.routes().size(); i++) {
                Route a = result.routes().get(i).route();
                Route b = again.routes().get(i).route();
                if (!a.id.equals(b.id) || !java.util.Arrays.deepEquals(a.points().toArray(), b.points().toArray())) {
                    problems.add(tag + "重算后 " + a.id + " 变了");
                }
            }
        }
        return problems;
    }

    /** 坡上有半砖：一级一格高的台阶横在路上，低的那格上面补半砖；路面换成路的材料，草清掉。 */
    @GameTest(maxTicks = 400)
    public void slopeGetsHalfSlab(GameTestHelper test) {
        ServerLevel level = test.getLevel();
        BlockPos base = chunkCorner(test, 0);
        level.setChunkForced(base.getX() >> 4, base.getZ() >> 4, true);
        int y = base.getY();
        // 西半边地面在 y，东半边高一格；整块草地，路沿 x 从西走到东（同一块区块里）。
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                int top = x < 8 ? y : y + 1;
                for (int h = y - 2; h <= top; h++) {
                    level.setBlock(base.offset(x, h - y, z), h == top ? Blocks.GRASS_BLOCK.defaultBlockState()
                            : Blocks.DIRT.defaultBlockState(), 2);
                }
                for (int h = top + 1; h <= y + 6; h++) {
                    level.setBlock(base.offset(x, h - y, z), h == top + 1 && z == 8 && x == 3 ? Blocks.SHORT_GRASS.defaultBlockState()
                            : Blocks.AIR.defaultBlockState(), 2);
                }
            }
        }
        Route route = Route.planned("test:slope", RoadKind.PATH, "西", "东",
                List.of(new int[] {base.getX() + 1, base.getZ() + 8}, new int[] {base.getX() + 14, base.getZ() + 8}),
                Optional.empty(), new int[0]);
        long chunk = Raster.chunk(base.getX() >> 4, base.getZ() >> 4);
        Paver.Job job = new Paver.Job(route, chunk);
        while (!job.step(level, Backfill.FLAGS, Paver.SLICE)) {
            // 一份接一份。
        }
        var below = level.getBlockState(base.offset(7, 1, 8));
        test.assertTrue(below.is(Blocks.COBBLESTONE_SLAB) || below.is(Blocks.MOSSY_COBBLESTONE_SLAB),
                "台阶下那格上面应是半砖，是 " + below);
        test.assertTrue(below.getValue(SlabBlock.TYPE) == SlabType.BOTTOM, "应是下半砖");
        var road = level.getBlockState(base.offset(3, 0, 8));
        test.assertTrue(road.is(Blocks.DIRT_PATH) || road.is(Blocks.COARSE_DIRT), "路面应换成土径或砂土，是 " + road);
        var high = level.getBlockState(base.offset(12, 1, 8));
        test.assertTrue(high.is(Blocks.DIRT_PATH) || high.is(Blocks.COARSE_DIRT), "高处路面应是土径或砂土，是 " + high);
        test.assertTrue(level.getBlockState(base.offset(9, 2, 8)).isAir(), "高处路面上不该有半砖");
        test.assertTrue(level.getBlockState(base.offset(3, 1, 8)).isAir(), "路面上的草应清掉");
        level.setChunkForced(base.getX() >> 4, base.getZ() >> 4, false);
        test.succeed();
    }

    /** 坡正好跨在区块边上：低的那块单独铺，也看得见邻块高一格的路面，边上那格照样补半砖（orch 12-18 ③，走得上去）。 */
    @GameTest(maxTicks = 400)
    public void slopeAcrossChunksGetsHalfSlab(GameTestHelper test) {
        ServerLevel level = test.getLevel();
        BlockPos low = chunkCorner(test, CROSS_PLOT);
        int cx = low.getX() >> 4;
        int cz = low.getZ() >> 4;
        level.setChunkForced(cx, cz, true);
        level.setChunkForced(cx + 1, cz, true);
        level.getChunk(cx + 1, cz);
        int y = low.getY();
        for (int x = 0; x < 32; x++) {
            for (int z = 0; z < 16; z++) {
                int top = x < 16 ? y : y + 1;
                for (int h = y - 2; h <= y + 6; h++) {
                    level.setBlock(low.offset(x, h - y, z), h == top ? Blocks.GRASS_BLOCK.defaultBlockState()
                            : h < top ? Blocks.DIRT.defaultBlockState() : Blocks.AIR.defaultBlockState(), 2);
                }
            }
        }
        Route route = Route.planned("test:cross", RoadKind.PATH, "西", "东",
                List.of(new int[] {low.getX() + 2, low.getZ() + 8}, new int[] {low.getX() + 29, low.getZ() + 8}),
                Optional.empty(), new int[0]);
        Paver.Job job = new Paver.Job(route, Raster.chunk(cx, cz));
        while (!job.step(level, Backfill.FLAGS, Paver.SLICE)) {
            // 一份接一份。
        }
        var edge = level.getBlockState(low.offset(15, 1, 8));
        test.assertTrue(edge.is(Blocks.COBBLESTONE_SLAB) || edge.is(Blocks.MOSSY_COBBLESTONE_SLAB), "区块边上那格应补半砖，是 " + edge);
        test.assertTrue(level.getBlockState(low.offset(14, 1, 8)).isAir(), "离坡两格的不该有半砖");
        test.assertTrue(level.getBlockState(low.offset(16, 1, 8)).is(Blocks.GRASS_BLOCK), "邻块不归这一份铺");
        level.setChunkForced(cx, cz, false);
        level.setChunkForced(cx + 1, cz, false);
        test.succeed();
    }

    /**
     * 先去过、后铺路：区块先载入（强制载入），之后才收下一条穿过它的路；补铺在主线程按预算把这块铺上，
     * 没载入的那块不去载入、不生成；铺完记进已铺。
     */
    @GameTest(maxTicks = 1200)
    public void visitedChunkIsBackfilledUnloadedIsLeftAlone(GameTestHelper test) {
        ServerLevel level = test.getLevel();
        Roads roads = Roads.current();
        test.assertTrue(roads != null, "铺路没开");
        BlockPos base = chunkCorner(test, 1);
        int cx = base.getX() >> 4;
        int cz = base.getZ() >> 4;
        level.setChunkForced(cx, cz, true);
        int y = base.getY();
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                level.setBlock(base.offset(x, -1, z), Blocks.DIRT.defaultBlockState(), 2);
                level.setBlock(base.offset(x, 0, z), Blocks.GRASS_BLOCK.defaultBlockState(), 2);
                for (int h = 1; h <= 4; h++) {
                    level.setBlock(base.offset(x, h, z), Blocks.AIR.defaultBlockState(), 2);
                }
            }
        }
        // 路从这块一直往东伸进 40 块以外从没载入过的地方。
        int farX = base.getX() + 16 * 40;
        Route route = Route.planned("test:backfill", RoadKind.TRUNK, "西头", "东头",
                List.of(new int[] {base.getX() + 2, base.getZ() + 8}, new int[] {farX, base.getZ() + 8}),
                Optional.empty(), new int[0]);
        long here = Raster.chunk(cx, cz);
        long far = Raster.chunk(farX >> 4, cz);
        test.assertTrue(level.getChunkSource().getChunkNow(farX >> 4, cz) == null, "远处那块事先就载入了");
        for (long chunk : route.chunks()) {
            if (chunk != here) {
                WATCH.put(chunk, true);
            }
        }
        roads.adoptForTest(route, Forecast.regionOf(base.getX()), Forecast.regionOf(base.getZ()));
        // 补铺的统计只在铺完后记一行（succeedWhen 每刻都会再跑一遍）。
        java.util.concurrent.atomic.AtomicBoolean reported = new java.util.concurrent.atomic.AtomicBoolean();
        test.succeedWhen(() -> {
            test.assertTrue(route.paved.contains(here), "载入了的那块还没补铺");
            var surface = level.getBlockState(base.offset(5, 0, 8));
            test.assertTrue(surface.is(Blocks.GRAVEL) || surface.is(Blocks.COARSE_DIRT) || surface.is(Blocks.COBBLESTONE)
                    || surface.is(Blocks.MOSSY_COBBLESTONE), "官道路面是 " + surface);
            test.assertFalse(route.paved.contains(far), "没载入的那块不该铺");
            test.assertTrue(level.getChunkSource().getChunkNow(farX >> 4, cz) == null, "为铺路载入了远处的区块");
            // 路上别的区块有可能因为强制载入的票往外扩而载入（不归铺路管）；只认调用栈里有铺路代码的载入。
            test.assertTrue(LOADED_BY_ROADS.isEmpty(), "为铺路载入了区块 " + String.join("；", LOADED_BY_ROADS));
            for (long chunk : route.chunks()) {
                boolean loaded = level.getChunkSource().getChunkNow(Raster.chunkX(chunk), Raster.chunkZ(chunk)) != null;
                test.assertTrue(!route.paved.contains(chunk) || chunk == here || loaded,
                        "没载入的区块 " + Raster.chunkX(chunk) + "," + Raster.chunkZ(chunk) + " 记成铺过了");
            }
            WATCH.clear();
            long ticks = Math.max(1, roads.stats.backfillTicks.get());
            // 判主线程 CPU 时间：墙钟会把机器忙时被抢走的时间、GC 停顿也算进来（12-07 一刻墙钟 284 ms，
            // 同时服务器落后两秒）。墙钟照样记进日志，交付里两样都报。
            String cpu = "补铺最慢一刻 CPU " + roads.stats.slowestBackfillCpu.get() / 1000 + " µs（墙钟 "
                    + roads.stats.slowestBackfillTick.get() / 1000 + " µs）";
            if (!reported.getAndSet(true)) {
                LOGGER.info("铺路 GameTest：补铺 {} 刻，墙钟平均 {} µs、最慢 {} µs、超 2 ms 的 {} 刻；CPU 平均 {} µs、最慢 {} µs", ticks,
                        roads.stats.backfillNanos.get() / ticks / 1000, roads.stats.slowestBackfillTick.get() / 1000,
                        roads.stats.overBudgetTicks.get(), roads.stats.backfillCpuNanos.get() / ticks / 1000,
                        roads.stats.slowestBackfillCpu.get() / 1000);
            }
            test.assertTrue(roads.stats.slowestBackfillCpu.get() <= 2 * Backfill.BUDGET_NANOS, cpu);
            level.setChunkForced(cx, cz, false);
        });
    }

    /** 重进世界路线不变：存档编解码一轮，折线、过水段、路亭、已铺区块都一样。 */
    @GameTest(maxTicks = 100)
    public void savedRoutesSurviveReload(GameTestHelper test) {
        Route route = Route.planned("test:reload", RoadKind.PATH, "甲", "乙",
                List.of(new int[] {0, 0}, new int[] {40, 3}, new int[] {90, 10}),
                Optional.of(new Route.Pavilion(Waysides.Kiosk.TEA.template, new BlockPos(30, 70, 8),
                        net.minecraft.world.level.block.Rotation.CLOCKWISE_90, Waysides.Kiosk.TEA.size)), new int[] {20, 31, 9});
        route.paved.add(Raster.chunk(1, 0));
        var tag = Route.CODEC.encodeStart(NbtOps.INSTANCE, route).getOrThrow();
        Route back = Route.CODEC.parse(NbtOps.INSTANCE, tag).getOrThrow();
        test.assertTrue(java.util.Arrays.deepEquals(route.points().toArray(), back.points().toArray()), "折线变了");
        test.assertTrue(back.pavilion.equals(route.pavilion), "路亭变了");
        test.assertTrue(back.crossingWidth(25) == 9 && back.crossingWidth(40) == 0, "过水段变了");
        test.assertTrue(back.paved.equals(route.paved), "已铺区块变了");
        test.assertTrue(back.cells().keySet().equals(route.cells().keySet()), "路面区块变了");
        Map<Long, List<Raster.Cell>> cells = back.cells();
        test.assertTrue(!cells.isEmpty(), "没有路面");
        test.succeed();
    }

    /** 跨区块那条用例占的场地号（别的用例用 0 起的小号）。 */
    private static final int CROSS_PLOT = 12;

    /** 离夹具很远的一块区块（按 slot 错开），返回区块西北角、测试地面那一层。 */
    private static BlockPos chunkCorner(GameTestHelper test, int slot) {
        BlockPos origin = test.absolutePos(BlockPos.ZERO);
        int x = ((origin.getX() + REMOTE) >> 4 << 4) + slot * 16 * 64;
        int z = (origin.getZ() + REMOTE) >> 4 << 4;
        return new BlockPos(x, origin.getY(), z);
    }

    /**
     * 由近及远（orch 12-16）：玩家在甲地、甲地正中那块还在算时走到乙地，算完下一块是乙地的，甲地剩下 8 块不再排；
     * 乙地 9 块算完后玩家回到甲地，甲地剩下的照样排上、算完，路照样补铺。区域规划用替身（真算一块要几分钟），
     * 替身照样在规划线程上跑、经同一套排程和收结果。
     */
    @GameTest(maxTicks = PLAN_TICKS)
    public void regionsLeftBehindArePlannedAndPavedOnReturn(GameTestHelper test) {
        ServerLevel level = test.getLevel();
        Roads roads = Roads.current();
        test.assertTrue(roads != null, "铺路没开");
        int a = 1500 + (int) Math.floorMod(System.nanoTime(), 40L) * 30;
        int b = a + 10;
        java.util.concurrent.CountDownLatch hold = new java.util.concurrent.CountDownLatch(1);
        List<Long> order = java.util.Collections.synchronizedList(new ArrayList<>());
        Map<Long, Route> routes = new java.util.HashMap<>();
        List<long[]> ringA = new ArrayList<>();
        List<long[]> ringB = new ArrayList<>();
        for (int[] center : new int[][] {{a, a}, {b, a}}) {
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    int x = center[0] + dx;
                    int z = center[1] + dz;
                    long key = Forecast.region(x, z);
                    (center[0] == a ? ringA : ringB).add(new long[] {x, z});
                    int bx = x * Forecast.REGION + 1000;
                    int bz = z * Forecast.REGION + 1000;
                    Route route = Route.planned("test:planorder_" + x + "_" + z, RoadKind.TRUNK, "甲", "乙",
                            List.of(new int[] {bx, bz}, new int[] {bx + 40, bz}), Optional.empty(), new int[0]);
                    routes.put(key, route);
                    boolean first = x == a && z == a;
                    roads.testRegions.put(key, () -> {
                        order.add(key);
                        if (first) {
                            try {
                                hold.await();
                            } catch (InterruptedException error) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        return new Planner.Result(key, List.of(new Planner.Planned(Optional.of(new long[] {x, z}), route)), 0);
                    });
                }
            }
        }
        long started = System.nanoTime();
        int[] atA = {a * Forecast.REGION + Forecast.REGION / 2, a * Forecast.REGION + Forecast.REGION / 2};
        int[] atB = {b * Forecast.REGION + Forecast.REGION / 2, a * Forecast.REGION + Forecast.REGION / 2};
        java.util.function.Predicate<List<long[]>> allPlanned = ring -> ring.stream()
                .allMatch(r -> RoadData.region(level, (int) r[0], (int) r[1]).planned());
        long[] paveChunk = new long[1];
        Runnable cleanup = () -> {
            hold.countDown();
            roads.testViewers.clear();
            ringA.forEach(r -> roads.testRegions.remove(Forecast.region((int) r[0], (int) r[1])));
            ringB.forEach(r -> roads.testRegions.remove(Forecast.region((int) r[0], (int) r[1])));
            if (paveChunk[0] != 0) {
                level.setChunkForced(Raster.chunkX(paveChunk[0]), Raster.chunkZ(paveChunk[0]), false);
            }
        };
        java.util.function.BooleanSupplier late = () -> System.nanoTime() - started > PLAN_WALL_NANOS;
        roads.testViewers.add(atA);
        test.startSequence()
                // 一、站甲地：甲地正中那块交给后台（它卡在替身里，规划线程算着）。前面有真活（江湖官道）就等它算完。
                .thenWaitUntil(() -> test.assertTrue(order.contains(Forecast.region(a, a)) || late.getAsBoolean(), "甲地正中还没排上"))
                .thenExecute(() -> {
                    if (!order.contains(Forecast.region(a, a))) {
                        cleanup.run();
                        test.fail("甲地正中 " + PLAN_WALL_NANOS / 60_000_000_000L + " 分钟没排上");
                    }
                    test.assertTrue(order.size() == 1, "甲地正中算着时又交了别的：" + order.size());
                    // 二、走到乙地，再放甲地正中算完。
                    roads.testViewers.clear();
                    roads.testViewers.add(atB);
                    hold.countDown();
                })
                .thenWaitUntil(() -> test.assertTrue(allPlanned.test(ringB) || late.getAsBoolean(), "乙地九块还没算完"))
                .thenExecute(() -> {
                    if (!allPlanned.test(ringB)) {
                        cleanup.run();
                        test.fail("乙地九块没算完");
                    }
                    List<Long> after = List.copyOf(order.subList(1, order.size()));
                    test.assertTrue(after.size() == 9, "离开甲地后交了 " + after.size() + " 块（该是乙地 9 块）");
                    test.assertTrue(after.getFirst() == Forecast.region(b, a), "走到乙地后先算的不是乙地正中");
                    long leftBehind = ringA.stream().filter(r -> RoadData.region(level, (int) r[0], (int) r[1]).planned()).count();
                    test.assertTrue(leftBehind == 1, "人在乙地时甲地算了 " + leftBehind + " 块（只该有先前在算的正中那块）");
                    // 三、回到甲地。
                    roads.testViewers.clear();
                    roads.testViewers.add(atA);
                })
                .thenWaitUntil(() -> test.assertTrue(allPlanned.test(ringA) || late.getAsBoolean(), "回到甲地，甲地还没算完"))
                .thenExecute(() -> {
                    if (!allPlanned.test(ringA)) {
                        cleanup.run();
                        test.fail("回到甲地后甲地九块没算完");
                    }
                    // 四、甲地东边那块（先前被跳过的）的路：载入它起头的区块，等补铺。
                    Route route = routes.get(Forecast.region(a + 1, a));
                    test.assertTrue(roads.routes().contains(route), "先前被跳过的那块的路没收进路网");
                    int[] start = route.points().getFirst();
                    paveChunk[0] = Raster.chunk(start[0] >> 4, start[1] >> 4);
                    level.setChunkForced(start[0] >> 4, start[1] >> 4, true);
                })
                .thenWaitUntil(() -> test.assertTrue(routes.get(Forecast.region(a + 1, a)).paved.contains(paveChunk[0]) || late.getAsBoolean(),
                        "先前被跳过的那块的路还没补铺"))
                .thenExecute(() -> {
                    boolean paved = routes.get(Forecast.region(a + 1, a)).paved.contains(paveChunk[0]);
                    cleanup.run();
                    test.assertTrue(paved, "先前被跳过的那块的路没补铺");
                })
                .thenSucceed();
    }
}
