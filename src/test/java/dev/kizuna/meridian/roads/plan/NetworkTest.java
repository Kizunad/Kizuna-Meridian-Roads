package dev.kizuna.meridian.roads.plan;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;

public final class NetworkTest {
    @Test
    public void relativeNeighbourhoodSkipsWitnessedEdges() {
        // 正方形四角加中心：中心和四角相连，对角不连，边上两角之间有中心作见证也不连。
        List<int[]> points = List.of(new int[] {0, 0}, new int[] {1000, 0}, new int[] {0, 1000}, new int[] {1000, 1000},
                new int[] {500, 500});
        List<int[]> edges = Network.relativeNeighbourhood(points, 1500);
        assertEquals(4, edges.size());
        assertTrue(edges.stream().allMatch(edge -> edge[1] == 4));
    }

    @Test
    public void farPairsAreNotLinked() {
        List<int[]> points = List.of(new int[] {0, 0}, new int[] {1600, 0});
        assertTrue(Network.relativeNeighbourhood(points, 1500).isEmpty());
        assertEquals(1, Network.relativeNeighbourhood(points, 1700).size());
    }
}
