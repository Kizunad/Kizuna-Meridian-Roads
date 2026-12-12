package dev.kizuna.meridian.roads.plan;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;

public final class RasterTest {
    private static Map<Integer, Integer> widths(RoadKind kind) {
        Map<Integer, Integer> perX = new HashMap<>();
        Raster.cells(List.of(new int[] {0, 10}, new int[] {64, 10}), kind).values().forEach(cells -> cells.forEach(
                cell -> perX.merge(cell.x(), 1, Integer::sum)));
        return perX;
    }

    @Test
    public void trunkIsThreeWidePathIsTwo() {
        widths(RoadKind.TRUNK).forEach((x, count) -> assertEquals("x=" + x, 3, (int) count));
        widths(RoadKind.PATH).forEach((x, count) -> assertEquals("x=" + x, 2, (int) count));
    }

    @Test
    public void diagonalRoadHasNoGaps() {
        var chunks = Raster.cells(List.of(new int[] {0, 0}, new int[] {100, 70}), RoadKind.PATH);
        var cells = chunks.values().stream().flatMap(List::stream).toList();
        for (var cell : cells) {
            boolean touched = cells.stream().anyMatch(other -> other != cell
                    && Math.abs(other.x() - cell.x()) + Math.abs(other.z() - cell.z()) == 1);
            assertTrue("孤立的路面格 " + cell, touched);
        }
        assertTrue(cells.stream().anyMatch(Raster.Cell::center));
    }

    @Test
    public void chunkKeyMatchesVanillaPacking() {
        long key = Raster.chunk(-3, 7);
        assertEquals(-3, Raster.chunkX(key));
        assertEquals(7, Raster.chunkZ(key));
    }
}
