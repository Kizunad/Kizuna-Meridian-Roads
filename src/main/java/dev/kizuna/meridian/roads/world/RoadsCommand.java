package dev.kizuna.meridian.roads.world;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import java.util.Comparator;
import java.util.List;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;

/**
 * 调试命令（管理员）：{@code /meridian_roads status [半径]} 打印附近的路，每条一行：编号、种类、两头、长度、状态
 * （已规划 / 铺设中 / 铺完 / 失败）和已铺区块数，失败的写原因；末尾一行是规划和补铺的耗时统计。
 */
public final class RoadsCommand {
    private static final int DEFAULT_RADIUS = 1500;
    private static final int MAX_LINES = 30;

    private RoadsCommand() { }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("meridian_roads")
                .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                .then(Commands.literal("status")
                        .executes(context -> status(context.getSource(), DEFAULT_RADIUS))
                        .then(Commands.argument("radius", IntegerArgumentType.integer(16, 20000))
                                .executes(context -> status(context.getSource(), IntegerArgumentType.getInteger(context, "radius"))))));
    }

    private static int status(CommandSourceStack source, int radius) {
        Roads roads = Roads.current();
        if (roads == null) {
            source.sendFailure(Component.literal("铺路没开（meridian.roads.disabled）"));
            return 0;
        }
        double px = source.getPosition().x;
        double pz = source.getPosition().z;
        List<Route> near = roads.routes().stream()
                .filter(route -> distance(route, px, pz) <= radius)
                .sorted(Comparator.comparingDouble(route -> distance(route, px, pz)))
                .toList();
        source.sendSuccess(() -> Component.literal("附近 " + radius + " 格内 " + near.size() + " 条路（共收下 "
                + roads.routes().size() + " 条，后台在算 " + roads.runningJobs() + " 块，补铺排队 " + roads.pendingBackfill() + " 份）"), false);
        for (Route route : near.subList(0, Math.min(near.size(), MAX_LINES))) {
            source.sendSuccess(() -> Component.literal(line(route, px, pz)), false);
        }
        RoadStats stats = roads.stats;
        source.sendSuccess(() -> Component.literal("规划 " + stats.regionsPlanned.get() + " 块区域、" + stats.routesPlanned.get()
                + " 条路（超限重找 " + stats.routesRetried.get() + " 次），用时 " + stats.planNanos.get() / 1_000_000 + " ms（其中推算聚落 " + stats.forecastNanos.get() / 1_000_000
                + " ms、问地形 " + stats.terrainSamples.get() + " 列 " + stats.terrainNanos.get() / 1_000_000 + " ms）；生成时铺 "
                + stats.generatedChunks.get() + " 块 " + stats.generatedNanos.get() / 1_000_000 + " ms；补铺 "
                + stats.backfilledChunks.get() + " 块，最慢一刻 " + stats.slowestBackfillTick.get() / 1000 + " µs（CPU "
                + stats.slowestBackfillCpu.get() / 1000 + " µs）"), false);
        return near.size();
    }

    private static String line(Route route, double px, double pz) {
        String ends = route.from + " — " + (route.to.isEmpty() ? "（无）" : route.to);
        String kind = route.kind.name().equals("TRUNK") ? "官道" : "小路";
        if (route.failed()) {
            return "· " + kind + " " + ends + "：失败，" + route.failure + "  [" + route.id + "]";
        }
        int total = route.chunks().size();
        long paved = route.chunks().stream().filter(route.paved::contains).count();
        return "· " + kind + " " + ends + "：" + Math.round(route.length()) + " 格，" + route.state() + "（" + paved + "/" + total
                + " 块），离这 " + Math.round(distance(route, px, pz)) + " 格" + (route.crossingCount() > 0
                ? "，过水 " + route.crossingCount() + " 处" : "") + bridges(route) + (route.pavilion.isPresent() ? "，有路亭" : "")
                + "  [" + route.id + "]";
    }

    private static String bridges(Route route) {
        if (route.spans().isEmpty()) {
            return "";
        }
        long built = route.spans().stream().filter(span -> span.state == Route.Span.BUILT).count();
        long refused = route.spans().stream().filter(span -> span.state == Route.Span.REFUSED).count();
        return "，桥 " + built + "/" + route.spans().size() + (refused > 0 ? "（" + refused + " 座没放）" : "");
    }

    /** 离折线上最近一点的水平距离；没修成的路按起头那处算。 */
    private static double distance(Route route, double x, double z) {
        double best = Double.MAX_VALUE;
        for (int[] point : route.points()) {
            best = Math.min(best, Math.hypot(point[0] - x, point[1] - z));
        }
        return best;
    }
}
