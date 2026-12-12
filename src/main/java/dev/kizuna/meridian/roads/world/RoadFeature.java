package dev.kizuna.meridian.roads.world;

import com.mojang.serialization.Codec;
import dev.kizuna.meridian.roads.plan.Raster;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.feature.configurations.NoneFeatureConfiguration;

/**
 * 区块生成时铺路：装饰阶段最后一步（{@code top_layer_modification}，树木花草和聚落都落地以后），每块区块跑一次，
 * 把已经定下、落在这一块里的路段铺进去，只写这一块。路线还没定下的，等定下以后由补铺来铺。
 */
public final class RoadFeature extends Feature<NoneFeatureConfiguration> {
    public RoadFeature(Codec<NoneFeatureConfiguration> codec) {
        super(codec);
    }

    @Override
    public boolean place(FeaturePlaceContext<NoneFeatureConfiguration> context) {
        var level = context.level();
        Roads roads = Roads.current();
        if (roads == null || !roads.paving || level.getLevel().dimension() != Level.OVERWORLD) {
            return false;
        }
        long chunk = Raster.chunk(context.origin().getX() >> 4, context.origin().getZ() >> 4);
        boolean placed = false;
        for (RoadIndex.Entry entry : roads.index.at(chunk)) {
            if (!entry.route().paved.add(chunk)) {
                continue;
            }
            long started = System.nanoTime();
            Paver.wholeChunk(level, entry.route(), chunk);
            roads.stats.generatedNanos.addAndGet(System.nanoTime() - started);
            roads.stats.generatedChunks.incrementAndGet();
            entry.owner().setDirty();
            placed = true;
        }
        return placed;
    }
}
