package dev.kizuna.meridian.roads.plan;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/** 配桥：按水面宽挑样式、正着架、引道不陡，架不过去的摆渡。地形是一条南北向的河，岸高 63，水面 62。 */
public final class BridgePlannerTest {
    /** x 从 0 起 width 格是河；沿 z 每走 skew 格往东偏一格（0 是正南北）。bank 是两岸的高。 */
    private static Terrain river(int width, int skew, int west, int east) {
        return new Terrain() {
            private int across(int x, int z) {
                return x - (skew == 0 ? 0 : Math.floorDiv(z, skew));
            }

            @Override
            public int floor(int x, int z) {
                int at = across(x, z);
                return at < 0 ? west : at >= width ? east : 56;
            }

            @Override
            public int water(int x, int z) {
                int at = across(x, z);
                return at < 0 || at >= width ? 0 : 6;
            }
        };
    }

    private static List<int[]> road(int[] from, int[] to) {
        return Smoother.plain(List.of(from, to));
    }

    private static BridgePlanner.Plan plan(Terrain terrain, RoadKind kind, List<int[]> road, boolean onlyGaps) {
        return new BridgePlanner(terrain, kind, road, box -> false, box -> false, 5).plan(onlyGaps);
    }

    private static Bridge only(int width, RoadKind kind) {
        BridgePlanner.Plan plan = plan(river(width, 0, 63, 63), kind, road(new int[] {-90, 3}, new int[] {width + 90, 9}), false);
        assertEquals("宽 " + width + " 还断着", 0, plan.gaps());
        assertEquals("宽 " + width, 1, plan.bridges().size());
        return plan.bridges().getFirst();
    }

    @Test
    public void everyWidthUpToTheLimitGetsAFittingBridge() {
        for (RoadKind kind : RoadKind.values()) {
            for (int width = 5; width <= BridgeStyle.WIDEST; width++) {
                Bridge bridge = only(width, kind);
                if (width <= 6) {
                    assertEquals(BridgeStyle.SLAB, bridge.style());
                    continue;
                }
                assertTrue(kind + " 宽 " + width + " 选了 " + bridge.style(), BridgeStyle.fitting(kind, width).contains(bridge.style()));
                // 水全在桥身底下能过水的那一截里。
                int[] low = bridge.column(bridge.style().from, bridge.style().lane);
                int[] high = bridge.column(bridge.style().to, bridge.style().lane);
                assertTrue("宽 " + width + " 桥头踩在水里", Math.min(low[0], high[0]) <= 0 && Math.max(low[0], high[0]) >= width - 1);
            }
        }
    }

    @Test
    public void narrowWaterKeepsSteppingStonesOnPathsAndOldRoads() {
        List<int[]> road = road(new int[] {-60, 0}, new int[] {60, 0});
        Terrain creek = river(3, 0, 63, 63);
        assertTrue(plan(creek, RoadKind.PATH, road, false).bridges().isEmpty());
        assertTrue(plan(creek, RoadKind.TRUNK, road, true).bridges().isEmpty());
        assertEquals(BridgeStyle.SLAB, plan(creek, RoadKind.TRUNK, road, false).bridges().getFirst().style());
    }

    /** 四个来向：上桥、下桥的点正好是模板两头的路心，引道从原路上岔出去再回来。 */
    @Test
    public void lineRunsStraightThroughTheTemplate() {
        for (boolean turned : new boolean[] {false, true}) {
            for (boolean back : new boolean[] {false, true}) {
                Terrain river = river(18, 0, 63, 63);
                Terrain terrain = !turned ? river : new Terrain() {
                    @Override
                    public int floor(int x, int z) {
                        return river.floor(z, x);
                    }

                    @Override
                    public int water(int x, int z) {
                        return river.water(z, x);
                    }
                };
                int[] a = turned ? new int[] {4, -80} : new int[] {-80, 4};
                int[] b = turned ? new int[] {4, 100} : new int[] {100, 4};
                List<int[]> road = back ? road(b, a) : road(a, b);
                Bridge bridge = plan(terrain, RoadKind.TRUNK, road, false).bridges().getFirst();
                int[] enter = bridge.column(0, bridge.style().lane);
                int[] leave = bridge.column(bridge.style().length - 1, bridge.style().lane);
                assertEquals(enter[0] + "," + enter[1], bridge.line().get(2)[0] + "," + bridge.line().get(2)[1]);
                assertEquals(leave[0] + "," + leave[1], bridge.line().get(3)[0] + "," + bridge.line().get(3)[1]);
                assertEquals(road.get(bridge.first())[0], bridge.line().getFirst()[0]);
                assertEquals(road.get(bridge.last())[1], bridge.line().getLast()[1]);
            }
        }
    }

    /** 斜着的河：原路斜穿量得宽，正着量窄，架得起来。 */
    @Test
    public void slantedRiverIsCrossedSquarely() {
        BridgePlanner.Plan plan = plan(river(20, 2, 63, 63), RoadKind.TRUNK, road(new int[] {-70, -70}, new int[] {110, 110}), false);
        assertEquals(0, plan.gaps());
        Bridge bridge = plan.bridges().getFirst();
        assertTrue(bridge.templated());
        assertNotEquals(BridgeStyle.FERRY, bridge.style());
    }

    @Test
    public void unevenBanksAreRampedAndCliffsRefused() {
        List<int[]> road = road(new int[] {-90, 0}, new int[] {110, 0});
        Bridge bridge = plan(river(12, 0, 63, 66), RoadKind.TRUNK, road, false).bridges().getFirst();
        assertTrue(bridge.templated());
        for (int distance = 0; distance < 20; distance++) {
            for (int ground : new int[] {63, 66}) {
                int here = bridge.graded(ground, distance);
                assertTrue(Math.abs(here - bridge.graded(ground, distance + 1)) <= 1);
            }
        }
        assertEquals("引道起头要和地面齐", 63, bridge.graded(63, Math.hypot(bridge.line().get(0)[0] - bridge.line().get(2)[0],
                bridge.line().get(0)[1] - bridge.line().get(2)[1])));
        assertEquals(1, plan(river(12, 0, 63, 80), RoadKind.TRUNK, road, false).gaps());
    }

    @Test
    public void tooWideGetsTwoDocksAndBeyondStaysBroken() {
        BridgePlanner.Plan plan = plan(river(90, 0, 63, 63), RoadKind.TRUNK, road(new int[] {-90, 0}, new int[] {180, 0}), false);
        assertEquals(0, plan.gaps());
        assertEquals(List.of(BridgeStyle.FERRY, BridgeStyle.FERRY), plan.bridges().stream().map(Bridge::style).toList());
        Rect near = plan.bridges().get(0).box();
        Rect far = plan.bridges().get(1).box();
        assertTrue("码头要伸进水里、背靠岸：" + near + " " + far, near.minX() < 0 && near.maxX() > 0 && far.minX() < 89 && far.maxX() > 89);
        assertEquals(1, plan(river(200, 0, 63, 63), RoadKind.TRUNK, road(new int[] {-90, 0}, new int[] {290, 0}), false).gaps());
    }

    /** 连着几条河：一座接一座，顶替的段不重叠，同宽的不连着用同一种。 */
    @Test
    public void riversInARowDoNotOverlap() {
        Terrain rivers = new Terrain() {
            private boolean wet(int x) {
                return x >= 0 && x < 23 || x >= 60 && x < 66 || x >= 100 && x < 110 || x >= 150 && x < 174;
            }

            @Override
            public int floor(int x, int z) {
                return wet(x) ? 57 : 63;
            }

            @Override
            public int water(int x, int z) {
                return wet(x) ? 5 : 0;
            }
        };
        List<Bridge> bridges = plan(rivers, RoadKind.TRUNK, road(new int[] {-80, 0}, new int[] {260, 20}), false).bridges();
        assertEquals(4, bridges.size());
        for (int i = 1; i < bridges.size(); i++) {
            assertTrue(bridges.get(i).first() >= bridges.get(i - 1).last());
        }
        assertNotEquals(bridges.get(0).style(), bridges.get(3).style());
    }

    @Test
    public void takenGroundIsAvoided() {
        List<int[]> road = road(new int[] {-90, 0}, new int[] {110, 0});
        Rect house = new Rect(-12, -3, -4, 3);
        Bridge bridge = new BridgePlanner(river(12, 0, 63, 63), RoadKind.TRUNK, road, house::intersects, house::intersects, 0)
                .plan(false).bridges().getFirst();
        assertFalse(house.intersects(bridge.box()));
        List<Rect> hit = new ArrayList<>();
        Raster.cells(bridge.line(), RoadKind.TRUNK).values().forEach(cells -> cells.stream()
                .filter(cell -> house.contains(cell.x(), cell.z())).forEach(cell -> hit.add(house)));
        assertTrue("引道穿过房子", hit.isEmpty());
    }
}
