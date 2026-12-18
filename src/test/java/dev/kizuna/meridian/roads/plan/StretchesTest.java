package dev.kizuna.meridian.roads.plan;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

public final class StretchesTest {
    /** 从 (0, 0) 往东直走，每两格一个点。 */
    private static List<int[]> east(int count) {
        List<int[]> points = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            points.add(new int[] {2 * i, 0});
        }
        return points;
    }

    @Test
    public void closestSkipsPointsThatCannotBeWalked() {
        var points = east(50);
        assertEquals(10, Stretches.closest(points, 20.5, 5, 32, i -> true));
        assertEquals(13, Stretches.closest(points, 20.5, 5, 32, i -> i > 12));
        assertEquals("太远", -1, Stretches.closest(points, 20.5, 40, 32, i -> true));
        assertEquals("都走不通", -1, Stretches.closest(points, 20.5, 5, 32, i -> false));
    }

    @Test
    public void spanStopsAtReachAtGapsAndAtEnds() {
        var points = east(50);
        assertEquals(new Stretches.Span(5, 15), Stretches.around(points, 10, 10, i -> true));
        assertEquals("东边断在第 12 个点", new Stretches.Span(5, 11), Stretches.around(points, 10, 10, i -> i != 12));
        assertEquals("两头到底", new Stretches.Span(0, 49), Stretches.around(points, 10, 1000, i -> true));
    }

    @Test
    public void alongAddsUpRealLength() {
        assertArrayEquals(new double[] {0, 5, 9},
                Stretches.along(List.of(new int[] {0, 0}, new int[] {3, 4}, new int[] {3, 8})), 1e-9);
    }
}
