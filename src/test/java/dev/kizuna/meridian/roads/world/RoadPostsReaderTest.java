package dev.kizuna.meridian.roads.world;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import dev.kizuna.meridian.roads.plan.Rect;
import java.util.List;
import java.util.Map;
import org.junit.Test;

/** 查附近的驿站：只要驿站、只要半径里的、由近及远，中心伸出自己区域的也不漏。 */
public class RoadPostsReaderTest {
    private static Settlement at(String id, Settlement.Kind kind, int x, int z) {
        return new Settlement(id, kind, id, x, z, Rect.around(x, z, 40), List.of(), List.of());
    }

    private static List<String> ids(Map<Long, List<Settlement>> regions, int x, int z, int radius) {
        return RoadPostsReader.within((rx, rz) -> regions.getOrDefault(Forecast.region(rx, rz), List.of()), x, z, radius)
                .stream().map(Settlement::id).toList();
    }

    @Test
    public void keepsPostsInsideTheRadiusNearestFirst() {
        var regions = Map.of(Forecast.region(0, 0), List.of(at("far", Settlement.Kind.POST, 900, 100),
                at("near", Settlement.Kind.POST, 300, 100), at("town", Settlement.Kind.TOWN, 200, 100),
                at("outside", Settlement.Kind.POST, 1200, 100)));
        assertEquals(List.of("near", "far"), ids(regions, 100, 100, 1000));
    }

    @Test
    public void radiusIsRoundNotSquare() {
        var regions = Map.of(Forecast.region(0, 0), List.of(at("corner", Settlement.Kind.POST, 900, 900)));
        assertTrue(ids(regions, 100, 100, 1000).isEmpty());
    }

    @Test
    public void looksAcrossRegionBorders() {
        // 起点区块在西边那块区域，中心却伸进东边这块。
        var regions = Map.of(Forecast.region(-1, 0), List.of(at("spilled", Settlement.Kind.POST, 60, 1000)),
                Forecast.region(1, 0), List.of(at("east", Settlement.Kind.POST, 2100, 1000)));
        assertEquals(List.of("spilled"), ids(regions, 100, 1000, 50));
        assertEquals(List.of("east"), ids(regions, 1900, 1000, 300));
    }
}
