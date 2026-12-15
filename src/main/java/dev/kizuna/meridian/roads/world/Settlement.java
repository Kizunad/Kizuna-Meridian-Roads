package dev.kizuna.meridian.roads.world;

import dev.kizuna.meridian.roads.plan.Rect;
import java.util.List;

/**
 * 路网的一个端点：推算出来的聚落（原版村庄、柴家村、饮马驿站、别的仓登记的镇）或江湖布局里的一处。
 *
 * @param id        世界里唯一不变的编号（种类 + 起点区块）
 * @param kind      种类
 * @param name      路标上的名字
 * @param x         中心
 * @param z         中心
 * @param bounds    整座占的范围
 * @param buildings 路不能穿的建筑（村子的街道不算）
 * @param doors     路从哪里接进来：村子的街道、柴家村的晒场、驿站两头的官道口、据点四边的门口、镇的城门外
 */
public record Settlement(String id, Kind kind, String name, int x, int z, Rect bounds, List<Rect> buildings,
                         List<Rect> doors) {
    public Settlement {
        buildings = List.copyOf(buildings);
        doors = List.copyOf(doors);
    }

    public enum Kind {
        VILLAGE, HAMLET, POST, JIANGHU,
        /** 别的仓登记的镇（{@link dev.kizuna.meridian.roads.api.RoadTowns}）：和驿站一样是官道的端点，村子的小路也能接过来。 */
        TOWN;

        /** 官道端点：驿站和镇。 */
        public boolean hub() {
            return this == POST || this == TOWN;
        }

        /** 村：连小路，至少一条路通出去。 */
        public boolean village() {
            return this == VILLAGE || this == HAMLET;
        }
    }

    public int[] center() {
        return new int[] {x, z};
    }

    public double distance(int px, int pz) {
        return Math.hypot(px - x, pz - z);
    }
}
