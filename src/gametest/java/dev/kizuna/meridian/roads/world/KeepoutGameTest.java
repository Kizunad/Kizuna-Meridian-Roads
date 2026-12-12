package dev.kizuna.meridian.roads.world;

import dev.kizuna.meridian.roads.plan.Raster;
import dev.kizuna.meridian.roads.plan.Rect;
import dev.kizuna.meridian.roads.plan.RoadKind;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

/**
 * 铺路不碰剧情建筑（12-13 发布阻塞）：剧情占地里补铺一格不动、占地外照常铺；村子旁论剑观武台的候选地上铺过路以后，
 * 剧情量地不再判「地面有人盖过东西」。剧情的登记和量地是包内的，这里用反射调（只在测试里）。
 */
public class KeepoutGameTest {
    private static final int REMOTE = 40_000;
    private static final String STORY = "dev.kizuna.meridian.story.fabric.";
    private static final String CLAIM = "roads_test/sword_grave";
    /** 测试村子半边宽（和剧情的论剑观武台夹具一样，21 格见方）。 */
    private static final int HALF_VILLAGE = 10;
    /** 东边最近一档候选：离村子外框 16 格；门楼朝西时门在台西边正中（z 偏 25）。 */
    private static final int NEAR_GAP = 16;
    private static final int GATE_Z = 25;
    private static final int PLOT_X = 49;
    private static final int PLOT_Z = 50;
    private static final int SKIRT = 8;

    /**
     * 剑冢落成以后才收下一条穿过它的官道：补铺把两头铺上，剑冢占地（灰化土、沙砾地面和石碑）一格不变。
     * 剑冢用一块灰化土地面加石碑代替（就是 12-13 被压成沙砾的那种地面），按建成登记进剧情的新地登记。
     */
    @GameTest(maxTicks = 1200)
    public void storyFootprintIsLeftAloneByBackfill(GameTestHelper test) {
        ServerLevel level = test.getLevel();
        Roads roads = Roads.current();
        test.assertTrue(roads != null, "铺路没开");
        BlockPos base = chunkCorner(test, 3);
        int cx = base.getX() >> 4;
        int cz = base.getZ() >> 4;
        level.setChunkForced(cx, cz, true);
        level.setChunkForced(cx + 1, cz, true);
        int y = base.getY();
        for (int x = 0; x < 32; x++) {
            for (int z = 0; z < 16; z++) {
                level.setBlock(base.offset(x, -1, z), Blocks.DIRT.defaultBlockState(), 2);
                level.setBlock(base.offset(x, 0, z), Blocks.GRASS_BLOCK.defaultBlockState(), 2);
                for (int h = 1; h <= 5; h++) {
                    level.setBlock(base.offset(x, h, z), Blocks.AIR.defaultBlockState(), 2);
                }
            }
        }
        BoundingBox box = new BoundingBox(base.getX() + 12, y - 1, base.getZ() + 3, base.getX() + 21, y + 3, base.getZ() + 13);
        for (int x = box.minX(); x <= box.maxX(); x++) {
            for (int z = box.minZ(); z <= box.maxZ(); z++) {
                level.setBlock(new BlockPos(x, y, z), (x + z) % 3 == 0 ? Blocks.GRAVEL.defaultBlockState()
                        : Blocks.PODZOL.defaultBlockState(), 2);
            }
        }
        BlockPos stele = new BlockPos(box.minX() + 4, y + 1, base.getZ() + 8);
        level.setBlock(stele, Blocks.MOSSY_STONE_BRICKS.defaultBlockState(), 2);
        level.setBlock(stele.above(), Blocks.MOSSY_STONE_BRICK_WALL.defaultBlockState(), 2);
        Object ground = freshGround(level);
        call(ground, "built", new Class<?>[] {String.class, BoundingBox.class}, CLAIM, box);
        roads.refreshKeepout();
        Map<BlockPos, BlockState> before = new HashMap<>();
        for (int x = box.minX() - Keepout.CLAIM_MARGIN; x <= box.maxX() + Keepout.CLAIM_MARGIN; x++) {
            for (int z = box.minZ() - Keepout.CLAIM_MARGIN; z <= box.maxZ() + Keepout.CLAIM_MARGIN; z++) {
                for (int h = y - 1; h <= y + 4; h++) {
                    BlockPos at = new BlockPos(x, h, z);
                    before.put(at, level.getBlockState(at));
                }
            }
        }
        Route route = Route.planned("test:claim", RoadKind.TRUNK, "西头", "东头",
                List.of(new int[] {base.getX() + 1, base.getZ() + 8}, new int[] {base.getX() + 30, base.getZ() + 8}),
                Optional.empty(), new int[0]);
        long west = Raster.chunk(cx, cz);
        long east = Raster.chunk(cx + 1, cz);
        roads.adoptForTest(route, Forecast.regionOf(base.getX()), Forecast.regionOf(base.getZ()));
        test.succeedWhen(() -> {
            test.assertTrue(route.paved.contains(west) && route.paved.contains(east), "两块还没补铺完");
            for (var entry : before.entrySet()) {
                BlockState now = level.getBlockState(entry.getKey());
                test.assertTrue(now == entry.getValue(), "剧情占地里 " + entry.getKey().toShortString() + " 从 "
                        + entry.getValue() + " 变成了 " + now);
            }
            for (int x : new int[] {3, 8, 26, 29}) {
                BlockState road = level.getBlockState(base.offset(x, 0, 8));
                test.assertTrue(road.is(Blocks.GRAVEL) || road.is(Blocks.COARSE_DIRT) || road.is(Blocks.COBBLESTONE)
                        || road.is(Blocks.MOSSY_COBBLESTONE), "占地外 x+" + x + " 没照常铺，是 " + road);
            }
            call(ground, "release", new Class<?>[] {String.class}, CLAIM);
            roads.refreshKeepout();
            level.setChunkForced(cx, cz, false);
            level.setChunkForced(cx + 1, cz, false);
        });
    }

    /**
     * 村子东边最近一档论剑观武台的候选地上铺了官道和小路：剧情量这块地（LeitaiPlot.survey）不判「地面有人盖过东西」，
     * 路也真的铺进了这块地。
     */
    @GameTest(maxTicks = 2400)
    public void leitaiPlotBesideVillageStaysUsable(GameTestHelper test) {
        String result = besideVillage(test, 4, true);
        test.assertFalse(result.contains("有人盖过"), "论剑观武台的候选地被路占了：" + result);
        test.succeed();
    }

    /** 对照：同样的路不记村子（没有软地带），剧情量地就判「地面有人盖过东西」。证明上一条量得出来。 */
    @GameTest(maxTicks = 2400)
    public void leitaiPlotWithoutSoftZoneIsBlocked(GameTestHelper test) {
        String result = besideVillage(test, 5, false);
        test.assertTrue(result.contains("有人盖过"), "对照没有判出路面：" + result);
        test.succeed();
    }

    /** 搭一座 21 格见方的村子、东边铺官道和小路，返回剧情量东边最近一档候选地的结果。 */
    private static String besideVillage(GameTestHelper test, int slot, boolean soft) {
        ServerLevel level = test.getLevel();
        BlockPos base = chunkCorner(test, slot);
        int y = base.getY();
        Rect village = new Rect(base.getX() + 8, base.getZ() + 48, base.getX() + 8 + 2 * HALF_VILLAGE,
                base.getZ() + 48 + 2 * HALF_VILLAGE);
        int cz = village.centerZ();
        int west = village.maxX() + 1 + NEAR_GAP;
        int north = cz - GATE_Z;
        // 量地看台占地四周再加 8 格；路一直伸到台以东。
        int minX = village.minX() - SKIRT;
        int maxX = west + PLOT_X + SKIRT + 40;
        int minZ = north - SKIRT;
        int maxZ = north + PLOT_Z + SKIRT;
        for (int chunkX = minX >> 4; chunkX <= maxX >> 4; chunkX++) {
            for (int chunkZ = minZ >> 4; chunkZ <= maxZ >> 4; chunkZ++) {
                level.setChunkForced(chunkX, chunkZ, true);
                level.getChunk(chunkX, chunkZ);
            }
        }
        // 一片平整的草地：清掉原地形（树、水、坡），量地只剩路这一个变数。
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                int top = level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z);
                for (int h = y + 1; h <= Math.max(top, y + 6); h++) {
                    level.setBlock(new BlockPos(x, h, z), Blocks.AIR.defaultBlockState(), 2);
                }
                for (int h = y - 3; h < y; h++) {
                    level.setBlock(new BlockPos(x, h, z), Blocks.DIRT.defaultBlockState(), 2);
                }
                level.setBlock(new BlockPos(x, y, z), Blocks.GRASS_BLOCK.defaultBlockState(), 2);
            }
        }
        List<Rect> villages = soft ? List.of(village) : List.of();
        int from = village.centerX();
        int to = west + PLOT_X + 30;
        Route trunk = Route.planned("test:leitai-trunk-" + slot, RoadKind.TRUNK, "村子", "东边",
                List.of(new int[] {from, cz}, new int[] {to, cz}), Optional.empty(), new int[0], villages);
        Route path = Route.planned("test:leitai-path-" + slot, RoadKind.PATH, "村子", "东边",
                List.of(new int[] {from, cz + 8}, new int[] {to, cz + 8}), Optional.empty(), new int[0], villages);
        for (Route route : List.of(trunk, path)) {
            for (long chunk : route.chunks()) {
                Paver.Job job = new Paver.Job(route, chunk);
                while (!job.step(level, Backfill.FLAGS, Paver.SLICE)) {
                    // 一份接一份。
                }
            }
        }
        BlockState inPlot = level.getBlockState(new BlockPos(west + 20, y, cz));
        test.assertTrue(!inPlot.is(Blocks.GRASS_BLOCK), "官道没有铺进候选地，还是 " + inPlot);
        BlockState pathInPlot = level.getBlockState(new BlockPos(west + 20, y, cz + 8));
        test.assertTrue(!pathInPlot.is(Blocks.GRASS_BLOCK), "小路没有铺进候选地，还是 " + pathInPlot);
        Object survey;
        try {
            Class<?> plot = Class.forName(STORY + "LeitaiPlot");
            Method method = plot.getDeclaredMethod("survey", ServerLevel.class, int.class, int.class, Rotation.class);
            method.setAccessible(true);
            survey = method.invoke(null, level, west, north, Rotation.NONE);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("调不到剧情的论剑观武台量地", error);
        }
        for (int chunkX = minX >> 4; chunkX <= maxX >> 4; chunkX++) {
            for (int chunkZ = minZ >> 4; chunkZ <= maxZ >> 4; chunkZ++) {
                level.setChunkForced(chunkX, chunkZ, false);
            }
        }
        Roads.LOGGER.info("铺路 GameTest：论剑观武台候选地（{}软地带）量地结果 {}", soft ? "有" : "没有", survey);
        return String.valueOf(survey);
    }

    private static Object freshGround(ServerLevel level) {
        try {
            Method get = Class.forName(STORY + "FreshGround").getDeclaredMethod("get", ServerLevel.class);
            get.setAccessible(true);
            return get.invoke(null, level);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("调不到剧情的新地登记", error);
        }
    }

    private static void call(Object target, String name, Class<?>[] types, Object... args) {
        try {
            Method method = target.getClass().getDeclaredMethod(name, types);
            method.setAccessible(true);
            method.invoke(target, args);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("调不到剧情的 " + name, error);
        }
    }

    /** 离夹具很远的一块区块（按 slot 错开，和 RoadsGameTest 的 0、1 号错开），返回区块西北角、测试地面那一层。 */
    private static BlockPos chunkCorner(GameTestHelper test, int slot) {
        BlockPos origin = test.absolutePos(BlockPos.ZERO);
        int x = ((origin.getX() + REMOTE) >> 4 << 4) + slot * 16 * 64;
        int z = (origin.getZ() + REMOTE) >> 4 << 4;
        return new BlockPos(x, origin.getY(), z);
    }
}
