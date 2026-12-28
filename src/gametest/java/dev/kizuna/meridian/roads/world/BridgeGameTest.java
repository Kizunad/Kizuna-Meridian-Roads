package dev.kizuna.meridian.roads.world;

import dev.kizuna.meridian.roads.plan.Bridge;
import dev.kizuna.meridian.roads.plan.BridgePlanner;
import dev.kizuna.meridian.roads.plan.BridgeStyle;
import dev.kizuna.meridian.roads.plan.Raster;
import dev.kizuna.meridian.roads.plan.RoadKind;
import dev.kizuna.meridian.roads.plan.Smoother;
import dev.kizuna.meridian.roads.plan.Terrain;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 遇水架桥：在离夹具很远的地上挖一条南北向的河，路从西往东过去，照真的补铺放桥。 */
public final class BridgeGameTest {
    private static final Logger LOGGER = LoggerFactory.getLogger("meridian_roads");
    /** 离夹具多远；和 RoadsGameTest 的场地错开。 */
    private static final int REMOTE_X = 40_000;
    private static final int REMOTE_Z = 52_000;
    private static final int WEST = 48;
    private static final int EAST = 96;
    private static final int HALF = 32;
    private static final int DEEP = 5;
    private static final int SKY = 24;
    /** 人一步能迈上多高。 */
    private static final double STEP = 0.6;

    /** 一条河的场地。base 是河西岸第一格水、路心那一行、岸面那一层。 */
    private record Site(ServerLevel level, BlockPos base, int width) implements Terrain {
        boolean wet(int x) {
            return x >= base.getX() && x < base.getX() + width;
        }

        @Override
        public int floor(int x, int z) {
            return wet(x) ? base.getY() - DEEP : base.getY();
        }

        @Override
        public int water(int x, int z) {
            return wet(x) ? DEEP - 1 : 0;
        }

        /** 载入（强制）并挖好。 */
        Site dig() {
            force(true);
            BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
            for (int x = -WEST; x < EAST; x++) {
                for (int z = -HALF; z < HALF; z++) {
                    int wx = base.getX() + x;
                    for (int h = -DEEP - 2; h <= SKY; h++) {
                        BlockState state = h > 0 ? Blocks.AIR.defaultBlockState()
                                : h <= -DEEP ? Blocks.CLAY.defaultBlockState()
                                : wet(wx) ? h == 0 ? Blocks.AIR.defaultBlockState() : Blocks.WATER.defaultBlockState()
                                : h == 0 ? Blocks.GRASS_BLOCK.defaultBlockState() : Blocks.DIRT.defaultBlockState();
                        at.set(wx, base.getY() + h, base.getZ() + z);
                        if (level.getBlockState(at) != state) {
                            level.setBlock(at, state, Backfill.FLAGS);
                        }
                    }
                }
            }
            return this;
        }

        void force(boolean on) {
            for (int cx = (base.getX() - WEST) >> 4; cx <= (base.getX() + EAST - 1) >> 4; cx++) {
                for (int cz = (base.getZ() - HALF) >> 4; cz <= (base.getZ() + HALF - 1) >> 4; cz++) {
                    level.setChunkForced(cx, cz, on);
                    if (on) {
                        level.getChunk(cx, cz);
                    }
                }
            }
        }

        List<int[]> road() {
            return Smoother.plain(List.of(new int[] {base.getX() - 44, base.getZ() - 3}, new int[] {base.getX() + 90, base.getZ() + 4}));
        }

        Route route(String id, RoadKind kind) {
            return Route.planned("test:" + id, kind, "西岸", "东岸", road(), Optional.empty(), Planner.crossings(this, road()));
        }

        List<Bridge> bridges(RoadKind kind, boolean onlyGaps, int seed) {
            return new BridgePlanner(this, kind, road(), box -> false, box -> false, seed).plan(onlyGaps).bridges();
        }

        Map<BlockPos, BlockState> snapshot() {
            Map<BlockPos, BlockState> found = new HashMap<>();
            for (BlockPos at : BlockPos.betweenClosed(base.offset(-WEST, -DEEP, -HALF), base.offset(EAST - 1, SKY, HALF - 1))) {
                found.put(at.immutable(), level.getBlockState(at));
            }
            return found;
        }
    }

    private static Site site(GameTestHelper test, int slot, int width) {
        BlockPos origin = test.absolutePos(BlockPos.ZERO);
        int x = ((origin.getX() + REMOTE_X) >> 4 << 4) + slot * 16 * 64 + 5;
        int z = ((origin.getZ() + REMOTE_Z) >> 4 << 4) + 7;
        return new Site(test.getLevel(), new BlockPos(x, origin.getY() + 12, z), width);
    }

    private static Roads roads(GameTestHelper test) {
        Roads roads = Roads.current();
        test.assertTrue(roads != null, "铺路没开");
        return roads;
    }

    private static void adopt(Roads roads, Route route, Site site) {
        roads.adoptForTest(route, Forecast.regionOf(site.base().getX()), Forecast.regionOf(site.base().getZ()));
    }

    private static void raise(GameTestHelper test, int slot, int width, RoadKind kind, BridgeStyle style) {
        Site site = site(test, slot, width).dig();
        Route route = site.route("bridge_" + slot, kind);
        // 同宽有几种的，换着种子找到要验的那一种。
        List<Bridge> bridges = List.of();
        for (int seed = 0; seed < 4 && (bridges.isEmpty() || bridges.getFirst().style() != style); seed++) {
            bridges = site.bridges(kind, false, seed);
        }
        test.assertTrue(bridges.size() == 1 && bridges.getFirst().style() == style, "宽 " + width + " 配的是 " + bridges);
        route.bridge(bridges, false);
        Map<BlockPos, BlockState> before = site.snapshot();
        Roads roads = roads(test);
        adopt(roads, route, site);
        Route.Span span = route.spans().getFirst();
        test.succeedWhen(() -> {
            test.assertTrue(span.state != Route.Span.REFUSED, style + " 没放");
            test.assertTrue(span.state == Route.Span.BUILT, style + " 还没放完，状态 " + span.state);
            test.assertTrue(route.chunks().stream().allMatch(route.paved::contains), style + " 两头的路还没铺完");
            whole(test, site, span.bridge, roads);
            flowing(test, site, span.bridge, before);
            walkable(test, site, route, span.bridge);
            site.force(false);
        });
    }

    /** 模板里每一格都在（跨区块不缺块、转向不错位）。 */
    private static void whole(GameTestHelper test, Site site, Bridge bridge, Roads roads) {
        if (!bridge.templated()) {
            return;
        }
        var rotation = net.minecraft.world.level.block.Rotation.values()[bridge.turns()];
        for (BridgeTemplates.Cell cell : BridgeTemplates.load(site.level()).of(bridge.style()).orElseThrow()) {
            int[] at = bridge.place(cell.x(), cell.z());
            BlockPos pos = new BlockPos(at[0], bridge.y() + cell.y(), at[1]);
            BlockState now = site.level().getBlockState(pos);
            BlockState want = cell.state().rotate(rotation);
            test.assertTrue(want.isAir() || now.is(want.getBlock()), bridge.style() + " 的 " + pos.toShortString() + " 该是 " + want + "，是 " + now);
            if (cell.nbt() != null && site.level().getBlockEntity(pos) instanceof net.minecraft.world.level.block.entity.SignBlockEntity sign) {
                test.assertFalse(sign.getFrontText().getMessage(1, false).getString().isEmpty(), bridge.style() + " 的牌子没有字");
            }
        }
    }

    /** 桥下水没断：上游能顺着水走到下游；原来的水只少了桥墩那几列。 */
    private static void flowing(GameTestHelper test, Site site, Bridge bridge, Map<BlockPos, BlockState> before) {
        ServerLevel level = site.level();
        Deque<BlockPos> open = new ArrayDeque<>();
        Set<BlockPos> seen = new HashSet<>();
        for (int x = 0; x < site.width(); x++) {
            BlockPos at = site.base().offset(x, -1, -HALF);
            open.add(at);
            seen.add(at);
        }
        boolean through = false;
        while (!open.isEmpty()) {
            BlockPos at = open.poll();
            through |= at.getZ() == site.base().getZ() + HALF - 1;
            for (Direction side : Direction.Plane.HORIZONTAL) {
                BlockPos next = at.relative(side);
                if (before.containsKey(next) && level.getFluidState(next).is(FluidTags.WATER) && seen.add(next)) {
                    open.add(next);
                }
            }
        }
        test.assertTrue(through, bridge.style() + " 把水截断了");
        int lost = 0;
        int all = 0;
        for (var entry : before.entrySet()) {
            if (!entry.getValue().is(Blocks.WATER)) {
                test.assertTrue(!level.getBlockState(entry.getKey()).is(Blocks.WATER), "旱地上多了水 " + entry.getKey().toShortString());
                continue;
            }
            all++;
            if (!level.getFluidState(entry.getKey()).is(FluidTags.WATER)) {
                lost++;
                int px = entry.getKey().getX();
                int pz = entry.getKey().getZ();
                boolean under = bridge.templated() ? bridge.box().contains(px, pz) : Math.abs(pz - site.base().getZ()) <= 6;
                test.assertTrue(under, "桥外的水没了 " + entry.getKey().toShortString());
            }
        }
        LOGGER.info("架桥 GameTest：{} 宽 {}，水 {} 格，桥墩占掉 {} 格", bridge.style(), site.width(), all, lost);
    }

    /** 从路西头走到东头：每步至多迈上 0.6 格、落下 1 格，头顶容得下人，不下水。 */
    private static void walkable(GameTestHelper test, Site site, Route route, Bridge bridge) {
        ServerLevel level = site.level();
        List<int[]> road = route.points();
        BlockPos start = new BlockPos(road.getFirst()[0] + 1, site.base().getY() + 1, road.getFirst()[1]);
        Set<BlockPos> lane = new HashSet<>();
        String name = bridge == null ? "没料到的水面" : bridge.style().toString();
        if (bridge != null) {
            Raster.cells(bridge.line(), route.kind).values().forEach(cells -> cells.forEach(cell -> lane.add(new BlockPos(cell.x(), 0, cell.z()))));
        }
        route.cells().values().forEach(cells -> cells.stream().filter(cell -> !route.yielded(cell.along()))
                .forEach(cell -> lane.add(new BlockPos(cell.x(), 0, cell.z()))));
        Map<BlockPos, Double> feet = new HashMap<>();
        Deque<BlockPos> open = new ArrayDeque<>();
        double first = stand(level, start.getX(), start.getZ(), start.getY() + 1);
        feet.put(start.atY(0), first);
        open.add(start.atY(0));
        int farthest = start.getX();
        while (!open.isEmpty()) {
            BlockPos at = open.poll();
            double here = feet.get(at);
            farthest = Math.max(farthest, at.getX());
            for (Direction side : Direction.Plane.HORIZONTAL) {
                BlockPos next = at.relative(side);
                if (!lane.contains(next) || feet.containsKey(next)) {
                    continue;
                }
                double there = stand(level, next.getX(), next.getZ(), here + 1.1);
                boolean stairs = level.getBlockState(BlockPos.containing(next.getX(), there - 0.01, next.getZ())).getBlock()
                        instanceof net.minecraft.world.level.block.StairBlock;
                if (there - here > (stairs ? 1 : STEP) + 1e-6 || here - there > 1 + 1e-6) {
                    continue;
                }
                feet.put(next, there);
                open.add(next);
            }
        }
        test.assertTrue(farthest >= road.getLast()[0] - 2, name + " 走不过去：走到河西岸起 " + (farthest - site.base().getX())
                + " 格就断了" + (bridge == null ? "" : "（桥 " + bridge.line().stream()
                .map(p -> (p[0] - site.base().getX()) + "," + (p[1] - site.base().getZ())).toList() + "）"));
    }

    /** (x, z) 这一列、不高过 limit 的落脚高度；头顶不够高的不算。没有为负无穷。 */
    private static double stand(ServerLevel level, int x, int z, double limit) {
        for (int y = (int) Math.floor(limit); y > limit - 4; y--) {
            BlockPos at = new BlockPos(x, y, z);
            VoxelShape shape = level.getBlockState(at).getCollisionShape(level, at);
            if (shape.isEmpty()) {
                continue;
            }
            double top = y + shape.max(Direction.Axis.Y);
            if (top > limit) {
                return Double.NEGATIVE_INFINITY;
            }
            for (int up = 1; up <= 2; up++) {
                BlockPos head = at.above(up);
                VoxelShape above = level.getBlockState(head).getCollisionShape(level, head);
                if (!above.isEmpty() && y + up + above.min(Direction.Axis.Y) < top + 1.8) {
                    return Double.NEGATIVE_INFINITY;
                }
            }
            return top;
        }
        return Double.NEGATIVE_INFINITY;
    }

    @GameTest(maxTicks = 6000)
    public void slabOverCreek(GameTestHelper test) {
        raise(test, 0, 6, RoadKind.TRUNK, BridgeStyle.SLAB);
    }

    @GameTest(maxTicks = 6000)
    public void stoneArchOverStream(GameTestHelper test) {
        raise(test, 1, 11, RoadKind.TRUNK, BridgeStyle.STONE);
    }

    @GameTest(maxTicks = 6000)
    public void qingxiOverRiver(GameTestHelper test) {
        raise(test, 2, 17, RoadKind.TRUNK, BridgeStyle.QINGXI);
    }

    @GameTest(maxTicks = 6000)
    public void threeArchesOverRiver(GameTestHelper test) {
        raise(test, 3, 24, RoadKind.TRUNK, BridgeStyle.STONE_LONG);
    }

    @GameTest(maxTicks = 6000)
    public void coveredBridgeOverRiver(GameTestHelper test) {
        raise(test, 4, 27, RoadKind.TRUNK, BridgeStyle.WOBO);
    }

    @GameTest(maxTicks = 6000)
    public void sanduOverWideRiver(GameTestHelper test) {
        raise(test, 5, 35, RoadKind.TRUNK, BridgeStyle.SANDU);
    }

    @GameTest(maxTicks = 6000)
    public void ropeBridgeOnPath(GameTestHelper test) {
        raise(test, 6, 10, RoadKind.PATH, BridgeStyle.ROPE);
    }

    @GameTest(maxTicks = 6000)
    public void longRopeBridgeOnPath(GameTestHelper test) {
        raise(test, 7, 22, RoadKind.PATH, BridgeStyle.ROPE_LONG);
    }

    /** 原路在 x 这一排的路心。 */
    private static int middle(Route route, int x) {
        return route.cells().values().stream().flatMap(List::stream).filter(cell -> cell.center() && cell.x() == x)
                .mapToInt(Raster.Cell::z).findFirst().orElseThrow();
    }

    /** 原路在 x 这一排最南的一格。 */
    private static int southEdge(Route route, int x) {
        return route.cells().values().stream().flatMap(List::stream).filter(cell -> cell.x() == x)
                .mapToInt(Raster.Cell::z).max().orElseThrow();
    }

    /** 桥头长满树：两头往外 6 格、路两边各一格、4 格高以内的树干树叶都清掉，露在上面的树干也不留；远处的树、人放的木头和树叶不动。 */
    @GameTest(maxTicks = 6000)
    public void treesAtBridgeHeadsAreCleared(GameTestHelper test) {
        Site site = site(test, 19, 10).dig();
        ServerLevel level = site.level();
        Route route = site.route("wooded", RoadKind.PATH);
        List<Bridge> bridges = site.bridges(RoadKind.PATH, false, 0);
        test.assertTrue(bridges.size() == 1 && bridges.getFirst().style() == BridgeStyle.ROPE, "配的是 " + bridges);
        Bridge bridge = bridges.getFirst();
        int edge = (RoadKind.PATH.width() - 1) / 2 + 1;
        int reach = BridgeJob.TIP - 1;
        int[][] heads = {bridge.line().getFirst(), bridge.line().getLast()};
        int ground = site.base().getY();
        BlockState leaves = Blocks.OAK_LEAVES.defaultBlockState();
        List<BlockPos> cleared = new ArrayList<>();
        Map<BlockPos, BlockState> kept = new HashMap<>();
        // 桥门正前方和两侧：路从侧面拐上桥时，这几列不在路上，也要清。
        for (int a = -BridgeJob.TIP; a < bridge.style().length + BridgeJob.TIP; a++) {
            for (int c = -1; c <= bridge.style().breadth; c++) {
                boolean side = c < 0 || c == bridge.style().breadth;
                boolean front = a < 0 || a >= bridge.style().length;
                if (front || side && (a < bridge.style().from || a > bridge.style().to)) {
                    int[] column = bridge.column(a, c);
                    for (int up = 2; up <= BridgeJob.TIP_HIGH; up++) {
                        BlockPos at = new BlockPos(column[0], bridge.deck() + up, column[1]);
                        level.setBlock(at, leaves, Backfill.FLAGS);
                        cleared.add(at);
                    }
                }
            }
        }
        for (int i = 0; i < 2; i++) {
            int out = i == 0 ? -1 : 1;
            for (int away = 0; away <= reach; away++) {
                int x = heads[i][0] + out * away;
                int middle = middle(route, x);
                for (int dz = -edge - 5; dz <= edge + 5; dz++) {
                    for (int up = 2; up <= 6; up++) {
                        BlockPos at = new BlockPos(x, ground + up, middle + dz);
                        level.setBlock(at, leaves, Backfill.FLAGS);
                        if (Math.abs(dz) <= edge && up <= BridgeJob.TIP_HIGH) {
                            cleared.add(at);
                        } else if (Math.abs(dz) == edge + 5) {
                            // 够不着的地方用原木比：野生树叶离了树干自己会枯。
                            kept.put(at, Blocks.OAK_LOG.defaultBlockState());
                        }
                    }
                }
            }
            // 路边一棵高树；另一边是人立的去皮木头，上面搭着手放的树叶。
            for (int up = 1; up <= 9; up++) {
                BlockPos at = new BlockPos(heads[i][0] + out * 2, ground + up, middle(route, heads[i][0] + out * 2) - edge);
                level.setBlock(at, Blocks.OAK_LOG.defaultBlockState(), Backfill.FLAGS);
                cleared.add(at);
            }
            BlockPos post = new BlockPos(heads[i][0] + out * 3, ground + 1, southEdge(route, heads[i][0] + out * 3) + 1);
            kept.put(post, Blocks.STRIPPED_OAK_LOG.defaultBlockState());
            kept.put(post.above(), leaves.setValue(net.minecraft.world.level.block.LeavesBlock.PERSISTENT, true));
            kept.forEach((at, state) -> level.setBlock(at, state, Backfill.FLAGS));
        }
        cleared.removeIf(kept::containsKey);
        Roads roads = roads(test);
        route.bridge(bridges, false);
        adopt(roads, route, site);
        Route.Span span = route.spans().getFirst();
        test.succeedWhen(() -> {
            test.assertTrue(span.state != Route.Span.REFUSED, "桥没放");
            test.assertTrue(span.state == Route.Span.BUILT, "还没放完，状态 " + span.state);
            test.assertTrue(route.chunks().stream().allMatch(route.paved::contains), "两头的路还没铺完");
            for (BlockPos at : cleared) {
                BlockState now = level.getBlockState(at);
                test.assertTrue(!BridgeJob.tree(now), "桥头还有树 " + at.toShortString() + " " + now);
            }
            // 手放的树叶会改「离树干多远」，只比是不是同一种方块。
            kept.forEach((at, state) -> test.assertTrue(level.getBlockState(at).is(state.getBlock()),
                    at.toShortString() + " 从 " + state + " 变成了 " + level.getBlockState(at)));
            whole(test, site, bridge, roads);
            walkable(test, site, route, bridge);
            site.force(false);
        });
    }

    /** 桥头一棵树叫路砍断了：伸到远处的横枝和它的树叶跟着清掉，门架两侧和门楣上面的树叶清掉；旁边站着的树一格不动。 */
    @GameTest(maxTicks = 6000)
    public void cutTreesLeaveNothingHanging(GameTestHelper test) {
        Site site = site(test, 20, 10).dig();
        ServerLevel level = site.level();
        Route route = site.route("hanging", RoadKind.PATH);
        List<Bridge> bridges = site.bridges(RoadKind.PATH, false, 0);
        test.assertTrue(bridges.size() == 1 && bridges.getFirst().style() == BridgeStyle.ROPE, "配的是 " + bridges);
        Bridge bridge = bridges.getFirst();
        BlockState log = Blocks.OAK_LOG.defaultBlockState();
        // 离树干一格的树叶：原版不会让它自己枯掉，剩没剩下只看这里清没清。
        BlockState leaves = Blocks.OAK_LEAVES.defaultBlockState().setValue(net.minecraft.world.level.block.LeavesBlock.DISTANCE, 1);
        int ground = site.base().getY();
        int x = bridge.line().getFirst()[0] - 3;
        int trunk = middle(route, x) - (RoadKind.PATH.width() - 1) / 2 - 1;
        Set<BlockPos> cleared = new HashSet<>();
        Set<BlockPos> kept = new HashSet<>();
        // 路边那棵：树干在要清的列里，横枝往北伸六格，枝头一团树叶，叶下垂一条藤。
        for (int up = 1; up <= 7; up++) {
            cleared.add(set(level, x, ground + up, trunk, log));
        }
        for (int out = 1; out <= 6; out++) {
            cleared.add(set(level, x, ground + 7 + out / 3, trunk - out, log));
        }
        for (int dx = -2; dx <= 2; dx++) {
            for (int out = 4; out <= 8; out++) {
                cleared.add(set(level, x + dx, ground + 10, trunk - out, leaves));
            }
        }
        BlockPos vine = set(level, x + 2, ground + 9, trunk - 8, Blocks.VINE.defaultBlockState()
                .setValue(net.minecraft.world.level.block.VineBlock.UP, true));
        // 旁边那棵站着，树冠离枝头的树叶只隔一格。
        for (int up = 1; up <= 9; up++) {
            kept.add(set(level, x, ground + up, trunk - 12, log));
        }
        for (int dx = -2; dx <= 2; dx++) {
            for (int out = 10; out <= 14; out++) {
                kept.add(set(level, x + dx, ground + 10, trunk - out, leaves));
            }
        }
        // 门柱外侧一格、门楣上面一格。
        BridgeStyle style = bridge.style();
        for (int a : new int[] {style.from + 1, style.to - 1}) {
            for (int c = -1; c <= style.breadth; c++) {
                int[] column = bridge.column(a, c);
                for (int up = c < 0 || c == style.breadth ? 2 : 8; up <= 8; up++) {
                    cleared.add(set(level, column[0], bridge.deck() + up, column[1], leaves));
                }
            }
        }
        Roads roads = roads(test);
        route.bridge(bridges, false);
        adopt(roads, route, site);
        Route.Span span = route.spans().getFirst();
        test.succeedWhen(() -> {
            test.assertTrue(span.state != Route.Span.REFUSED, "桥没放");
            test.assertTrue(span.state == Route.Span.BUILT, "还没放完，状态 " + span.state);
            for (BlockPos at : cleared) {
                test.assertTrue(!BridgeJob.tree(level.getBlockState(at)), "还悬着 " + at.toShortString() + " " + level.getBlockState(at));
            }
            test.assertTrue(level.getBlockState(vine).isAir(), "藤还悬着");
            for (BlockPos at : kept) {
                test.assertTrue(BridgeJob.tree(level.getBlockState(at)), "旁边的树少了 " + at.toShortString());
            }
            whole(test, site, bridge, roads);
            site.force(false);
        });
    }

    private static BlockPos set(ServerLevel level, int x, int y, int z, BlockState state) {
        BlockPos at = new BlockPos(x, y, z);
        level.setBlock(at, state, Backfill.FLAGS);
        return at;
    }

    /** 老存档：存的路没有桥这一项，路早铺到两岸；断口上玩家自己搭了一条木板桥。补桥要整座不放，一格不动。 */
    @GameTest(maxTicks = 2000)
    public void oldSaveLeavesPlayerBlocksAlone(GameTestHelper test) {
        Site site = site(test, 8, 24).dig();
        Roads roads = roads(test);
        Route route = oldRoute(test, site, "old_player");
        List<Bridge> bridges = site.bridges(RoadKind.TRUNK, true, 0);
        test.assertTrue(bridges.size() == 1, "断口没配上桥");
        for (int x = -1; x <= 24; x++) {
            site.level().setBlock(site.base().offset(x, 0, bridges.getFirst().column(0, bridges.getFirst().style().lane)[1]
                    - site.base().getZ()), Blocks.OAK_PLANKS.defaultBlockState(), Backfill.FLAGS);
        }
        Map<BlockPos, BlockState> before = site.snapshot();
        adopt(roads, route, site);
        roads.bridgeLate(roads.index.byId(route.id), bridges);
        Route.Span span = route.spans().getFirst();
        test.startSequence()
                .thenWaitUntil(() -> test.assertTrue(span.state != Route.Span.WAITING && span.state != Route.Span.BUILDING, "还没查完"))
                .thenIdle(40)
                .thenExecute(() -> {
                    test.assertTrue(span.state == Route.Span.REFUSED, "桥位上有玩家的木板还是放了，状态 " + span.state);
                    before.forEach((at, state) -> test.assertTrue(site.level().getBlockState(at) == state,
                            at.toShortString() + " 从 " + state + " 变成了 " + site.level().getBlockState(at)));
                    site.force(false);
                })
                .thenSucceed();
    }

    /** 老存档：断口上什么都没有，补上，走得过去。 */
    @GameTest(maxTicks = 6000)
    public void oldSaveGapIsBridged(GameTestHelper test) {
        Site site = site(test, 9, 24).dig();
        Roads roads = roads(test);
        Map<BlockPos, BlockState> before = site.snapshot();
        Route route = oldRoute(test, site, "old_gap");
        trench(site, route);
        List<Bridge> bridges = site.bridges(RoadKind.TRUNK, true, 0);
        adopt(roads, route, site);
        roads.bridgeLate(roads.index.byId(route.id), bridges);
        Route.Span span = route.spans().getFirst();
        test.succeedWhen(() -> {
            test.assertTrue(span.state != Route.Span.REFUSED, "断口没补桥");
            test.assertTrue(span.state == Route.Span.BUILT, "还没补上，状态 " + span.state);
            flowing(test, site, span.bridge, before);
            walkable(test, site, route, span.bridge);
            site.force(false);
        });
    }

    /** 老存档：桥位上有一块区块玩家待满了五分钟，整座不补，那道沟也留着，一格不动；差一刻的照补。 */
    @GameTest(maxTicks = 6000)
    public void oldSaveLivedInChunkIsLeftAlone(GameTestHelper test) {
        Roads roads = roads(test);
        Site lived = site(test, 14, 24).dig();
        Site fresh = site(test, 15, 24).dig();
        Map<BlockPos, BlockState> before = new HashMap<>();
        Route.Span[] spans = new Route.Span[2];
        test.startSequence()
                // 刚放下的水几刻后会自己流一次；等它流完再挖沟，不然沟会被水淌满，看不出是不是补桥动的。
                .thenIdle(40)
                .thenExecute(() -> {
                    Route kept = oldRoute(test, lived, "old_lived");
                    Route bridged = oldRoute(test, fresh, "old_fresh");
                    trench(lived, kept);
                    trench(fresh, bridged);
                    before.putAll(lived.snapshot());
                    adopt(roads, kept, lived);
                    adopt(roads, bridged, fresh);
                    stay(lived, BridgeJob.LIVED_IN);
                    stay(fresh, BridgeJob.LIVED_IN - 1);
                    roads.bridgeLate(roads.index.byId(kept.id), lived.bridges(RoadKind.TRUNK, true, 0));
                    roads.bridgeLate(roads.index.byId(bridged.id), fresh.bridges(RoadKind.TRUNK, true, 0));
                    spans[0] = kept.spans().getFirst();
                    spans[1] = bridged.spans().getFirst();
                })
                .thenWaitUntil(() -> {
                    test.assertTrue(spans[0].state == Route.Span.REFUSED, "待过的区块里没有定成不放，状态 " + spans[0].state);
                    test.assertTrue(spans[1].state == Route.Span.BUILT, "没待够的没补上，状态 " + spans[1].state);
                })
                .thenExecute(() -> {
                    before.forEach((at, state) -> test.assertTrue(lived.level().getBlockState(at) == state,
                            at.toShortString() + " 从 " + state + " 变成了 " + lived.level().getBlockState(at)));
                    lived.force(false);
                    fresh.force(false);
                })
                .thenSucceed();
    }

    /** 河西岸那一块区块记成玩家待过 ticks 刻。 */
    private static void stay(Site site, long ticks) {
        site.level().getChunk((site.base().getX() - 1) >> 4, site.base().getZ() >> 4).setInhabitedTime(ticks);
    }

    /** 两条路共用一座桥，同一轮排上：都算放好，桥是整的，走得过去。 */
    @GameTest(maxTicks = 6000)
    public void twoRoadsShareOneBridge(GameTestHelper test) {
        Site site = site(test, 16, 17).dig();
        Roads roads = roads(test);
        List<Bridge> bridges = site.bridges(RoadKind.TRUNK, false, 0);
        test.assertTrue(bridges.size() == 1 && bridges.getFirst().templated(), "配的是 " + bridges);
        Route one = site.route("shared_one", RoadKind.TRUNK);
        Route two = site.route("shared_two", RoadKind.TRUNK);
        one.bridge(bridges, false);
        two.bridge(bridges, false);
        Map<BlockPos, BlockState> before = site.snapshot();
        adopt(roads, one, site);
        adopt(roads, two, site);
        test.succeedWhen(() -> {
            for (Route route : List.of(one, two)) {
                Route.Span span = route.spans().getFirst();
                test.assertTrue(span.state != Route.Span.REFUSED, route.id + " 的桥没放");
                test.assertTrue(span.state == Route.Span.BUILT, route.id + " 的桥还没放完，状态 " + span.state);
                test.assertTrue(route.chunks().stream().allMatch(route.paved::contains), route.id + " 还没铺完");
            }
            whole(test, site, bridges.getFirst(), roads);
            flowing(test, site, bridges.getFirst(), before);
            walkable(test, site, two, bridges.getFirst());
            site.force(false);
        });
    }

    /** 0.1.1 过水的样子：路铺在河底，上面四格水没了。 */
    private static void trench(Site site, Route route) {
        route.cells().values().forEach(cells -> cells.stream().filter(cell -> site.wet(cell.x())).forEach(cell -> {
            BlockPos bed = new BlockPos(cell.x(), site.base().getY() - DEEP, cell.z());
            site.level().setBlock(bed, Paver.hash(cell.x(), cell.z()) % 2 == 0 ? Blocks.COBBLESTONE.defaultBlockState()
                    : Blocks.GRAVEL.defaultBlockState(), Backfill.FLAGS);
            for (int up = 1; up < DEEP; up++) {
                site.level().setBlock(bed.above(up), Blocks.AIR.defaultBlockState(), Backfill.FLAGS);
            }
        }));
    }

    /** 没有桥的过水处：宽水一格不动，窄水只在路心水面上放踏石，路不铺到水底。 */
    @GameTest(maxTicks = 200)
    public void pavingLeavesWaterAlone(GameTestHelper test) {
        for (int width : new int[] {3, 24}) {
            Site site = site(test, width == 3 ? 12 : 13, width).dig();
            Map<BlockPos, BlockState> before = site.snapshot();
            oldRoute(test, site, "paved_" + width);
            int stones = 0;
            for (var entry : before.entrySet()) {
                if (site.wet(entry.getKey().getX()) && !site.level().getBlockState(entry.getKey()).is(entry.getValue().getBlock())) {
                    test.assertTrue(width == 3 && entry.getKey().getY() == site.base().getY() - 1,
                            "宽 " + width + " 的水里动了 " + entry.getKey().toShortString() + "：" + site.level().getBlockState(entry.getKey()));
                    stones++;
                }
            }
            test.assertTrue(width != 3 || stones >= 3, "窄水没放踏石，只有 " + stones + " 块");
            site.force(false);
        }
        test.succeed();
    }

    /** 规划里全是旱地，真地形有一段水（浅的接着深的）：路整幅架过去，走得通，底下的水不断。 */
    @GameTest(maxTicks = 400)
    public void unforeseenWaterIsDecked(GameTestHelper test) {
        Site site = site(test, 17, 14).dig();
        ServerLevel level = site.level();
        // 西边四格垫成一格深的浅滩。
        for (int x = 0; x < 4; x++) {
            for (int z = -HALF; z < HALF; z++) {
                for (int down = 2; down < DEEP; down++) {
                    level.setBlock(site.base().offset(x, -down, z), Blocks.CLAY.defaultBlockState(), Backfill.FLAGS);
                }
            }
        }
        Map<BlockPos, BlockState> before = site.snapshot();
        Route route = Route.planned("test:unforeseen", RoadKind.TRUNK, "西岸", "东岸", site.road(), Optional.empty(), new int[0]);
        route.bridge(List.of(), false);
        for (long chunk : route.chunks()) {
            Paver.wholeChunk(level, route, chunk);
        }
        walkable(test, site, route, null);
        before.forEach((at, state) -> test.assertTrue(!state.is(Blocks.WATER) || level.getFluidState(at).is(FluidTags.WATER),
                "石板底下的水没了 " + at.toShortString()));
        // 重铺一遍不变。
        Map<BlockPos, BlockState> once = site.snapshot();
        for (long chunk : route.chunks()) {
            Paver.wholeChunk(level, route, chunk);
        }
        once.forEach((at, state) -> test.assertTrue(level.getBlockState(at) == state, "重铺变了 " + at.toShortString()));
        site.force(false);
        test.succeed();
    }

    /** 别的路的指路牌正立在桥位上：不当成玩家的东西，拔掉照放；桥放好后那条路再铺，牌也不往桥上立。 */
    @GameTest(maxTicks = 6000)
    public void ownSignpostDoesNotBlockBridge(GameTestHelper test) {
        Site site = site(test, 18, 24).dig();
        ServerLevel level = site.level();
        Roads roads = roads(test);
        Route route = site.route("signed", RoadKind.TRUNK);
        List<Bridge> bridges = site.bridges(RoadKind.TRUNK, false, 0);
        test.assertTrue(bridges.size() == 1 && bridges.getFirst().templated(), "配的是 " + bridges);
        Bridge bridge = bridges.getFirst();
        // 沿着河岸往北走的路，牌立在靠河那边。
        Route other = null;
        for (int x = -12; x < 0 && other == null; x++) {
            for (int z = -8; z <= 8 && other == null; z++) {
                int[] from = {site.base().getX() + x, site.base().getZ() + z};
                Route tried = Route.planned("test:signer", RoadKind.TRUNK, "渡头", "南村",
                        Smoother.plain(List.of(from, new int[] {from[0], from[1] - 20})), Optional.empty(), new int[0]);
                Waysides.Sign sign = tried.signs().getFirst();
                if (bridge.box().contains(sign.x(), sign.z()) && !site.wet(sign.x())) {
                    other = tried;
                }
            }
        }
        test.assertTrue(other != null, "找不到牌子落在桥位上的摆法");
        other.bridge(List.of(), false);
        Waysides.Sign sign = other.signs().getFirst();
        long signed = Raster.chunk(sign.x() >> 4, sign.z() >> 4);
        for (long chunk : other.chunks()) {
            Paver.wholeChunk(level, other, chunk);
            other.paved.add(chunk);
        }
        test.assertTrue(signsAt(level, sign) == 1, "牌没立上");
        adopt(roads, other, site);
        route.bridge(bridges, false);
        adopt(roads, route, site);
        Route signer = other;
        Route.Span span = route.spans().getFirst();
        test.succeedWhen(() -> {
            test.assertTrue(span.state != Route.Span.REFUSED, "被自家的路牌挡住，桥没放");
            test.assertTrue(span.state == Route.Span.BUILT, "还没放完，状态 " + span.state);
            whole(test, site, bridge, roads);
            Paver.wholeChunk(level, signer, signed);
            test.assertTrue(signsAt(level, sign) == 0, "桥上还有路牌");
            site.force(false);
        });
    }

    private static int signsAt(ServerLevel level, Waysides.Sign sign) {
        int found = 0;
        int top = level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, sign.x(), sign.z());
        for (int y = top; y > top - 12; y--) {
            found += level.getBlockState(new BlockPos(sign.x(), y, sign.z())).is(Blocks.SPRUCE_SIGN) ? 1 : 0;
        }
        return found;
    }

    /** 0.1.1 存下来的样子：编出来再去掉桥那一项读回来，区块都算铺过。 */
    private static Route oldRoute(GameTestHelper test, Site site, String id) {
        Route fresh = site.route(id, RoadKind.TRUNK);
        fresh.bridge(List.of(), false);
        for (long chunk : fresh.chunks()) {
            Paver.wholeChunk(site.level(), fresh, chunk);
            fresh.paved.add(chunk);
        }
        CompoundTag tag = (CompoundTag) Route.CODEC.encodeStart(NbtOps.INSTANCE, fresh).getOrThrow();
        tag.remove("bridges");
        Route old = Route.CODEC.parse(NbtOps.INSTANCE, tag).getOrThrow();
        test.assertTrue(old.bridgeless(), "没有桥这一项的老路该等着补配");
        return old;
    }

    /** 对岸的区块没载入：不放、不去载入，这一岸一格不动。 */
    @GameTest(maxTicks = 2000)
    public void bridgeWaitsForEveryChunkWithoutLoading(GameTestHelper test) {
        Site site = site(test, 10, 24);
        ServerLevel level = site.level();
        int cx = (site.base().getX() - 12) >> 4;
        int cz = site.base().getZ() >> 4;
        level.setChunkForced(cx, cz, true);
        level.getChunk(cx, cz);
        Route route = site.route("waits", RoadKind.TRUNK);
        List<Bridge> bridges = site.bridges(RoadKind.TRUNK, false, 0);
        route.bridge(bridges, false);
        Set<Long> chunks = BridgeJob.chunks(route, route.spans().getFirst());
        List<Long> absent = new ArrayList<>(chunks.stream()
                .filter(chunk -> level.getChunkSource().getChunkNow(Raster.chunkX(chunk), Raster.chunkZ(chunk)) == null).toList());
        test.assertTrue(chunks.contains(Raster.chunk(cx, cz)) && !absent.isEmpty(), "场地不对：桥位没有一半载入一半没载入");
        adopt(roads(test), route, site);
        test.startSequence()
                .thenIdle(200)
                .thenExecute(() -> {
                    test.assertTrue(route.spans().getFirst().state == Route.Span.WAITING, "区块没齐就动了，状态 " + route.spans().getFirst().state);
                    test.assertTrue(absent.stream().anyMatch(chunk -> level.getChunkSource().getChunkNow(Raster.chunkX(chunk), Raster.chunkZ(chunk)) == null),
                            "为了放桥把区块都载入了");
                    level.setChunkForced(cx, cz, false);
                })
                .thenSucceed();
    }

    /** 重进世界：桥的位置、状态、折线都一样。 */
    @GameTest(maxTicks = 100)
    public void bridgesSurviveReload(GameTestHelper test) {
        Site site = site(test, 11, 24);
        Route route = site.route("reload_bridge", RoadKind.TRUNK);
        route.bridge(site.bridges(RoadKind.TRUNK, false, 1), true);
        route.spans().getFirst().state = Route.Span.BUILDING;
        Route back = Route.CODEC.parse(NbtOps.INSTANCE, Route.CODEC.encodeStart(NbtOps.INSTANCE, route).getOrThrow()).getOrThrow();
        Bridge a = route.spans().getFirst().bridge;
        Bridge b = back.spans().getFirst().bridge;
        test.assertTrue(a.samePlace(b) && a.first() == b.first() && a.last() == b.last() && a.from() == b.from() && a.to() == b.to()
                && a.deck() == b.deck() && java.util.Arrays.deepEquals(a.line().toArray(), b.line().toArray()), "桥变了：" + a + " → " + b);
        test.assertTrue(back.spans().getFirst().state == Route.Span.BUILDING && back.spans().getFirst().late, "桥的状态没存住");
        test.succeed();
    }
}
