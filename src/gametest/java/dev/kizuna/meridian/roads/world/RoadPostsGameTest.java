package dev.kizuna.meridian.roads.world;

import dev.kizuna.meridian.roads.api.RoadPosts;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;

/** 给别的仓查驿站的只读门面：和铺路推算的是同一批，结果回到主线程，不载入区块。 */
public final class RoadPostsGameTest {
    /** 离别的用例都很远的一处。 */
    private static final int REMOTE = 81_920;
    private static final int RADIUS = 1500;

    @GameTest(maxTicks = 6000)
    public void answersTheForecastOnTheServerThread(GameTestHelper test) {
        ServerLevel level = test.getLevel();
        BlockPos from = new BlockPos(REMOTE, 0, REMOTE);
        boolean[] onServerThread = new boolean[1];
        CompletableFuture<List<RoadPosts.Post>> asked = RoadPosts.near(level, from, RADIUS);
        CompletableFuture<Void> seen = asked.thenAccept(posts -> onServerThread[0] = level.getServer().isSameThread());
        test.startSequence().thenWaitUntil(() -> test.assertTrue(seen.isDone(), "驿站还在推算")).thenExecute(() -> {
            List<RoadPosts.Post> posts = asked.join();
            test.assertTrue(onServerThread[0], "结果没有交回主线程");
            var planner = Roads.current().planner;
            var expected = RoadPostsReader.within(planner::posts, REMOTE, REMOTE, RADIUS);
            test.assertTrue(posts.stream().map(RoadPosts.Post::id).toList()
                    .equals(expected.stream().map(Settlement::id).toList()), "和铺路推算的不一样：" + posts);
            test.assertTrue(level.getChunkSource().getChunkNow(REMOTE >> 4, REMOTE >> 4) == null, "查驿站不该载入区块");
        }).thenSucceed();
    }

    @GameTest
    public void otherDimensionsHaveNoneAndRadiusIsChecked(GameTestHelper test) {
        ServerLevel nether = test.getLevel().getServer().getLevel(Level.NETHER);
        if (nether != null) {
            test.assertTrue(RoadPosts.near(nether, BlockPos.ZERO, RADIUS).join().isEmpty(), "下界也答出了驿站");
        }
        try {
            RoadPosts.near(test.getLevel(), BlockPos.ZERO, RoadPosts.FARTHEST + 1);
        } catch (IllegalArgumentException refused) {
            test.succeed();
            return;
        }
        test.fail("半径过大却没拒绝");
    }
}
