package dev.kizuna.meridian.roads.api;

import dev.kizuna.meridian.roads.world.RoadPostsReader;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;

/**
 * 给别的仓用的只读查询：附近有哪些饮马驿站，没走到过、还没生成的也算。照铺路用的同一套推算，不载入区块。
 * 已经生成的驿站的各屋门位请问野外房屋仓的 {@code WildSettlements}，这里只答在哪、叫什么。
 */
public final class RoadPosts {
    /** 一次最远查多少格；再远要推算的区域太多。 */
    public static final int FARTHEST = 4096;

    private RoadPosts() { }

    /**
     * 一座驿站。
     *
     * @param id   世界里唯一不变的编号
     * @param name 路牌上的名字
     * @param at   驿站中心；高低不作数（取海平面），只认横竖
     */
    public record Post(String id, String name, BlockPos at) { }

    /**
     * pos 横竖 radius 格以内的驿站，由近及远。头一回问到的区域要在后台推算，可能等上几秒；问过的很快。
     * 在服务端主线程调，结果也交回主线程。铺路整套没开或不在主世界时答没有；推算出错时以异常完成。
     * 停服时还没算完的不再完成，别在停服的路上等它。
     *
     * @throws IllegalArgumentException radius 是负数或超过 {@link #FARTHEST}
     */
    public static CompletableFuture<List<Post>> near(ServerLevel level, BlockPos pos, int radius) {
        if (radius < 0 || radius > FARTHEST) {
            throw new IllegalArgumentException("半径要在 0 到 " + FARTHEST + " 之间：" + radius);
        }
        return RoadPostsReader.near(level, pos, radius);
    }
}
