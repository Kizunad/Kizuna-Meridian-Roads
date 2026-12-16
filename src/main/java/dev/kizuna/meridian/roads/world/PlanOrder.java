package dev.kizuna.meridian.roads.world;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 区域规划的先后：玩家所在区域四周 {@code reach} 圈里还要规划的区域，按离最近一名玩家的远近排（同样远按玩家先后、再按格序）。
 * 后台一次只算一块，每算完一块按玩家当下的位置重排，所以玩家走远以后新地方的区域插到最前，旧地方的不再排。
 */
record PlanOrder(List<long[]> regions) {
    /** 要不要排这块区域（没规划过、没在算、不在出错冷却里）。 */
    interface Wants {
        boolean test(int regionX, int regionZ);
    }

    /** {@code players} 是每名玩家所在的区域坐标 {x, z}。 */
    static PlanOrder of(List<int[]> players, int reach, Wants wants) {
        Map<Long, long[]> best = new LinkedHashMap<>();
        for (int[] player : players) {
            for (int dx = -reach; dx <= reach; dx++) {
                for (int dz = -reach; dz <= reach; dz++) {
                    int x = player[0] + dx;
                    int z = player[1] + dz;
                    long distance = Math.abs(dx) + Math.abs(dz);
                    long key = (long) x << 32 | (z & 0xFFFFFFFFL);
                    long[] known = best.get(key);
                    if (known == null) {
                        if (wants.test(x, z)) {
                            best.put(key, new long[] {x, z, distance});
                        } else {
                            best.put(key, null);
                        }
                    } else if (distance < known[2]) {
                        known[2] = distance;
                    }
                }
            }
        }
        List<long[]> out = new ArrayList<>();
        best.values().forEach(region -> {
            if (region != null) {
                out.add(region);
            }
        });
        out.sort(Comparator.comparingLong(region -> region[2]));
        return new PlanOrder(List.copyOf(out));
    }

    boolean isEmpty() {
        return regions.isEmpty();
    }

    /** 下一块要算的 {x, z}。 */
    int[] next() {
        long[] first = regions.getFirst();
        return new int[] {(int) first[0], (int) first[1]};
    }
}
