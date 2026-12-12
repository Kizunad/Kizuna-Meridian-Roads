package dev.kizuna.meridian.roads.plan;

/**
 * 两种路：官道连驿站，3 格宽；小路连村子和江湖据点，2 格宽。
 * 坡度权重照「顺地形、宁可绕也不铲山」调：坡越陡代价越高，过了上限的坡不走。
 *
 * @param width      路面宽（格）
 * @param maxGrade   相邻两个格点之间允许的最大坡度（高差 / 水平距离）
 * @param slopeCost  坡度代价系数：一段的代价 = 长度 × (1 + 系数 × 坡度²)
 */
public enum RoadKind {
    TRUNK(3, 0.45, 60),
    PATH(2, 0.6, 40);

    private final int width;
    private final double maxGrade;
    private final double slopeCost;

    RoadKind(int width, double maxGrade, double slopeCost) {
        this.width = width;
        this.maxGrade = maxGrade;
        this.slopeCost = slopeCost;
    }

    public int width() {
        return width;
    }

    public double maxGrade() {
        return maxGrade;
    }

    public double slopeCost() {
        return slopeCost;
    }

    /** 路面中心线两侧各算多宽：栅格化时离中心线不超过这么远的格子算路面。 */
    public double halfWidth() {
        return width / 2.0;
    }
}
