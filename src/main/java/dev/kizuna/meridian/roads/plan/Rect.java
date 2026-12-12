package dev.kizuna.meridian.roads.plan;

/** 水平面上的一块矩形（含边），方块坐标。 */
public record Rect(int minX, int minZ, int maxX, int maxZ) {
    public static Rect around(int x, int z, int radius) {
        return new Rect(x - radius, z - radius, x + radius, z + radius);
    }

    public boolean contains(int x, int z) {
        return x >= minX && x <= maxX && z >= minZ && z <= maxZ;
    }

    public Rect inflate(int by) {
        return new Rect(minX - by, minZ - by, maxX + by, maxZ + by);
    }

    public boolean intersects(Rect other) {
        return minX <= other.maxX && maxX >= other.minX && minZ <= other.maxZ && maxZ >= other.minZ;
    }

    /** 点到矩形的水平距离，点在里头为 0。 */
    public double distance(double x, double z) {
        double dx = Math.max(0, Math.max(minX - x, x - maxX));
        double dz = Math.max(0, Math.max(minZ - z, z - maxZ));
        return Math.sqrt(dx * dx + dz * dz);
    }

    public int centerX() {
        return (minX + maxX) / 2;
    }

    public int centerZ() {
        return (minZ + maxZ) / 2;
    }
}
