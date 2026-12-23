package dev.kizuna.meridian.roads.world;

import dev.kizuna.meridian.roads.api.RoadPosts.Post;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;

/** {@link dev.kizuna.meridian.roads.api.RoadPosts} 的实现：推算在规划线程上做，和铺路共用一份缓存。 */
public final class RoadPostsReader {
    private RoadPostsReader() { }

    public static CompletableFuture<List<Post>> near(ServerLevel level, BlockPos pos, int radius) {
        Roads roads = Roads.current();
        if (roads == null || roads.level != level) {
            return CompletableFuture.completedFuture(List.of());
        }
        int height = level.getSeaLevel();
        BlockPos from = pos.immutable();
        return roads.forecasting(() -> within(roads.planner::posts, from.getX(), from.getZ(), radius).stream()
                .map(post -> new Post(post.id(), post.name(), new BlockPos(post.x(), height, post.z()))).toList());
    }

    /** posts 按区域给推算出的官道端点；镇也在里头，要挑掉。中心可能伸出起点区块所在的区域，四边多看一点。 */
    static List<Settlement> within(BiFunction<Integer, Integer, List<Settlement>> posts, int x, int z, int radius) {
        int reach = radius + Planner.SPILL;
        List<Settlement> found = new ArrayList<>();
        for (int rx = Forecast.regionOf(x - reach); rx <= Forecast.regionOf(x + reach); rx++) {
            for (int rz = Forecast.regionOf(z - reach); rz <= Forecast.regionOf(z + reach); rz++) {
                posts.apply(rx, rz).stream().filter(post -> post.kind() == Settlement.Kind.POST
                        && post.distance(x, z) <= radius).forEach(found::add);
            }
        }
        found.sort(Comparator.comparingDouble((Settlement post) -> post.distance(x, z)).thenComparing(Settlement::id));
        return List.copyOf(found);
    }
}
