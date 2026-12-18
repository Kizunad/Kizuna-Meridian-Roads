package dev.kizuna.meridian.roads.world;

import dev.kizuna.meridian.roads.api.RoadLines.Stretch;
import dev.kizuna.meridian.roads.plan.Raster;
import dev.kizuna.meridian.roads.plan.Stretches;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.IntPredicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.Heightmap;

/** {@link dev.kizuna.meridian.roads.api.RoadLines} 的实现：查路线索引，不改索引，也不载入区块。 */
public final class RoadLinesReader {
    /** 脚下和地表差几格以内还算在路面上。 */
    private static final int SURFACE_REACH = 2;

    private RoadLinesReader() { }

    private static Optional<Roads> roads(ServerLevel level) {
        return Optional.ofNullable(Roads.current()).filter(roads -> roads.level == level);
    }

    public static Optional<Stretch> nearest(ServerLevel level, BlockPos pos, double radius, double reach) {
        Optional<Roads> roads = roads(level);
        if (roads.isEmpty()) {
            return Optional.empty();
        }
        double x = pos.getX() + 0.5;
        double z = pos.getZ() + 0.5;
        Route best = null;
        List<int[]> bestPoints = List.of();
        IntPredicate bestUsable = null;
        int at = -1;
        double distance = radius;
        for (Route route : around(roads.get().index, pos, radius)) {
            List<int[]> points = route.points();
            IntPredicate usable = usable(route, points);
            int found = Stretches.closest(points, x, z, distance, usable);
            if (found < 0) {
                continue;
            }
            double here = Math.hypot(points.get(found)[0] + 0.5 - x, points.get(found)[1] + 0.5 - z);
            if (best == null || here < distance) {
                best = route;
                bestPoints = points;
                bestUsable = usable;
                at = found;
                distance = here;
            }
        }
        if (best == null) {
            return Optional.empty();
        }
        Stretches.Span span = Stretches.around(bestPoints, at, reach, bestUsable);
        return Optional.of(new Stretch(best.id, best.kind, best.from, best.to,
                bestPoints.subList(span.from(), span.to() + 1), at - span.from()));
    }

    /** 半径内的区块里落着的路；索引按区块分，只看这几块。 */
    private static Set<Route> around(RoadIndex index, BlockPos pos, double radius) {
        int reach = Mth.ceil(radius / 16);
        int chunkX = SectionPos.blockToSectionCoord(pos.getX());
        int chunkZ = SectionPos.blockToSectionCoord(pos.getZ());
        Set<Route> found = new HashSet<>();
        for (int dx = -reach; dx <= reach; dx++) {
            for (int dz = -reach; dz <= reach; dz++) {
                index.at(Raster.chunk(chunkX + dx, chunkZ + dz)).forEach(entry -> found.add(entry.route()));
            }
        }
        return found;
    }

    private static IntPredicate usable(Route route, List<int[]> points) {
        double[] along = Stretches.along(points);
        return i -> route.paved.contains(Raster.chunk(points.get(i)[0] >> 4, points.get(i)[1] >> 4))
                && route.crossingWidth((float) along[i]) == 0;
    }

    public static boolean onRoad(ServerLevel level, BlockPos pos) {
        Optional<Roads> roads = roads(level);
        if (roads.isEmpty() || !level.isLoaded(pos)) {
            return false;
        }
        int surface = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, pos.getX(), pos.getZ());
        if (Math.abs(surface - pos.getY()) > SURFACE_REACH) {
            return false;
        }
        long chunk = Raster.chunk(pos.getX() >> 4, pos.getZ() >> 4);
        for (RoadIndex.Entry entry : roads.get().index.at(chunk)) {
            if (entry.route().paved.contains(chunk) && entry.route().cells().getOrDefault(chunk, List.of()).stream()
                    .anyMatch(cell -> cell.x() == pos.getX() && cell.z() == pos.getZ())) {
                return true;
            }
        }
        return false;
    }
}
