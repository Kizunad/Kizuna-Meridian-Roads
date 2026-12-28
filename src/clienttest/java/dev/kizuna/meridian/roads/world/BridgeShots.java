package dev.kizuna.meridian.roads.world;

import dev.kizuna.meridian.roads.plan.Bridge;
import dev.kizuna.meridian.roads.plan.BridgeStyle;
import dev.kizuna.meridian.roads.plan.Stretches;
import java.util.Set;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockPos;

/**
 * 架桥实拍（{@code -Proads.round=bridge}）：真实种子、真的规划出来的官道，一条路先后过几条宽窄不同的河。
 * 沿路一座座走过去，等桥放好，每座拍侧面、桥头、俯看各一张；一条路上放好的不到三种就换下一条。
 */
final class BridgeShots {
    /** 种子 20261203 里配了好几种桥的官道，前面的先拍；用分号隔开。 */
    private static final String ROUTES = System.getProperty("meridian.roads.bridge.routes",
            "trunk:post@2574,2685|post@2608,2772;trunk:post@2608,2772|post@2638,2853;trunk:post@2557,2884|post@2638,2853");
    /** 先去的地方：这几条路所在的区域。 */
    private static final int START_X = Integer.getInteger("meridian.roads.bridge.x", 41_200);
    private static final int START_Z = Integer.getInteger("meridian.roads.bridge.z", 44_400);
    private static final int BUILD_TIMEOUT = 20 * 60 * 5;
    /** 一条路上放好几种才算数。 */
    private static final int KINDS = 3;
    /** 官道上碰不全的几种，另找地方各拍一座；一种最多找这么多座。 */
    private static final java.util.List<BridgeStyle> OTHERS = java.util.List.of(BridgeStyle.WOBO, BridgeStyle.ROPE, BridgeStyle.ROPE_LONG);
    private static final int OTHER_TRIES = 4;
    /** 桥外的原路查多远。 */
    private static final int NEAR = 24;

    private BridgeShots() { }

    static String run(ClientGameTestContext context, TestSingleplayerContext world) {
        StringBuilder report = new StringBuilder();
        var host = world.getServer();
        host.runCommand("tp @a " + START_X + " 150 " + START_Z);
        report.append(RoadsClientTest.waitPlanning(context, world, "桥段"));
        int most = 0;
        int number = 0;
        for (String id : ROUTES.split(";")) {
            number++;
            Route route = host.computeOnServer(server -> Roads.current().index.byId(id) == null ? null : Roads.current().index.byId(id).route());
            if (route == null || route.failed()) {
                report.append("没有这条路 ").append(id).append('\n');
                continue;
            }
            int kinds = walk(context, world, route, number, report);
            most = Math.max(most, kinds);
            if (kinds >= KINDS) {
                break;
            }
        }
        others(context, world, report);
        String stats = host.computeOnServer(server -> stats());
        report.append(stats);
        if (most < KINDS) {
            report.append("没成：一条路上最多只放好了 ").append(most).append(" 种桥\n");
        }
        return report.toString();
    }

    /** 沿一条路把桥都走到、拍下来，返回放好了几种（码头不算桥）。 */
    private static int walk(ClientGameTestContext context, TestSingleplayerContext world, Route route, int number, StringBuilder report) {
        var host = world.getServer();
        double[] along = Stretches.along(route.points());
        report.append(route.id).append(' ').append(route.from).append("—").append(route.to).append("，全程 ").append(route.spans().size()).append(" 座桥\n");
        int shot = 0;
        Set<BridgeStyle> styles = new java.util.TreeSet<>();
        Set<String> gaps = new java.util.TreeSet<>();
        for (Route.Span span : route.spans()) {
            shot++;
            if (visit(context, world, route, span, along, number, shot, gaps, report)) {
                styles.add(span.bridge.style());
            }
        }
        report.append("放好的样式 ").append(styles).append('\n');
        if (!gaps.isEmpty()) {
            report.append("没成：路心断在水里 ").append(gaps.size()).append(" 格 ").append(gaps.stream().limit(20).toList()).append('\n');
        }
        return styles.size();
    }

    /** 走到一座桥、等它放好、拍三张。放好了（不算码头）返回 true。 */
    private static boolean visit(ClientGameTestContext context, TestSingleplayerContext world, Route route, Route.Span span, double[] along,
                                 int number, int shot, Set<String> gaps, StringBuilder report) {
        var host = world.getServer();
        boolean built = false;
        Bridge bridge = span.bridge;
        int[] enter = bridge.line().getFirst();
        int[] leave = bridge.line().getLast();
        int mx = bridge.templated() ? bridge.box().centerX() : (enter[0] + leave[0]) / 2;
        int mz = bridge.templated() ? bridge.box().centerZ() : (enter[1] + leave[1]) / 2;
        host.runCommand("tp @a " + mx + " " + (bridge.deck() + 40) + " " + mz);
        String state = "没放完";
        for (int waited = 0; waited < BUILD_TIMEOUT; waited += 20) {
            context.waitTicks(20);
            int now = host.computeOnServer(server -> span.state);
            boolean paved = host.computeOnServer(server -> BridgeJob.chunks(route, span).stream()
                    .allMatch(chunk -> !route.cells().containsKey(chunk) || route.paved.contains(chunk)));
            if (now == Route.Span.BUILT && paved) {
                state = "放好";
                break;
            }
            if (now == Route.Span.REFUSED) {
                state = "没放（原因见日志「不放」）";
                break;
            }
        }
        gaps.addAll(host.computeOnServer(server -> gaps(server.overworld(), route)));
        report.append(shot).append(". 沿路 ").append(Math.round(along[bridge.first()])).append(" 格，").append(bridge.style()).append("，桥头 ")
                .append(enter[0]).append(',').append(bridge.deck()).append(',').append(enter[1]).append("，").append(state).append('\n');
        if (state.equals("放好") && bridge.style() != BridgeStyle.FERRY) {
            built = true;
            java.util.List<String> hung = host.computeOnServer(server -> overhung(server.overworld(), route, span, along));
            java.util.List<String> beyond = hung.stream().filter(it -> it.startsWith("远")).toList();
            if (!beyond.isEmpty()) {
                report.append("另记：桥要用的区块以外，路心垂着树叶 ").append(beyond).append('\n');
            }
            hung = hung.stream().filter(it -> !it.startsWith("远")).toList();
            if (!hung.isEmpty()) {
                report.append("没成：路心叫树挡住 ").append(hung.size()).append(" 格 ").append(hung.stream().limit(20).toList()).append('\n');
            }
        }
        double dx = leave[0] - enter[0];
        double dz = leave[1] - enter[1];
        double length = Math.max(1, Math.hypot(dx, dz));
        String name = "bridge-" + number + "-" + shot + "-" + bridge.style();
        BlockPos middle = new BlockPos(mx, bridge.deck() + 2, mz);
        double away = Math.max(14, length * 0.55);
        BlockPos side = clear(world, new BlockPos((int) Math.round(mx - dz / length * away), bridge.deck() + 7, (int) Math.round(mz + dx / length * away)));
        RoadsClientTest.shoot(context, world, name + "-side", side, middle, 0);
        BlockPos head = clear(world, new BlockPos((int) Math.round(enter[0] - dx / length * 6), bridge.deck() + 4, (int) Math.round(enter[1] - dz / length * 6)));
        RoadsClientTest.shoot(context, world, name + "-road", head, middle, 0);
        if (built && OTHERS.contains(bridge.style())) {
            // 人站在两头路上、平视桥身的样子：上面那张镜头碰到树会抬到树顶。
            for (boolean near : new boolean[] {true, false}) {
                BlockPos feet = host.computeOnServer(server -> onRoad(server.overworld(), route, bridge, along, near));
                if (feet != null) {
                    RoadsClientTest.shoot(context, world, name + (near ? "-walk" : "-back"), feet, middle.below(), 0);
                }
            }
        }
        RoadsClientTest.shoot(context, world, name + "-top", new BlockPos(mx, bridge.deck() + 45, mz), middle, 90);
        return built;
    }

    /** 索桥、廊桥各补一座：规划好的路里由近到远找，放好一座就换下一种。 */
    private static void others(ClientGameTestContext context, TestSingleplayerContext world, StringBuilder report) {
        for (BridgeStyle style : OTHERS) {
            record Found(Route route, Route.Span span) { }
            java.util.List<Found> found = world.getServer().computeOnServer(server -> Roads.current().routes().stream()
                    .flatMap(route -> route.spans().stream().filter(span -> span.bridge.style() == style).map(span -> new Found(route, span)))
                    .sorted(java.util.Comparator.comparingDouble(it -> Math.hypot(it.span().bridge.x() - START_X, it.span().bridge.z() - START_Z)))
                    .limit(OTHER_TRIES).toList());
            boolean built = false;
            int shot = 0;
            for (Found next : found) {
                report.append(style).append(' ').append(next.route().id).append('\n');
                shot++;
                built = visit(context, world, next.route(), next.span(), Stretches.along(next.route().points()), 9, shot,
                        new java.util.TreeSet<>(), report);
                if (built) {
                    break;
                }
            }
            if (!built) {
                report.append("没成：").append(style).append(" 找了 ").append(found.size()).append(" 座，一座也没放好\n");
            }
        }
    }

    /** 眼下载入、铺过的区块里，路心上不归桥管却还是水面的格子。 */
    private static java.util.List<String> gaps(net.minecraft.server.level.ServerLevel level, Route route) {
        java.util.List<String> found = new java.util.ArrayList<>();
        route.cells().forEach((chunk, cells) -> {
            if (!route.paved.contains(chunk) || level.getChunkSource().getChunkNow(dev.kizuna.meridian.roads.plan.Raster.chunkX(chunk),
                    dev.kizuna.meridian.roads.plan.Raster.chunkZ(chunk)) == null) {
                return;
            }
            for (var cell : cells) {
                if (cell.center() && !route.yielded(cell.along()) && route.crossingWidth(cell.along()) == 0 && !route.soft(cell.x(), cell.z())
                        && !level.getFluidState(new BlockPos(cell.x(), Paver.ground(level, cell.x(), cell.z()), cell.z())).isEmpty()) {
                    found.add(cell.x() + "," + cell.z());
                }
            }
        });
        return found;
    }

    /** 桥面、引道和桥外 {@link #NEAR} 格原路的路心上，人站的两格里有树叶、树干的格子。 */
    private static java.util.List<String> overhung(net.minecraft.server.level.ServerLevel level, Route route, Route.Span span, double[] along) {
        java.util.List<String> found = new java.util.ArrayList<>();
        double from = along[span.bridge.first()] - NEAR;
        double to = along[span.bridge.last()] + NEAR;
        var cells = new java.util.ArrayList<dev.kizuna.meridian.roads.plan.Raster.Cell>();
        route.lane(span).values().forEach(cells::addAll);
        route.cells().values().forEach(some -> some.stream()
                .filter(cell -> cell.along() >= from && cell.along() <= to && !route.yielded(cell.along())).forEach(cells::add));
        for (var cell : cells) {
            if (!cell.center() || level.getChunkSource().getChunkNow(cell.x() >> 4, cell.z() >> 4) == null) {
                continue;
            }
            BlockPos ground = new BlockPos(cell.x(), Paver.ground(level, cell.x(), cell.z()), cell.z());
            for (int up = 1; up <= 2; up++) {
                var state = level.getBlockState(ground.above(up));
                if (state.is(net.minecraft.tags.BlockTags.LEAVES) || state.is(net.minecraft.tags.BlockTags.LOGS)) {
                    boolean needed = BridgeJob.chunks(route, span).contains(dev.kizuna.meridian.roads.plan.Raster.chunk(cell.x() >> 4, cell.z() >> 4));
                    found.add((needed ? "" : "远 ") + cell.x() + "," + ground.getY() + "," + cell.z() + " " + state.getBlock().getDescriptionId());
                    break;
                }
            }
        }
        return found;
    }

    /** 离桥头约 6 格、原路路心上人站的那一格；路到头了为 null。 */
    private static BlockPos onRoad(net.minecraft.server.level.ServerLevel level, Route route, Bridge bridge, double[] along, boolean near) {
        double want = near ? along[bridge.first()] - 6 : along[bridge.last()] + 6;
        return route.cells().values().stream().flatMap(java.util.List::stream)
                .filter(cell -> cell.center() && Math.abs(cell.along() - want) < 3)
                .min(java.util.Comparator.comparingDouble(cell -> Math.abs(cell.along() - want)))
                .map(cell -> new BlockPos(cell.x(), Paver.ground(level, cell.x(), cell.z()) + 1, cell.z())).orElse(null);
    }

    /** 镜头位置在地里、树里就往上抬到露天。 */
    private static BlockPos clear(TestSingleplayerContext world, BlockPos eye) {
        return world.getServer().computeOnServer(server -> {
            int top = server.overworld().getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, eye.getX(), eye.getZ());
            return eye.atY(Math.max(eye.getY(), top + 2));
        });
    }

    private static String stats() {
        RoadStats stats = Roads.current().stats;
        long ticks = Math.max(1, stats.backfillTicks.get());
        return "配桥共 " + stats.bridgeNanos.get() / 1_000_000 + " ms（后台，规划共 " + stats.planNanos.get() / 1_000_000 + " ms）；放好 "
                + stats.bridgesBuilt.get() + " 座，没放 " + stats.bridgesRefused.get() + " 座；补铺 " + stats.backfillTicks.get() + " 刻，平均 "
                + stats.backfillNanos.get() / ticks / 1000 + " µs，最慢 " + stats.slowestBackfillTick.get() / 1000 + " µs（CPU "
                + stats.slowestBackfillCpu.get() / 1000 + " µs），CPU 超 2 ms 的 " + stats.overBudgetCpuTicks.get() + " 刻，最慢那刻最重的是"
                + stats.slowestTickWorstStage + "\n重的几份 " + stats.slowSlices.stream().map(slice -> slice.stage() + " " + slice.nanos() / 1000
                + " µs（CPU " + slice.cpuNanos() / 1000 + "）").toList() + "\n";
    }
}
