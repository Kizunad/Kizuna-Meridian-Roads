package dev.kizuna.meridian.roads.plan;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 折线 → 路面格子，按区块分组。折线上的点是方块格的中心（x + 0.5），路面在中心线两侧摊开 {@link RoadKind#width()} 格。
 * 每格记下离起点多远（沿路），和它是不是中心线那一格（踏石只放中心线）。
 */
public final class Raster {
    private static final double SAMPLE = 0.25;

    private Raster() { }

    /**
     * 一格路面。
     * @param along  沿路离起点多远（格）
     * @param center 中心线那一格
     */
    public record Cell(int x, int z, float along, boolean center) { }

    /** 栅格化，按区块（{@code ChunkPos.asLong} 一样的编码）分组；同一格只记第一次。 */
    public static Map<Long, List<Cell>> cells(List<int[]> points, RoadKind kind) {
        Map<Long, Cell> seen = new LinkedHashMap<>();
        int width = kind.width();
        double along = 0;
        for (int i = 0; i + 1 < points.size(); i++) {
            double ax = points.get(i)[0] + 0.5;
            double az = points.get(i)[1] + 0.5;
            double bx = points.get(i + 1)[0] + 0.5;
            double bz = points.get(i + 1)[1] + 0.5;
            double length = Math.hypot(bx - ax, bz - az);
            if (length == 0) {
                continue;
            }
            double nx = -(bz - az) / length;
            double nz = (bx - ax) / length;
            for (double t = 0; t <= length; t += SAMPLE) {
                double px = ax + (bx - ax) * t / length;
                double pz = az + (bz - az) * t / length;
                for (int lane = 0; lane < width; lane++) {
                    double offset = lane - (width - 1) / 2.0;
                    int x = (int) Math.floor(px + nx * offset);
                    int z = (int) Math.floor(pz + nz * offset);
                    long key = ((long) x << 32) ^ (z & 0xffffffffL);
                    if (!seen.containsKey(key)) {
                        seen.put(key, new Cell(x, z, (float) (along + t), lane == (width - 1) / 2));
                    }
                }
            }
            along += length;
        }
        Map<Long, List<Cell>> chunks = new HashMap<>();
        for (Cell cell : seen.values()) {
            chunks.computeIfAbsent(chunk(cell.x() >> 4, cell.z() >> 4), unused -> new ArrayList<>()).add(cell);
        }
        return chunks;
    }

    /** 和 {@code ChunkPos.pack} 一样的编码。 */
    public static long chunk(int chunkX, int chunkZ) {
        return (long) chunkX & 0xffffffffL | ((long) chunkZ & 0xffffffffL) << 32;
    }

    public static int chunkX(long chunk) {
        return (int) chunk;
    }

    public static int chunkZ(long chunk) {
        return (int) (chunk >>> 32);
    }
}
