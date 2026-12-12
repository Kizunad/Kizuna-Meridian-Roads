package dev.kizuna.meridian.roads.plan;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.function.IntBinaryOperator;
import org.junit.Test;

/** 寻路：固定地形、固定起终点，路线稳定；坡度权重生效（绕开陡坡）；过不去的宽水、障碍。 */
public final class RouterTest {
    private static final int SEA = 62;

    private record Field(IntBinaryOperator floor, IntBinaryOperator water) implements Terrain {
        @Override
        public int floor(int x, int z) {
            return floor.applyAsInt(x, z);
        }

        @Override
        public int water(int x, int z) {
            return water.applyAsInt(x, z);
        }
    }

    private static Field flat() {
        return new Field((x, z) -> 70, (x, z) -> 0);
    }

    private static Router.Result route(Terrain terrain, RoadKind kind, List<Rect> obstacles, int toX, int toZ) {
        return new Router(terrain, kind, Router.Options.DEFAULT, obstacles)
                .route(List.of(Rect.around(0, 0, 0)), List.of(Rect.around(toX, toZ, 0)));
    }

    @Test
    public void flatGroundGoesStraight() {
        Router.Result result = route(flat(), RoadKind.PATH, List.of(), 400, 0);
        assertTrue(result.reason(), result.ok());
        assertEquals(400, Smoother.length(result.path()), 1e-6);
        assertTrue(result.path().stream().allMatch(p -> p[1] == 0));
    }

    @Test
    public void sameInputSameRoute() {
        Field hills = new Field((x, z) -> 70 + (int) (12 * Math.sin(x / 37.0) * Math.cos(z / 29.0)), (x, z) -> 0);
        List<int[]> first = route(hills, RoadKind.PATH, List.of(), 600, 240).path();
        List<int[]> second = route(hills, RoadKind.PATH, List.of(), 600, 240).path();
        assertEquals(first.size(), second.size());
        for (int i = 0; i < first.size(); i++) {
            assertEquals(first.get(i)[0], second.get(i)[0]);
            assertEquals(first.get(i)[1], second.get(i)[1]);
        }
    }

    /** 一道 40 格高的陡坎横在中间，只在 z = 200 附近有一道缓坡口子：路要绕到口子去，不翻陡坎。 */
    @Test
    public void cliffIsDetouredThroughTheGap() {
        Field cliff = new Field((x, z) -> {
            if (Math.abs(z - 200) <= 12) {
                return 70 + Math.clamp((x - 160) / 4, 0, 40);
            }
            return x < 200 ? 70 : 110;
        }, (x, z) -> 0);
        Router.Result result = route(cliff, RoadKind.PATH, List.of(), 400, 0);
        assertTrue(result.reason(), result.ok());
        assertTrue("应绕到 z≈200 的缓坡口子", result.path().stream().anyMatch(p -> Math.abs(p[1] - 200) <= 16));
        for (int i = 0; i + 1 < result.path().size(); i++) {
            int[] a = result.path().get(i);
            int[] b = result.path().get(i + 1);
            double grade = Math.abs(cliff.floor(b[0], b[1]) - cliff.floor(a[0], a[1])) / Math.hypot(b[0] - a[0], b[1] - a[1]);
            assertTrue("坡度 " + grade, grade <= RoadKind.PATH.maxGrade() + 1e-9);
        }
    }

    /** 坡度权重：正中一座 30 格高的圆丘，能翻但累；有坡度权重时路绕开山顶，比直穿过去的最高点低得多。 */
    @Test
    public void slopeWeightGoesAroundTheHill() {
        Field hill = new Field((x, z) -> 70 + (int) Math.round(30 * Math.exp(-(Math.pow(x - 300, 2) + z * z) / (2 * 60.0 * 60.0))),
                (x, z) -> 0);
        Router.Result weighted = route(hill, RoadKind.PATH, List.of(), 600, 0);
        assertTrue(weighted.reason(), weighted.ok());
        int highest = weighted.path().stream().mapToInt(p -> hill.floor(p[0], p[1])).max().orElseThrow();
        assertTrue("最高点 " + highest + "，直穿是 100", highest <= 85);
        assertTrue("绕开山顶，路比直线长", Smoother.length(weighted.path()) > 600);
    }

    @Test
    public void narrowRiverIsCrossedWideRiverIsNot() {
        // 岸比水面高一格（地面 SEA，水面 SEA），和原版河岸差不多；岸太高的坎本来就走不下去，不是这条要量的。
        Field narrow = new Field((x, z) -> x >= 200 && x <= 212 ? SEA - 3 : SEA, (x, z) -> x >= 200 && x <= 212 ? 3 : 0);
        Router.Result crossed = route(narrow, RoadKind.PATH, List.of(), 400, 0);
        assertTrue(crossed.reason(), crossed.ok());

        Field wide = new Field((x, z) -> x >= 200 && x <= 260 ? SEA - 3 : SEA, (x, z) -> x >= 200 && x <= 260 ? 3 : 0);
        Router.Result blocked = route(wide, RoadKind.PATH, List.of(), 400, 0);
        assertFalse("60 格宽的水比最长的桥还宽", blocked.ok());
    }

    @Test
    public void obstaclesAreAvoided() {
        Rect house = new Rect(180, -60, 220, 60);
        Router.Result result = route(flat(), RoadKind.TRUNK, List.of(house), 400, 0);
        assertTrue(result.reason(), result.ok());
        Rect kept = house.inflate(Router.Options.DEFAULT.clearance());
        assertTrue(result.path().stream().noneMatch(p -> kept.contains(p[0], p[1])));
    }

    @Test
    public void smoothingKeepsEndsAndStaysClose() {
        List<int[]> grid = route(flat(), RoadKind.PATH, List.of(new Rect(180, -60, 220, 60)), 400, 0).path();
        List<int[]> smooth = Smoother.smooth(grid);
        assertEquals(0, smooth.getFirst()[0]);
        assertEquals(400, smooth.getLast()[0]);
        for (int[] point : smooth) {
            double nearest = Double.MAX_VALUE;
            for (int i = 0; i + 1 < grid.size(); i++) {
                nearest = Math.min(nearest, toSegment(point, grid.get(i), grid.get(i + 1)));
            }
            assertTrue("磨圆后离格点折线 " + nearest, nearest <= 6);
        }
    }

    /** 点到线段的距离（量磨圆后离原折线多远，按线段量，不按格点量）。 */
    private static double toSegment(int[] p, int[] a, int[] b) {
        double dx = b[0] - a[0];
        double dz = b[1] - a[1];
        double span = dx * dx + dz * dz;
        double t = span == 0 ? 0 : Math.clamp(((p[0] - a[0]) * dx + (p[1] - a[1]) * dz) / span, 0, 1);
        return Math.hypot(a[0] + t * dx - p[0], a[1] + t * dz - p[1]);
    }

    /** 逐格查时窄口子走得通、路面不压墙。 */
    @Test
    public void denseCheckKeepsNarrowGateOpen() {
        // 两道长墙中间一道 7 格宽的口子，中心线只有 z = 0 一条格点线可走。
        List<Rect> walls = List.of(new Rect(200, -2000, 206, -4), new Rect(200, 4, 206, 2000));
        Router.Options dense = Router.Options.DEFAULT.withDense();
        for (RoadKind kind : RoadKind.values()) {
            Router.Result result = new Router(flat(), kind, dense, List.of(), (x, z) -> walls)
                    .route(List.of(Rect.around(0, 0, 0)), List.of(Rect.around(400, 120, 0)));
            assertTrue(kind + "：" + result.reason(), result.ok());
            for (List<Raster.Cell> cells : Raster.cells(result.path(), kind).values()) {
                for (Raster.Cell cell : cells) {
                    assertTrue(kind + " 压到墙 " + cell, walls.stream().noneMatch(wall -> wall.contains(cell.x(), cell.z())));
                }
            }
        }
    }

    /** 据点门口在屋外 3 格：逐格查走得到门口；离房子再多隔 2 格，门口那一格也算压着房子，就无路可走。 */
    @Test
    public void extraMarginClosesDoorButDenseCheckDoesNot() {
        List<Rect> house = List.of(new Rect(380, 3, 420, 30));
        List<Rect> start = List.of(Rect.around(0, -200, 0));
        List<Rect> door = List.of(Rect.around(400, 0, 0));
        Router.Options dense = Router.Options.DEFAULT.withDense();
        for (RoadKind kind : RoadKind.values()) {
            Router.Result result = new Router(flat(), kind, dense, List.of(), (x, z) -> house).route(start, door);
            assertTrue(kind + "：" + result.reason(), result.ok());
            assertFalse(kind + " 多隔 2 格应到不了门口", new Router(flat(), kind, dense.withMargin(2), List.of(), (x, z) -> house)
                    .route(start, door).ok());
        }
    }

    /** 终点是一条街（村里的路口），街边紧贴着一间房：路进街口时路面边上那一格也不许压进房子。 */
    @Test
    public void goalBesideHouseDoesNotClipIt() {
        for (RoadKind kind : RoadKind.values()) {
            Rect street = new Rect(398, -20, 402, 20);
            for (Rect house : List.of(new Rect(403, -6, 409, 0), new Rect(403, -16, 409, 16), new Rect(403, -20, 412, 20)))
            for (int[] from : new int[][] {{0, -40}, {0, -3}, {0, 30}, {800, -3}, {800, -40}, {800, 30}, {406, 300}, {406, -300}}) {
                int toZ = from[1];
                Router.Result result = new Router(flat(), kind, Router.Options.DEFAULT, List.of(house))
                        .route(List.of(Rect.around(from[0], from[1], 0)), List.of(street));
                assertTrue(result.reason(), result.ok());
                for (List<Raster.Cell> cells : Raster.cells(result.path(), kind).values()) {
                    for (Raster.Cell cell : cells) {
                        assertFalse(kind + " 从 " + from[0] + "," + toZ + " 进街口压到房子 " + cell, house.contains(cell.x(), cell.z()));
                    }
                }
            }
        }
    }

    /** 逐格查找到的格点折线，不平滑铺出来，哪儿都不压房子：随机摆房子和贴着房子的窄街，固定种子。 */
    @Test
    public void denseRouteNeverClipsHouses() {
        java.util.Random random = new java.util.Random(20261210);
        int found = 0;
        for (int round = 0; round < 400; round++) {
            List<Rect> houses = new java.util.ArrayList<>();
            for (int i = 0; i < 40; i++) {
                int x = 20 + random.nextInt(140);
                int z = random.nextInt(160) - 80;
                houses.add(new Rect(x, z, x + 3 + random.nextInt(10), z + 3 + random.nextInt(10)));
            }
            int streetX = 60 + random.nextInt(80);
            int streetZ = random.nextInt(80) - 40;
            Rect street = new Rect(streetX, streetZ, streetX + random.nextInt(4), streetZ + 20 + random.nextInt(20));
            for (RoadKind kind : RoadKind.values()) {
                Router.Result result = new Router(flat(), kind, Router.Options.DEFAULT.withDense(), List.of(), (x, z) -> houses)
                        .route(List.of(Rect.around(0, 0, 0)), List.of(street));
                if (!result.ok()) {
                    continue;
                }
                found++;
                for (List<Raster.Cell> cells : Raster.cells(Smoother.plain(result.path()), kind).values()) {
                    for (Raster.Cell cell : cells) {
                        assertTrue("第 " + round + " 轮 " + kind + " 压到房子 " + cell,
                                houses.stream().noneMatch(house -> house.contains(cell.x(), cell.z())));
                    }
                }
            }
        }
        assertTrue("走通的太少，没测到东西：" + found, found > 200);
    }
}
