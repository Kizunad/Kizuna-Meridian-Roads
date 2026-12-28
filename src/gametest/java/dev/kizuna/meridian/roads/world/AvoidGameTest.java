package dev.kizuna.meridian.roads.world;

import dev.kizuna.meridian.roads.plan.Raster;
import dev.kizuna.meridian.roads.plan.Rect;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 路和桥绕开标签 {@code #meridian_roads:avoid} 里的结构。陨坑在 Forge 里，本仓测试不装它；野外小景和它是同一种结构
 * （野外地点），散得又密，拿小景当要绕的来量。
 */
public final class AvoidGameTest {
    private static final Logger LOGGER = LoggerFactory.getLogger("meridian_roads");
    private static final long SEED = 20261203L;
    private static final int REGION = 20;
    private static final int PLAN_TICKS = 100_000_000;
    private static final long PLAN_WALL_NANOS = 30L * 60 * 1_000_000_000L;
    private static final ResourceKey<StructureSet> WAYSIDE = ResourceKey.create(Registries.STRUCTURE_SET,
            Identifier.fromNamespaceAndPath("meridian_wild_houses", "wayside"));

    /** 标签读得进来：点名的模组没装时那几项不在里头，不报错，也不影响规划。别的仓（城镇的庄子）往里添的照收。 */
    @GameTest
    public void avoidTagLoadsWithoutTheNamedMods(GameTestHelper test) {
        var sets = test.getLevel().registryAccess().lookupOrThrow(Registries.STRUCTURE_SET);
        test.assertTrue(sets.get(Forecast.AVOID).isPresent(), "标签 #meridian_roads:avoid 没读进来");
        test.assertTrue(Forecast.avoidSets(RoadsGameTest.overworld(test.getLevel(), SEED)).stream()
                .flatMap(set -> set.unwrapKey().stream()).noneMatch(key -> key.identifier().getNamespace().equals("meridian_forge")),
                "没装 Forge，标签里却有它的东西");
        test.succeed();
    }

    /** 同一块区域规划两遍：不绕时有路压到小景，绕时一条也不压、桥也不压，修不成的路没有变多。 */
    @GameTest(maxTicks = PLAN_TICKS)
    public void roadsGoAroundAvoidedStructures(GameTestHelper test) {
        ServerLevel level = test.getLevel();
        long started = System.nanoTime();
        CompletableFuture<List<String>> job = CompletableFuture.supplyAsync(() -> compare(level));
        test.startSequence()
                .thenWaitUntil(() -> test.assertTrue(job.isDone() || System.nanoTime() - started > PLAN_WALL_NANOS, "规划还在算"))
                .thenExecute(() -> {
                    if (!job.isDone()) {
                        test.fail("30 分钟墙钟没算完");
                    }
                    List<String> problems = job.join();
                    if (!problems.isEmpty()) {
                        test.fail(String.join("；", problems));
                    }
                })
                .thenSucceed();
    }

    private static List<String> compare(ServerLevel level) {
        List<String> problems = new ArrayList<>();
        Forecast.Sources sources = RoadsGameTest.overworld(level, SEED);
        List<Holder<StructureSet>> wayside = List.of(sources.registries().lookupOrThrow(Registries.STRUCTURE_SET).getOrThrow(WAYSIDE));
        Planner heedless = new Planner(sources, new RoadStats());
        List<Route> through = routes(heedless);
        Planner careful = heedless.sharingForecasts(new RoadStats(), wayside);
        List<Route> around = routes(careful);
        int before = hits(careful, through).size();
        List<String> after = hits(careful, around);
        long failedBefore = through.stream().filter(Route::failed).count();
        long failedAfter = around.stream().filter(Route::failed).count();
        LOGGER.info("绕开结构：{} 条路，不绕时压到 {} 处（修不成 {} 条），绕时压到 {} 处（修不成 {} 条）", around.size(), before, failedBefore,
                after.size(), failedAfter);
        if (before == 0) {
            problems.add("对照：不绕时一处也没压到，这条测试量不出东西");
        }
        if (!after.isEmpty()) {
            problems.add("绕了还压到 " + after);
        }
        if (failedAfter > failedBefore) {
            problems.add("绕开以后修不成的路从 " + failedBefore + " 条变成 " + failedAfter + " 条");
        }
        return problems;
    }

    private static List<Route> routes(Planner planner) {
        return planner.region(REGION, REGION, List.of()).routes().stream().map(Planner.Planned::route).toList();
    }

    /** 每条路压到了哪几处要绕的占地；路面格子和桥的占地都查。占地按路经过的区域自己收，不走规划器的分桶。 */
    private static List<String> hits(Planner planner, List<Route> routes) {
        List<String> found = new ArrayList<>();
        for (Route route : routes) {
            java.util.Set<Rect> near = new java.util.LinkedHashSet<>();
            for (int[] point : route.points()) {
                for (int dx = -Planner.SPILL; dx <= Planner.SPILL; dx += Planner.SPILL) {
                    for (int dz = -Planner.SPILL; dz <= Planner.SPILL; dz += Planner.SPILL) {
                        near.addAll(planner.avoided(Forecast.regionOf(point[0] + dx), Forecast.regionOf(point[1] + dz)));
                    }
                }
            }
            for (Rect rect : near) {
                boolean paved = route.cells().values().stream().flatMap(List::stream)
                        .anyMatch((Raster.Cell cell) -> rect.contains(cell.x(), cell.z()));
                boolean bridged = route.spans().stream().anyMatch(span -> span.bridge.box().intersects(rect));
                if (paved || bridged) {
                    found.add(route.id + (bridged ? " 的桥" : "") + " 压 " + rect);
                }
            }
        }
        return found;
    }
}
