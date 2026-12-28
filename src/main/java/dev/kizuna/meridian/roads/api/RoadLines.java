package dev.kizuna.meridian.roads.api;

import dev.kizuna.meridian.roads.plan.RoadKind;
import dev.kizuna.meridian.roads.world.RoadLinesReader;
import java.util.List;
import java.util.Optional;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

/**
 * 给别的仓用的只读查询：附近已经铺好的路（{@link #planned} 例外，它连没铺的也算）。没铺的、没修成的、过水的几段都不算（过水处只有踏石，人走不稳）。
 * 只读不写，不载入区块；除了 {@link #planned}，只在服务端主线程调。铺路整套没开（{@code meridian.roads.disabled}）或不在主世界时一律答没有。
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

    /**
     * 这块占地连外圈（和规划时绕开结构让出的一样宽）碰不碰得到已经定下的路或桥，铺没铺都算；高低不看。
     * 给后添的结构选址用：老存档的路早定了线，结构不落在线上，路就不会断在它里面。世界生成线程、推算线程上可调。
     *
     * @param seed 问的是哪个种子的主世界；和正在跑的世界对不上时答没有
     */
    public static boolean planned(long seed, BoundingBox bounds) {
        return RoadLinesReader.planned(seed, bounds);
    }
}
