package dev.kizuna.meridian.roads.world;

import dev.kizuna.meridian.roads.api.RoadLines;
import dev.kizuna.meridian.roads.plan.Raster;
import dev.kizuna.meridian.roads.plan.RoadKind;
import dev.kizuna.meridian.story.fabric.FamePlaces;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

/** 给别的仓查路的只读门面：只答铺好的、连着的、不过水的一段，不为查询载入区块。 */
public final class RoadLinesGameTest {
    /** 离别的用例都很远；这里的区块除了强制载入的那一块都不载入。 */
    private static final int REMOTE = 61_440;
    private static final int LENGTH = 160;

    /** 往东 160 格的官道，第 0–5 块铺好了、第 6 块没铺，沿路 60–66 格是过水段。 */
    private static Route route(String id, int z) {
        List<int[]> points = new ArrayList<>();
        for (int x = 0; x <= LENGTH; x += 2) {
            points.add(new int[] {REMOTE + x, z});
        }
        Route route = Route.planned(id, RoadKind.TRUNK, "西头", "东头", points, Optional.empty(), new int[] {60, 66, 5});
        for (int chunk = 0; chunk <= 5; chunk++) {
            route.paved.add(Raster.chunk((REMOTE >> 4) + chunk, z >> 4));
        }
        return route;
    }

    @GameTest
    public void answersOnlyPavedDryStretch(GameTestHelper test) {
        int z = REMOTE + 8;
        Roads.current().adoptForTest(route("test:lines", z), Forecast.regionOf(REMOTE), Forecast.regionOf(z));
        ServerLevel level = test.getLevel();

        var west = RoadLines.nearest(level, new BlockPos(REMOTE + 20, 0, z + 6), 32, 1000).orElseThrow();
        test.assertTrue(west.route().equals("test:lines") && west.from().equals("西头") && west.to().equals("东头"),
                "查到的是 " + west.route());
        test.assertTrue(west.points().getFirst()[0] == REMOTE, "西头该从起点算起");
        test.assertTrue(west.points().getLast()[0] == REMOTE + 58, "该断在过水段前，实际到 "
                + (west.points().getLast()[0] - REMOTE));
        test.assertTrue(west.points().get(west.nearest())[0] == REMOTE + 20, "最近的点不对");

        var east = RoadLines.nearest(level, new BlockPos(REMOTE + 80, 0, z), 32, 1000).orElseThrow();
        test.assertTrue(east.points().getFirst()[0] == REMOTE + 68 && east.points().getLast()[0] == REMOTE + 94,
                "该从水边起、断在没铺的那块前，实际 " + (east.points().getFirst()[0] - REMOTE) + "–"
                        + (east.points().getLast()[0] - REMOTE));
        var clipped = RoadLines.nearest(level, new BlockPos(REMOTE + 20, 0, z), 32, 10).orElseThrow();
        test.assertTrue(clipped.points().size() == 11, "两头各取十格该是 11 个点，实际 " + clipped.points().size());
        test.assertTrue(RoadLines.nearest(level, new BlockPos(REMOTE + 20, 0, z + 60), 32, 1000).isEmpty(), "半径外不该有");
        test.assertTrue(RoadLines.nearest(level, new BlockPos(REMOTE + 150, 0, z), 32, 1000).isEmpty(), "没铺的不该算");
        test.assertTrue(level.getChunkSource().getChunkNow((REMOTE + 80) >> 4, z >> 4) == null, "查路不该载入区块");
        test.succeed();
    }

    @GameTest
    public void onRoadNeedsSurfaceAndReachesStory(GameTestHelper test) {
        int z = REMOTE + 520;
        ServerLevel level = test.getLevel();
        Roads.current().adoptForTest(route("test:on-road", z), Forecast.regionOf(REMOTE), Forecast.regionOf(z));
        level.setChunkForced(REMOTE >> 4, z >> 4, true);
        test.succeedWhen(() -> {
            BlockPos column = new BlockPos(REMOTE + 6, 0, z);
            test.assertTrue(level.isLoaded(column), "区块还没载入");
            BlockPos feet = level.getHeightmapPos(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, column);
            test.assertTrue(RoadLines.onRoad(level, feet), "站在路中间该算在路上");
            test.assertTrue(FamePlaces.onRoad(level, feet), "剧情问在不在路上时该问得到路网");
            test.assertFalse(RoadLines.onRoad(level, feet.south(5)), "离开路面五格不算");
            test.assertFalse(RoadLines.onRoad(level, feet.above(10)), "高出地表十格不算");
            test.assertFalse(RoadLines.onRoad(level, new BlockPos(REMOTE + 100, feet.getY(), z)), "没铺的那块不算");
            level.setChunkForced(REMOTE >> 4, z >> 4, false);
        });
    }

    /** 定下的路不管铺没铺都答碰得到；外圈以外、换个种子都答没有。 */
    @GameTest
    public void plannedAnswersForUnpavedStretch(GameTestHelper test) {
        int z = REMOTE + 1032;
        long seed = test.getLevel().getSeed();
        Roads.current().adoptForTest(route("test:planned", z), Forecast.regionOf(REMOTE), Forecast.regionOf(z));
        test.assertTrue(RoadLines.planned(seed, box(REMOTE + 20, z, 4)), "铺好的那段该碰得到");
        test.assertTrue(RoadLines.planned(seed, box(REMOTE + 140, z, 4)), "没铺的那段也该碰得到");
        test.assertFalse(RoadLines.planned(seed + 1, box(REMOTE + 140, z, 4)), "别的种子不该答有");
        int half = Raster.cells(route("test:planned-width", z).points(), RoadKind.TRUNK).values().stream().flatMap(List::stream)
                .mapToInt(cell -> cell.z() - z).max().orElseThrow();
        int touching = z + half + Forecast.AVOID_MARGIN + 4;
        test.assertTrue(RoadLines.planned(seed, box(REMOTE + 140, touching, 4)), "外圈压到路边该算");
        test.assertFalse(RoadLines.planned(seed, box(REMOTE + 140, touching + 1, 4)), "外圈差一格没压到，不该算");
        test.succeed();
    }

    private static BoundingBox box(int x, int z, int half) {
        return new BoundingBox(x - half, 60, z - half, x + half, 70, z + half);
    }
}
