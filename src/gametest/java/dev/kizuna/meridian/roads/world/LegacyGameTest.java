package dev.kizuna.meridian.roads.world;

import dev.kizuna.meridian.roads.api.RoadTownsForTest;
import dev.kizuna.meridian.roads.plan.Raster;
import dev.kizuna.meridian.roads.town.TestTown;
import dev.kizuna.meridian.wildhouses.api.WildWorldgen;
import dev.kizuna.meridian.wildhouses.world.SiteLedger;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 0.1.1 老存档：
 * <ol>
 *   <li>没有镇登记时（0.1.2 正式 JAR 的状态），同一种子推算出的聚落、驿站、路口和每条路，和 0.1.1（Roads 2492135、
 *       Wild-Houses 639393a）逐项相同。对照表 {@code release011/roads-<种子>.txt} 是在 0.1.1 的代码上跑本用例的
 *       「记录模式」录下的；</li>
 *   <li>以后有镇登记进来：老存档里作废的镇址（Wild-Houses SiteLedger），路网既不推算它、镇也不落在那里；九个全作废时
 *       镇落到外圈，照样是官道端点；已规划区域的老路一条不改；推算出的镇报给剧情，榜文上听说得到；</li>
 *   <li>新世界开服时，镇的候选点全部在载入时就定成能落。</li>
 * </ol>
 * 独占一个环境：第一条要临时撤掉测试镇的登记，第二条要临时作废种子 20261203 的镇址，别的用例同时在算会被搅。
 */
public final class LegacyGameTest {
    private static final Logger LOGGER = LoggerFactory.getLogger("meridian_roads");
    /** 和 RoadsGameTest 同样的两颗种子、同一块区域。 */
    private static final long[] SEEDS = {20261203L, 7L};
    private static final int REGION = 20;
    private static final int PLAN_TICKS = 100_000_000;
    private static final long PLAN_WALL_NANOS = 40L * 60 * 1_000_000_000L;
    static final String RECORD = "0.1.1 路网对照|";

    /** 撤掉全部镇登记是全局的，单独一个环境（一批），不和别的用例同时跑。 */
    @GameTest(maxTicks = PLAN_TICKS, environment = "meridian_roads_gametest:legacy_bare")
    public void withoutTownsTheForecastMatchesRelease011(GameTestHelper test) {
        ServerLevel level = test.getLevel();
        long started = System.nanoTime();
        CompletableFuture<List<String>> job = CompletableFuture.supplyAsync(() -> RoadTownsForTest.withoutTowns(() -> {
            List<String> problems = new ArrayList<>();
            for (long seed : SEEDS) {
                List<String> lines = fingerprint(level, seed);
                List<String> want = golden(seed);
                if (want == null) {
                    lines.forEach(line -> LOGGER.info("{}{}|{}", RECORD, seed, line));
                    problems.add("种子 " + seed + " 没有 0.1.1 对照表（记录模式，已把本次结果写进日志）");
                    continue;
                }
                int diffs = 0;
                for (int i = 0; i < Math.max(lines.size(), want.size()); i++) {
                    String got = i < lines.size() ? lines.get(i) : "（缺）";
                    String old = i < want.size() ? want.get(i) : "（缺）";
                    if (!got.equals(old)) {
                        if (diffs++ < 5) {
                            problems.add("种子 " + seed + " 第 " + (i + 1) + " 项：0.1.1「" + old + "」，现在「" + got + "」");
                        }
                    }
                }
                LOGGER.info("老存档对照：种子 {} 共 {} 项，和 0.1.1 不同 {} 项", seed, lines.size(), diffs);
            }
            return problems;
        }));
        test.startSequence()
                .thenWaitUntil(() -> test.assertTrue(job.isDone() || System.nanoTime() - started > PLAN_WALL_NANOS, "规划还在算"))
                .thenExecute(() -> {
                    if (!job.isDone()) {
                        test.fail("老存档对照 40 分钟墙钟没算完");
                    }
                    List<String> problems = job.join();
                    if (!problems.isEmpty()) {
                        test.fail(String.join("；", problems));
                    }
                })
                .thenSucceed();
    }

    /** 作废的镇址：路网推算不出那里的镇（推算和生成线程走的是同一个 findGenerationPoint，镇也不落在那里）。 */
    @GameTest(maxTicks = PLAN_TICKS, environment = "meridian_roads_gametest:legacy_ledger")
    public void closedTownSiteIsNeitherForecastNorBuilt(GameTestHelper test) {
        ServerLevel level = test.getLevel();
        long seed = SEEDS[0];
        long started = System.nanoTime();
        CompletableFuture<List<String>> job = CompletableFuture.supplyAsync(() -> {
            List<String> problems = new ArrayList<>();
            List<Settlement> before = towns(level, seed);
            if (before.size() != 1) {
                problems.add("对照：种子 " + seed + " 应当推算出一座镇，实际 " + before.size());
                return problems;
            }
            ChunkPos site = new ChunkPos(Math.floorDiv(before.getFirst().x(), 16), Math.floorDiv(before.getFirst().z(), 16));
            List<ChunkPos> rest = TestTown.candidates(seed).stream().filter(chunk -> !chunk.equals(site)).toList();
            SiteLedger.openForTest(seed, TestTown.KIND, rest);
            try {
                List<ChunkPos> open = WildWorldgen.openSites(TestTown.KIND, seed);
                if (open.contains(site) || open.size() != TestTown.candidates(seed).size() - 1) {
                    problems.add("作废后能落的候选点不对：" + open);
                }
                List<Settlement> after = towns(level, seed);
                for (Settlement town : after) {
                    ChunkPos at = new ChunkPos(Math.floorDiv(town.x(), 16), Math.floorDiv(town.z(), 16));
                    if (at.equals(site)) {
                        problems.add("作废的镇址还推算出了镇：" + town.id());
                    } else if (!open.contains(at)) {
                        problems.add("推算出的镇不在能落的候选点上：" + town.id());
                    }
                }
                LOGGER.info("老存档镇址：种子 {} 原镇在 {}，作废后推算出 {}", seed, site, after.stream().map(Settlement::id).toList());
            } finally {
                SiteLedger.openForTest(seed, TestTown.KIND, null);
            }
            return problems;
        });
        test.startSequence()
                .thenWaitUntil(() -> test.assertTrue(job.isDone() || System.nanoTime() - started > PLAN_WALL_NANOS, "推算还在算"))
                .thenExecute(() -> {
                    if (!job.isDone()) {
                        test.fail("镇址推算 40 分钟墙钟没算完");
                    }
                    List<String> problems = job.join();
                    if (!problems.isEmpty()) {
                        test.fail(String.join("；", problems));
                    }
                })
                .thenSucceed();
    }

    /**
     * 九个候选点全作废（跑得远的老玩家）：镇址账给出第一外圈，路网推算出的镇落在外圈的点上、是官道端点。
     * 几颗种子里只要有一颗的外圈放得下镇就算（外圈的地也要过同一套打分）。
     * 种子不和 {@link #closedTownSiteIsNeitherForecastNorBuilt} 共用：两条同批并行，都改按种子记的镇址账。
     */
    @GameTest(maxTicks = PLAN_TICKS, environment = "meridian_roads_gametest:legacy_ledger")
    public void allNineClosedTownMovesToTheOuterRing(GameTestHelper test) {
        ServerLevel level = test.getLevel();
        long started = System.nanoTime();
        CompletableFuture<List<String>> job = CompletableFuture.supplyAsync(() -> {
            List<String> problems = new ArrayList<>();
            for (long seed : new long[] {42L, 7L}) {
                List<ChunkPos> ring = TestTown.ring(seed, 1);
                SiteLedger.openForTest(seed, TestTown.KIND, ring);
                try {
                    var sources = RoadsGameTest.overworld(level, seed);
                    java.util.Set<Long> regions = new java.util.LinkedHashSet<>();
                    ring.forEach(chunk -> regions.add(ChunkPos.pack(Math.floorDiv(chunk.x(), Forecast.REGION_CHUNKS),
                            Math.floorDiv(chunk.z(), Forecast.REGION_CHUNKS))));
                    List<Settlement> towns = new ArrayList<>();
                    for (long region : regions) {
                        Forecast.region(sources, ChunkPos.getX(region), ChunkPos.getZ(region)).stream()
                                .filter(s -> s.kind() == Settlement.Kind.TOWN).forEach(towns::add);
                    }
                    LOGGER.info("老存档外扩：种子 {} 第一圈 {}，推算出 {}", seed, ring, towns.stream().map(Settlement::id).toList());
                    if (towns.isEmpty()) {
                        continue;
                    }
                    if (towns.size() != 1) {
                        problems.add("种子 " + seed + " 外圈推算出 " + towns.size() + " 座镇，应当一座");
                    }
                    for (Settlement town : towns) {
                        ChunkPos at = new ChunkPos(Math.floorDiv(town.x(), 16), Math.floorDiv(town.z(), 16));
                        if (!ring.contains(at)) {
                            problems.add("种子 " + seed + " 的镇不在外圈的点上：" + town.id());
                        }
                        if (!town.kind().hub() || town.doors().isEmpty()) {
                            problems.add("外圈的镇不是官道端点或没有城门：" + town.id());
                        }
                    }
                    return problems;
                } finally {
                    SiteLedger.openForTest(seed, TestTown.KIND, null);
                }
            }
            problems.add("几颗种子的第一外圈都放不下镇");
            return problems;
        });
        test.startSequence()
                .thenWaitUntil(() -> test.assertTrue(job.isDone() || System.nanoTime() - started > PLAN_WALL_NANOS, "推算还在算"))
                .thenExecute(() -> {
                    if (!job.isDone()) {
                        test.fail("外扩推算 40 分钟墙钟没算完");
                    }
                    List<String> problems = job.join();
                    if (!problems.isEmpty()) {
                        test.fail(String.join("；", problems));
                    }
                })
                .thenSucceed();
    }

    /** 老路一条不改：已规划的区域（存档里记着 planned）不再排规划，记着的路原样；没规划过的照排（对照）。 */
    @GameTest(environment = "meridian_roads_gametest:legacy")
    public void plannedRegionsAreNeverReplanned(GameTestHelper test) {
        ServerLevel level = test.getLevel();
        Roads roads = Roads.current();
        test.assertTrue(roads != null, "铺路没开");
        int base = 900 + (int) Math.floorMod(System.nanoTime(), 40L) * 3;
        RoadData old = RoadData.region(level, base, base);
        Route route = Route.planned("legacy_old_road_" + base, dev.kizuna.meridian.roads.plan.RoadKind.values()[0], "甲", "乙",
                List.of(new int[] {base * Forecast.REGION + 10, base * Forecast.REGION + 10},
                        new int[] {base * Forecast.REGION + 300, base * Forecast.REGION + 40}),
                java.util.Optional.empty(), new int[0]);
        old.add(route);
        old.markPlanned();
        var before = List.copyOf(old.routes());
        roads.planRegion(base, base);
        test.assertFalse(roads.planningRegion(base, base), "已规划的区域又排了规划");
        test.assertTrue(List.copyOf(RoadData.region(level, base, base).routes()).equals(before), "记着的老路变了");
        roads.planRegion(base + 1, base);
        test.assertTrue(roads.planningRegion(base + 1, base) || RoadData.region(level, base + 1, base).planned(),
                "对照：没规划过的区域没排上规划");
        test.succeed();
    }

    /** 镇定下来后报给剧情：开服推算出的每座镇都进了 TownNews（榜文上听说得到）。本世界种子推不出镇就只记一行。 */
    @GameTest(maxTicks = PLAN_TICKS, environment = "meridian_roads_gametest:legacy")
    public void townIsAnnouncedToStory(GameTestHelper test) {
        ServerLevel level = test.getLevel();
        test.assertTrue(Roads.current() != null, "铺路没开，没人报镇");
        long started = System.nanoTime();
        CompletableFuture<List<Settlement>> job = CompletableFuture.supplyAsync(() -> {
            List<Settlement> expected = new ArrayList<>();
            for (Settlement town : towns(level, level.getSeed(), WildWorldgen.openSites(TestTown.KIND, level.getSeed()))) {
                expected.add(town);
            }
            return expected;
        });
        test.startSequence()
                .thenWaitUntil(() -> test.assertTrue(job.isDone() || System.nanoTime() - started > PLAN_WALL_NANOS, "推算还在算"))
                .thenWaitUntil(() -> {
                    if (System.nanoTime() - started > PLAN_WALL_NANOS) {
                        test.fail("40 分钟墙钟内剧情没听说推算出的镇");
                    }
                    var heard = dev.kizuna.meridian.story.api.TownNews.all(level).stream()
                            .map(dev.kizuna.meridian.story.api.TownNews.Town::key).toList();
                    for (Settlement town : job.join()) {
                        test.assertTrue(heard.contains(town.id()), "剧情还没听说 " + town.id());
                    }
                })
                .thenExecute(() -> LOGGER.info("老存档：本世界推算出 {} 座镇，都已报给剧情", job.join().size()))
                .thenSucceed();
    }

    private static List<Settlement> towns(ServerLevel level, long seed, List<ChunkPos> sites) {
        var sources = RoadsGameTest.overworld(level, seed);
        java.util.Set<Long> regions = new java.util.LinkedHashSet<>();
        sites.forEach(chunk -> regions.add(ChunkPos.pack(Math.floorDiv(chunk.x(), Forecast.REGION_CHUNKS),
                Math.floorDiv(chunk.z(), Forecast.REGION_CHUNKS))));
        List<Settlement> out = new ArrayList<>();
        for (long region : regions) {
            Forecast.region(sources, ChunkPos.getX(region), ChunkPos.getZ(region)).stream()
                    .filter(s -> s.kind() == Settlement.Kind.TOWN).forEach(out::add);
        }
        return out;
    }

    /** 新世界：开服载入主世界时，镇的每个候选点都已定成能落（没有区块生成过）。 */
    @GameTest(environment = "meridian_roads_gametest:legacy")
    public void newWorldDecidesEveryTownSiteOpenAtLoad(GameTestHelper test) {
        ServerLevel level = test.getLevel();
        SiteLedger ledger = SiteLedger.of(level);
        for (ChunkPos site : TestTown.candidates(level.getSeed())) {
            var decision = ledger.decision(TestTown.KIND, site);
            test.assertTrue(decision.isPresent(), "候选点 " + site + " 载入时没定");
            test.assertTrue(decision.get(), "新世界的候选点 " + site + " 被作废了");
        }
        test.assertTrue(WildWorldgen.openSites(TestTown.KIND, level.getSeed()).equals(TestTown.candidates(level.getSeed())),
                "新世界能落的候选点少了");
        test.succeed();
    }

    private static List<Settlement> towns(ServerLevel level, long seed) {
        return Forecast.region(RoadsGameTest.overworld(level, seed), TestTown.SITE_REGION, TestTown.SITE_REGION).stream()
                .filter(settlement -> settlement.kind() == Settlement.Kind.TOWN).toList();
    }

    /**
     * 一颗种子在 {@link #REGION} 号区域的推算和规划，逐项一行：五乘五区域里的聚落（编号、种类、名字、中心、范围、路口，
     * 建筑数和建筑范围的摘要），本区域定下的每条路（编号、归属、种类、两头、失败原因、路亭、折点和路面格子的摘要）。
     */
    static List<String> fingerprint(ServerLevel level, long seed) {
        Forecast.Sources sources = RoadsGameTest.overworld(level, seed);
        // 对照表录的时候还没有要绕开的结构：路按不绕来比。没规划过的区域遇上新添的结构会绕，那是该变的；聚落一座不能变。
        Planner planner = new Planner(sources, new RoadStats()).sharingForecasts(new RoadStats(), List.of());
        Planner.Result result = planner.region(REGION, REGION, List.of());
        List<String> lines = new ArrayList<>();
        planner.near(REGION, REGION).stream().sorted(Comparator.comparing(Settlement::id)).forEach(s -> lines.add(
                "聚落 " + s.id() + " " + s.kind() + " " + s.name() + " " + s.x() + "," + s.z() + " " + s.bounds()
                        + " 路口" + s.doors() + " 建筑" + s.buildings().size() + "#" + digest(s.buildings().toString())));
        for (Planner.Planned planned : result.routes()) {
            Route route = planned.route();
            StringBuilder points = new StringBuilder();
            route.points().forEach(point -> points.append(point[0]).append(',').append(point[1]).append(';'));
            StringBuilder cells = new StringBuilder();
            Map<Long, List<Raster.Cell>> sorted = new TreeMap<>(route.cells());
            sorted.forEach((chunk, list) -> list.forEach(cell -> cells.append(cell).append(';')));
            lines.add("路 " + route.id + " 归" + planned.owner().map(Arrays::toString).orElse("江湖") + " " + route.kind
                    + " " + route.from + "—" + route.to + " " + (route.failed() ? "失败 " + route.failure : "通")
                    + " 路亭" + route.pavilion.map(Object::toString).orElse("无")
                    + " 过水" + Arrays.toString(route.crossings)
                    + " 折点" + route.points().size() + "#" + digest(points.toString())
                    + " 格" + cells.length() + "#" + digest(cells.toString()));
        }
        return lines;
    }

    private static String digest(String text) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 8);
        } catch (java.security.NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    /** 0.1.1 录下的对照表；没有时为 null（记录模式）。 */
    private static List<String> golden(long seed) {
        try (InputStream in = LegacyGameTest.class.getResourceAsStream("/release011/roads-" + seed + ".txt")) {
            if (in == null) {
                return null;
            }
            return new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)).lines().toList();
        } catch (java.io.IOException error) {
            throw new IllegalStateException(error);
        }
    }
}
