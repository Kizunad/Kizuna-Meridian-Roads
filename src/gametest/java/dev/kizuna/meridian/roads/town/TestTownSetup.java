package dev.kizuna.meridian.roads.town;

import dev.kizuna.meridian.roads.api.RoadTowns;
import dev.kizuna.meridian.wildhouses.api.WildWorldgen;
import net.fabricmc.api.ModInitializer;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceType;

/** 原型镇接进各仓：结构类型、占地标记块、定点候选、柴家村驿站避让、模板预读、路网登记。 */
public final class TestTownSetup implements ModInitializer {
    /** 柴家村、驿站离镇的候选点至少这么多区块（镇半边 6 区块，加村子自己的半径）。 */
    static final int KEEP_CLEAR = 12;

    @Override
    public void onInitialize() {
        TestTown.TYPE = Registry.register(BuiltInRegistries.STRUCTURE_TYPE, TestTown.KIND, () -> TestTown.CODEC);
        TestTown.MARK = Registry.register(BuiltInRegistries.STRUCTURE_PIECE,
                Identifier.fromNamespaceAndPath(TestTown.MOD_ID, "town_mark"),
                (StructurePieceType.ContextlessType) TownMark::new);
        TestTown.GROUND = Registry.register(BuiltInRegistries.STRUCTURE_PIECE,
                Identifier.fromNamespaceAndPath(TestTown.MOD_ID, "town_ground"),
                (StructurePieceType.ContextlessType) TownGround::new);
        WildWorldgen.registerSites(TestTown.KIND, new WildWorldgen.Sites() {
            @Override
            public java.util.List<net.minecraft.world.level.ChunkPos> candidates(long seed) {
                return TestTown.candidates(seed);
            }

            @Override
            public java.util.List<net.minecraft.world.level.ChunkPos> ring(long seed, int ring) {
                return TestTown.ring(seed, ring);
            }
        });
        WildWorldgen.keepClear(TestTown.SET, KEEP_CLEAR);
        // 镇里和镇外接坡那一圈的树整棵清（整地削掉了树干的，树冠不留在半空）。
        if (!TestTown.flat()) {
            WildWorldgen.clearTrees(TestTown.KIND, TownTerrace.RING);
        }
        WildWorldgen.preloadTemplates(TestTown.MOD_ID);
        // 路牌上的镇名是测试数据，不进正式文案。
        RoadTowns.register(TestTown.SET, TestTown.KIND, "原型镇");
    }
}
