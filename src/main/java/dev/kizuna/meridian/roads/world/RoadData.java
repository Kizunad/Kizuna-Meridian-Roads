package dev.kizuna.meridian.roads.world;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import dev.kizuna.meridian.roads.RoadsMod;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;

/**
 * 一块区域（{@link Forecast#REGION} 见方）定下的路，存在主世界存档的 {@code data/meridian_roads/} 下，一块区域一个文件；
 * 江湖据点之间的路单独一个文件。只在服务端主线程读写；已铺区块的集合例外，见 {@link Route}。
 */
public final class RoadData extends SavedData {
    static final Codec<RoadData> CODEC = RecordCodecBuilder.create(builder -> builder.group(
            Codec.BOOL.optionalFieldOf("planned", false).forGetter(data -> data.planned),
            Route.CODEC.listOf().fieldOf("routes").forGetter(data -> List.copyOf(data.routes.values()))
    ).apply(builder, RoadData::new));
    static final String JIANGHU = "jianghu";

    private boolean planned;
    private final Map<String, Route> routes = new LinkedHashMap<>();

    private RoadData() { }

    private RoadData(boolean planned, List<Route> saved) {
        this.planned = planned;
        for (Route route : saved) {
            routes.put(route.id, route);
        }
    }

    static SavedDataType<RoadData> type(String name) {
        return new SavedDataType<>(Identifier.fromNamespaceAndPath(RoadsMod.MOD_ID, name), RoadData::new, CODEC, null);
    }

    static String regionName(int regionX, int regionZ) {
        return "region_" + regionX + "_" + regionZ;
    }

    static RoadData region(ServerLevel level, int regionX, int regionZ) {
        return level.getDataStorage().computeIfAbsent(type(regionName(regionX, regionZ)));
    }

    static RoadData jianghu(ServerLevel level) {
        return level.getDataStorage().computeIfAbsent(type(JIANGHU));
    }

    boolean planned() {
        return planned;
    }

    void markPlanned() {
        planned = true;
        setDirty();
    }

    Collection<Route> routes() {
        return routes.values();
    }

    /** 记下一条路；同一编号已有就不覆盖，返回是否新记。 */
    boolean add(Route route) {
        if (routes.putIfAbsent(route.id, route) != null) {
            return false;
        }
        setDirty();
        return true;
    }
}
