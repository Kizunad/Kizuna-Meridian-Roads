package dev.kizuna.meridian.roads.world;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import dev.kizuna.meridian.roads.api.RoadTowns;
import dev.kizuna.meridian.roads.plan.Rect;
import dev.kizuna.meridian.wildhouses.api.WildSettlement;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.junit.Test;

/** 镇接进路网：整片占地挡路，路接城门外；没写城门的按四边正中开。 */
public class TownForecastTest {
    private static final Identifier KIND = Identifier.fromNamespaceAndPath("meridian_town", "border_town");
    private static final RoadTowns.Town TOWN = new RoadTowns.Town(
            ResourceKey.create(Registries.STRUCTURE_SET, KIND), KIND, "镇");
    private static final BoundingBox BOX = new BoundingBox(-90, 60, -90, 90, 90, 90);

    @Test
    public void gatesBecomeDoorsAndTheWholeTownBlocks() {
        WildSettlement town = new WildSettlement("t", KIND, new BlockPos(0, 64, 0), BOX, List.of(),
                List.of(new BlockPos(0, 64, -93), new BlockPos(93, 64, 0)));
        Settlement settlement = Forecast.town(town, TOWN, new ChunkPos(0, 0), Forecast.rect(BOX));
        assertEquals(Settlement.Kind.TOWN, settlement.kind());
        assertTrue(settlement.kind().hub());
        assertFalse(settlement.kind().village());
        assertEquals(List.of(Forecast.rect(BOX)), settlement.buildings());
        assertEquals(2, settlement.doors().size());
        for (Rect door : settlement.doors()) {
            assertFalse("城门要在镇外：" + door, door.intersects(Forecast.rect(BOX)));
        }
    }

    @Test
    public void townWithoutGatesOpensFourSides() {
        WildSettlement town = new WildSettlement("t", KIND, new BlockPos(0, 64, 0), BOX, List.of());
        Settlement settlement = Forecast.town(town, TOWN, new ChunkPos(0, 0), Forecast.rect(BOX));
        assertEquals(4, settlement.doors().size());
        settlement.doors().forEach(door -> assertFalse(door.intersects(Forecast.rect(BOX))));
    }
}
