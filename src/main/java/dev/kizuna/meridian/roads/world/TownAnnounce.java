package dev.kizuna.meridian.roads.world;

import dev.kizuna.meridian.roads.api.RoadTowns;
import dev.kizuna.meridian.story.api.TownNews;
import dev.kizuna.meridian.wildhouses.api.SitePlacement;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 镇定下来以后让玩家知道：开服后在规划线程上按种子和镇址账推算出登记过的镇（和铺路用的同一套推算，
 * 不载区块），报给剧情的 {@link TownNews}，榜文翻到第二页就是「听说某边新起了一座镇」。
 * 没有镇登记（0.1.2 正式 JAR）时什么都不做。路网本身不用另接：推算出的镇是官道端点，玩家走近时规划的新区域自然连过去。
 */
final class TownAnnounce {
    private static final Logger LOGGER = LoggerFactory.getLogger("meridian_roads");

    private TownAnnounce() { }

    /** 规划线程上调；推算出的镇交回主线程报给剧情。 */
    static List<Settlement> run(ServerLevel level, Forecast.Sources sources) {
        List<Settlement> found = new ArrayList<>();
        for (RoadTowns.Town town : RoadTowns.all()) {
            var set = level.registryAccess().lookupOrThrow(Registries.STRUCTURE_SET).getValue(town.set());
            if (set == null || !(set.placement() instanceof SitePlacement sites)) {
                continue;
            }
            Set<Long> regions = new LinkedHashSet<>();
            for (ChunkPos chunk : sites.open(sources.seed())) {
                regions.add(ChunkPos.pack(Math.floorDiv(chunk.x(), Forecast.REGION_CHUNKS), Math.floorDiv(chunk.z(), Forecast.REGION_CHUNKS)));
            }
            for (long region : regions) {
                Forecast.region(sources, ChunkPos.getX(region), ChunkPos.getZ(region), List.of(town.set())).stream()
                        .filter(settlement -> settlement.kind() == Settlement.Kind.TOWN)
                        .forEach(found::add);
            }
        }
        if (!found.isEmpty()) {
            List<Settlement> towns = List.copyOf(found);
            level.getServer().execute(() -> towns.forEach(town -> {
                if (TownNews.announce(level, town.id(), town.name(), new BlockPos(town.x(), level.getSeaLevel(), town.z()))) {
                    LOGGER.info("铺路：推算出镇 {}（{},{}），报给剧情", town.name(), town.x(), town.z());
                }
            }));
        }
        return found;
    }
}
