package dev.kizuna.meridian.roads.world;

import dev.kizuna.meridian.roads.plan.Terrain;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.world.level.levelgen.DensityFunction;

/**
 * 寻路用的地形：问区块生成器的基础地形（噪声），不读、不建区块。一列问一次整列，从上往下找实心地面和连水算的地表，差就是水深。
 * 树、湖这些装饰阶段才长的东西看不见。问过的列记在 {@link Cache} 里，一个规划器的各条路共用（地形本身确定，谁先问都一样）。
 */
final class GeneratorTerrain implements Terrain {
    /** 每问这么多列新地形记一行日志（看规划慢不慢在地形上）。 */
    private static final int REPORT_EVERY = 20_000;

    /** 一个规划器共用的列缓存；线程安全。 */
    static final class Cache {
        final Map<Long, int[]> columns = new ConcurrentHashMap<>();
    }

    private final Forecast.Sources sources;
    private final Cache cache;
    private final String label;
    private int samples;
    private long nanos;

    GeneratorTerrain(Forecast.Sources sources, Cache cache, String label) {
        this.sources = sources;
        this.cache = cache;
        this.label = label;
    }

    @Override
    public int floor(int x, int z) {
        return column(x, z)[0];
    }

    @Override
    public int water(int x, int z) {
        return column(x, z)[1];
    }

    /** 这一个实例新问的列数（缓存里已有的不算）。 */
    int samples() {
        return samples;
    }

    long nanos() {
        return nanos;
    }

    private int[] column(int x, int z) {
        long key = ((long) x << 32) ^ (z & 0xffffffffL);
        int[] known = cache.columns.get(key);
        if (known != null) {
            return known;
        }
        long started = System.nanoTime();
        int[] column = sample(x, z);
        nanos += System.nanoTime() - started;
        cache.columns.put(key, column);
        if (++samples % REPORT_EVERY == 0) {
            Roads.LOGGER.info("铺路规划：{} 已问地形 {} 列，平均每列 {} µs", label, samples, nanos / samples / 1000);
        }
        return column;
    }

    /** 问一列：见 {@link Sampler}。 */
    private int[] sample(int x, int z) {
        return sampler().sample(x, z);
    }

    private Sampler sampler() {
        Sampler known = sampler;
        if (known == null) {
            known = Sampler.of(sources);
            sampler = known;
        }
        return known;
    }

    private Sampler sampler;

    /**
     * 直接问密度函数找地面，不走 {@code getBaseColumn}：后者每问一列都要为这一列搭一整套噪声区块、从顶到底插值 384 格，
     * 实测一列 25 ms（12-06 GameTest），一条官道问两万多列就是十几分钟。这里先用「初估地表」（一列一次）往上抬 32 格定个起点，
     * 再按 8 格一跳找到实心和空气的交界，二分到一格；一列一般十次以内的单点密度。
     * 密度大于 0 是实心，和区块生成判实心的条件一样；只是不经过格内插值，交界可能差一两格，寻路够用（铺的时候量真地面）。
     * 水：地面低于海平面就算泡在水里，水面在海平面下一格；含水层的地下湖、高处的湖看不见。
     */
    record Sampler(DensityFunction density, DensityFunction estimate, int seaLevel, int minY, int maxY) {
        private static final int STEP = 8;
        /** 从初估地表往上这么多格起找：初估常偏低（山尖的起伏不算进去），从它本身起找会落进地下的洞，把洞底当地面。 */
        private static final int ABOVE = 32;

        static Sampler of(Forecast.Sources sources) {
            var router = sources.random().router();
            var heights = sources.heights();
            return new Sampler(router.finalDensity(), router.preliminarySurfaceLevel(), sources.generator().getSeaLevel(),
                    heights.getMinY(), heights.getMaxY());
        }

        /** {floor, water}：floor 是最上面一格实心的 y，water 是水深（旱地 0）。 */
        int[] sample(int x, int z) {
            int start = (int) Math.floor(estimate.compute(new DensityFunction.SinglePointContext(x, 0, z))) + ABOVE;
            start = Math.clamp(start, minY, maxY);
            int air;
            int solid;
            if (solid(x, start, z)) {
                solid = start;
                air = start + STEP;
                while (air <= maxY && solid(x, air, z)) {
                    solid = air;
                    air += STEP;
                }
                if (air > maxY) {
                    return column(maxY);
                }
            } else {
                air = start;
                solid = start - STEP;
                while (solid >= minY && !solid(x, solid, z)) {
                    air = solid;
                    solid -= STEP;
                }
                if (solid < minY) {
                    return column(minY);
                }
            }
            while (air - solid > 1) {
                int mid = (air + solid) >> 1;
                if (solid(x, mid, z)) {
                    solid = mid;
                } else {
                    air = mid;
                }
            }
            return column(solid);
        }

        private boolean solid(int x, int y, int z) {
            return density.compute(new DensityFunction.SinglePointContext(x, y, z)) > 0;
        }

        private int[] column(int floor) {
            return new int[] {floor, Math.max(0, seaLevel - 1 - floor)};
        }
    }
}
