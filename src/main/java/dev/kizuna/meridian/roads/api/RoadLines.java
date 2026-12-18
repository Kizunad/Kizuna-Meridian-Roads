package dev.kizuna.meridian.roads.api;

import dev.kizuna.meridian.roads.plan.RoadKind;
import dev.kizuna.meridian.roads.world.RoadLinesReader;
import java.util.List;
import java.util.Optional;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;

/**
 * 给别的仓用的只读查询：附近已经铺好的路。没铺的、没修成的、过水的几段都不算（过水处只有踏石，人走不稳）。
 * 只读不写，不载入区块，只在服务端主线程调。铺路整套没开（{@code meridian.roads.disabled}）或不在主世界时一律答没有。
 */
public final class RoadLines {
    private RoadLines() { }

    /**
     * 一段连着的、铺好的路。
     * @param route   是哪一条路
     * @param kind    官道还是小路
     * @param from    这条路起头那处的名字
     * @param to      这条路尽头那处的名字
     * @param points  沿路的点，每点两个数 x、z，约两格一个，次序是从 from 往 to
     * @param nearest 离查询处最近的是第几个点
     */
    public record Stretch(String route, RoadKind kind, String from, String to, List<int[]> points, int nearest) {
        public Stretch {
            points = List.copyOf(points);
        }
    }

    /** 离 pos 最近的一段路，半径内没有为空。两头各沿路取至多 reach 格，遇到没铺的或过水的就断开。高低不看。 */
    public static Optional<Stretch> nearest(ServerLevel level, BlockPos pos, double radius, double reach) {
        return RoadLinesReader.nearest(level, pos, radius, reach);
    }

    /** 这一格是不是铺好的路面：横竖位置落在路面里，高低和地表差不超过两格。 */
    public static boolean onRoad(ServerLevel level, BlockPos pos) {
        return RoadLinesReader.onRoad(level, pos);
    }
}
