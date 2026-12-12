package dev.kizuna.meridian.roads.plan;

/**
 * 寻路眼里的地形：只读、线程安全由实现保证。正式用生成器的基础地形柱（不建区块），单测用固定的高度表。
 */
public interface Terrain {
    /** 这一列最上面的实心方块（水底算底）的 y。 */
    int floor(int x, int z);

    /** 这一列的水深：水面高出 floor 多少格；旱地为 0。 */
    int water(int x, int z);
}
