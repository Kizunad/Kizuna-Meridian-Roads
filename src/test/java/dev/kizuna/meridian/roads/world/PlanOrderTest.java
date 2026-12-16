package dev.kizuna.meridian.roads.world;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.Test;

/** 规划由近及远：先算玩家脚下，离开的区域不再排，多人取最近。 */
public final class PlanOrderTest {
    private static final PlanOrder.Wants ALL = (x, z) -> true;

    @Test
    public void ownRegionFirstThenRing() {
        PlanOrder order = PlanOrder.of(List.<int[]>of(new int[] {24, 24}), 1, ALL);
        assertEquals(9, order.regions().size());
        assertArrayEquals(new int[] {24, 24}, order.next());
        for (int i = 1; i < 5; i++) {
            assertEquals("四邻排在斜角前", 1, order.regions().get(i)[2]);
        }
    }

    /** 12-16 走查：出生点四周还没算完就传送到镇上，下一块要算的是镇所在的区域，出生点那几块不再排。 */
    @Test
    public void movedPlayerIsServedFirstAndOldPlaceDropped() {
        Set<String> planned = new HashSet<>();
        planned.add("-1,-1");
        PlanOrder.Wants wants = (x, z) -> !planned.contains(x + "," + z);
        PlanOrder atSpawn = PlanOrder.of(List.<int[]>of(new int[] {-1, -1}), 1, wants);
        assertEquals(8, atSpawn.regions().size());
        PlanOrder atTown = PlanOrder.of(List.<int[]>of(new int[] {24, 24}), 1, wants);
        assertArrayEquals(new int[] {24, 24}, atTown.next());
        assertTrue("离开的出生点区域还在排", atTown.regions().stream().allMatch(r -> r[0] >= 23 && r[1] >= 23));
    }

    @Test
    public void sharedRegionTakesNearestPlayerAndSkipsUnwanted() {
        PlanOrder order = PlanOrder.of(List.of(new int[] {0, 0}, new int[] {2, 0}), 1, (x, z) -> !(x == 0 && z == 0));
        assertEquals("两人九宫格重一列，去掉不要的一块", 14, order.regions().size());
        assertArrayEquals("第一名玩家自己那块不要，先算第二名玩家脚下", new int[] {2, 0}, order.next());
        long[] middle = order.regions().stream().filter(r -> r[0] == 1 && r[1] == 0).findFirst().orElseThrow();
        assertEquals(1, middle[2]);
    }
}
