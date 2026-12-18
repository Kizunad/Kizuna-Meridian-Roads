package dev.kizuna.meridian.roads;

import dev.kizuna.meridian.roads.api.RoadLines;
import dev.kizuna.meridian.roads.world.RoadFeature;
import dev.kizuna.meridian.roads.world.Roads;
import dev.kizuna.meridian.roads.world.RoadsCommand;
import dev.kizuna.meridian.story.fabric.FamePlaces;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.biome.v1.BiomeModifications;
import net.fabricmc.fabric.api.biome.v1.BiomeSelectors;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.feature.configurations.NoneFeatureConfiguration;

/** 「经脉 - 铺路」：村子、驿站、江湖据点之间的官道和小路，规划在后台，铺设跟着区块生成走，已生成的区块慢慢补铺。 */
public final class RoadsMod implements ModInitializer {
    public static final String MOD_ID = "meridian_roads";
    public static final RoadFeature ROAD = Registry.register(BuiltInRegistries.FEATURE, id("road"),
            new RoadFeature(NoneFeatureConfiguration.CODEC));

    public static Identifier id(String path) {
        return Identifier.fromNamespaceAndPath(MOD_ID, path);
    }

    @Override
    public void onInitialize() {
        // 装饰阶段最后一步铺路：树木花草、聚落都已落地。
        BiomeModifications.addFeature(BiomeSelectors.foundInOverworld(), GenerationStep.Decoration.TOP_LAYER_MODIFICATION,
                ResourceKey.create(Registries.PLACED_FEATURE, id("road")));
        ServerLifecycleEvents.SERVER_STARTED.register(Roads::start);
        // 剧情问「在不在路上」时答路网的：访客的场合、传言纸都从那一处读。
        FamePlaces.roadProbe(RoadLines::onRoad);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> Roads.stop());
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            Roads roads = Roads.current();
            if (roads != null) {
                roads.tick();
            }
        });
        ServerChunkEvents.CHUNK_LOAD.register((level, chunk, generated) -> {
            Roads roads = Roads.current();
            if (roads != null) {
                roads.loaded(level, chunk);
            }
        });
        CommandRegistrationCallback.EVENT.register((dispatcher, registries, environment) -> RoadsCommand.register(dispatcher));
    }
}
