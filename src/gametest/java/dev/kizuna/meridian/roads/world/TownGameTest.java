package dev.kizuna.meridian.roads.world;

import dev.kizuna.meridian.roads.plan.Raster;
import dev.kizuna.meridian.roads.plan.Rect;
import dev.kizuna.meridian.roads.town.TestTown;
import dev.kizuna.meridian.story.api.JianghuSites;
import dev.kizuna.meridian.wildhouses.api.WildSettlement;
import dev.kizuna.meridian.wildhouses.api.WildSettlements;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.pieces.PiecesContainer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 路网和镇（测试镇只有占地和城门）：落地后登记成聚落、铺路避让；选址让开江湖布局；路网的路接到城门、不进城。 */
public final class TownGameTest {
    private static final Logger LOGGER = LoggerFactory.getLogger("meridian_roads");
    /** 落镇的地方：离夹具和别的用例都远。 */
    private static final int FAR = 52_000;
    private static final long LAYOUT_SEED = 20261215L;
    private static final long[] SEEDS = {20261203L, 7L, 42L};
    private static final int PLAN_TICKS = 100_000_000;
    private static final long PLAN_WALL_NANOS = 30L * 60 * 1_000_000_000L;

    /** 镇落地：登记进野外聚落，四座城门都在镇外；铺路看得见它的占地，镇外照铺。 */
    @GameTest(maxTicks = 2400)
    public void placedTownRegistersItsGatesAndKeepsRoadsOut(GameTestHelper test) {
        ServerLevel level = test.getLevel();
        TestTown town = (TestTown) level.registryAccess().lookupOrThrow(Registries.STRUCTURE).getValue(TestTown.KIND);
        test.assertTrue(town != null, "测试镇的结构没注册上");
        ChunkPos chunk = new ChunkPos(FAR >> 4, FAR >> 4);
        TestTown.Area area = TestTown.area(chunk);
        for (int cx = (area.x0() >> 4) - 1; cx <= (area.x1() >> 4) + 1; cx++) {
            for (int cz = (area.z0() >> 4) - 1; cz <= (area.z1() >> 4) + 1; cz++) {
                level.getChunk(cx, cz);
            }
        }
        int baseY = level.getHeight(Heightmap.Types.WORLD_SURFACE, chunk.getMiddleBlockX(), chunk.getMiddleBlockZ()) - 1;
        List<StructurePiece> pieces = List.of(TestTown.mark(chunk, baseY));
        StructureStart start = new StructureStart(town, chunk, 0, new PiecesContainer(pieces));
        BoundingBox all = start.getBoundingBox();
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
                    WildSettlement placed = WildSettlements.byId(level, id).orElseThrow();
                    test.assertTrue(placed.gates().size() == 4, "城门 " + placed.gates().size() + " 个");
                    for (BlockPos gate : placed.gates()) {
                        test.assertFalse(placed.bounds().isInside(gate), "城门在镇里：" + gate);
                    }
                })
                .thenSucceed();
    }

    /** 选址：候选点只由种子定；压了江湖布局的据点、路亭就让给下一个候选点。 */
    @GameTest
    public void townSitesComeFromTheSeedAndYieldToTheStoryLayout(GameTestHelper test) {
        List<ChunkPos> sites = TestTown.candidates(LAYOUT_SEED);
        test.assertTrue(sites.equals(TestTown.candidates(LAYOUT_SEED)), "同一种子的候选点不一样");
        test.assertTrue(new HashSet<>(sites).size() == sites.size(), "候选点有重复：" + sites);
        TestTown.Area first = TestTown.area(sites.get(0));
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
