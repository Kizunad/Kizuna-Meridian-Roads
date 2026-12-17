package dev.kizuna.meridian.roads.world;

import dev.kizuna.meridian.roads.plan.Raster;
import dev.kizuna.meridian.roads.plan.RoadKind;
import dev.kizuna.meridian.story.api.JianghuSites;
import dev.kizuna.meridian.story.api.StoryClaims;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

/**
 * 真实地形上量铺路的性能并拍照。系统属性（build.gradle 把 -Proads.xxx 传成 -Dmeridian.roads.xxx）：
 * <ul>
 *   <li>{@code meridian.roads.disabled=true}：整套不开，量「不开路」的对照；这时 area、flight 要给（取开路那一轮报告里的）。</li>
 *   <li>{@code meridian.roads.area=cx,cz}：量生成的 32×32 区块窗口的西北角区块；不给就沿路网挑一片。</li>
 *   <li>{@code meridian.roads.flight=x1,z1;x2,z2;…}：跑图的航线；不给就取窗口所在那条路。</li>
 *   <li>{@code meridian.roads.round=名字}：这一轮的名字，报告和截图带上它。以 keepout 开头的只拍避让对照
 *       （剑冢和起点村，见 {@link #keepoutShots}），不量性能。</li>
 * </ul>
 * 报告写在运行目录里 {@code roads-client-results.txt}，第一行 success=true；开路轮另把窗口和航线留在上一级，给不开路的对照轮用。
 */
public final class RoadsClientTest implements FabricClientGameTest {
    private static final long SEED = Long.getLong("meridian.roads.seed", 20261203L);
    private static final boolean DISABLED = Boolean.getBoolean("meridian.roads.disabled");
    private static final String ROUND = System.getProperty("meridian.roads.round", DISABLED ? "off" : "on");
    /** 拍不拍照：{@code -Proads.shots=false} 只量数字（软件渲染拍五张要五十分钟）。 */
    private static final boolean SHOTS = !"false".equals(System.getProperty("meridian.roads.shots"));
    private static final int WINDOW = 32;
    private static final int PLAN_TIMEOUT = 20 * 60 * 10;
    private static final int BACKFILL_TIMEOUT = 20 * 60 * 6;
    /** 跑图：每刻挪几格（20 格/秒，约疾跑的三倍半）。 */
    private static final double FLIGHT_STEP = 1;
    /** 在已生成的地里飞：60 格/秒，比鞘翅平飞还快，让路过的区块一下子排进补铺。 */
    private static final double BACKFILL_STEP = 3;
    private static final int FLIGHT_Y = 150;
    /** 补铺那一片离出生点多远：离开出生点附近几块已规划的区域。 */
    private static final int FAR = Forecast.REGION * 3 + 700;
    private static final int PREGEN = 40;
    private static final int IDLE_TICKS = 200;
    private static final int SETTLE = 40;
    private static final int CHUNK_TIMEOUT = 1200;
    /** 拍照时的渲染距离（区块）：俯拍 130 格高，画面约 320×180 格。 */
    private static final int SHOT_DISTANCE = 12;
    private static final int RENDER_TIMEOUT = 20 * 60;
    private static final int AERIAL = 130;
    /** 离拍照中心多远以内找取景点。 */
    private static final int SHOT_REACH = 200;
    /** 驿站那张：镜头沿官道离官道口多远、高出多少、看进站里多深。 */
    private static final double POST_BACK = 28;
    private static final int POST_HEIGHT = 18;
    private static final int POST_INSIDE = 16;
    /** 取景时查露天的格子数：沿路 13 点，每点 3 格。 */
    private static final int SPOT_COLUMNS = 13 * 3;

    /** 开路轮把窗口和航线留在运行目录上一层，给随后不开路的对照轮用。 */
    private static final String WINDOW_FILE = "../roads-client-window.txt";

    /** 避让对照：等剑冢建成、江湖布局定好最多多少刻。 */
    private static final int KEEPOUT_TIMEOUT = 20 * 60 * 8;
    /** 穿过剑冢的那条试验官道，两头各伸出剑冢多远。 */
    private static final int GRAVE_REACH = 40;
    private static final int GRAVE_AERIAL = 60;

    private static final AtomicBoolean RECORDING = new AtomicBoolean();
    private static final List<Long> TICKS = new ArrayList<>();
    private static long tickStarted;

    static {
        ServerTickEvents.START_SERVER_TICK.register(server -> tickStarted = System.nanoTime());
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (RECORDING.get()) {
                synchronized (TICKS) {
                    TICKS.add(System.nanoTime() - tickStarted);
                }
            }
        });
    }

    @Override
    public void runTest(ClientGameTestContext context) {
        StringBuilder report = new StringBuilder("种子 " + SEED + "，这一轮 " + ROUND + (DISABLED ? "（不开路）" : "（开路）") + "\n");
        try (var world = context.worldBuilder().setUseConsistentSettings(false)
                .adjustSettings(settings -> settings.setSeed(Long.toString(SEED))).create()) {
            world.getConnection().waitForChunksRender();
            var host = world.getServer();
            host.runCommand("gamerule spawn_monsters false");
            host.runCommand("gamerule advance_time false");
            host.runCommand("gamerule advance_weather false");
            host.runCommand("time set noon");
            host.runCommand("weather clear");
            host.runCommand("gamemode spectator @a");
            context.runOnClient(client -> {
                client.gui.setScreen(null);
                if (!client.gui.hud.isHidden()) {
                    client.gui.hud.toggle();
                }
            });
            BlockPos spawn = host.computeOnServer(server -> server.overworld().getRespawnData().globalPos().pos());
            report.append("出生点 ").append(spawn.toShortString()).append('\n');
            if (ROUND.startsWith("townapproach")) {
                // 开路、不开路走近原型镇的刻耗时对照，见 TownWalk.approach。
                report.append(TownWalk.approach(context, world, SEED, DISABLED));
                write("roads-client-" + ROUND + ".txt", report.toString());
                write("roads-client-results.txt", "success=true\n" + report);
                return;
            }
            if (ROUND.startsWith("townwalk") || ROUND.startsWith("townground")) {
                // 空壳镇走查（townground 只看场地不走）：要 -ProadsTownWalk 把 gametest 的原型镇装进来，见 TownWalk。
                report.append(TownWalk.run(context, world, SEED, ROUND.startsWith("townwalk"), "roads-client-" + ROUND + ".txt"));
                write("roads-client-" + ROUND + ".txt", report.toString());
                write("roads-client-results.txt", "success=true\n" + report);
                return;
            }
            if (ROUND.startsWith("keepout")) {
                report.append(waitPlanning(context, world, "出生点"));
                report.append(keepoutShots(context, world));
                write("roads-client-" + ROUND + ".txt", report.toString());
                write("roads-client-results.txt", "success=true\n" + report);
                return;
            }

            // 一、规划：玩家站在出生点，等出生点四周的区域在后台规划完；量规划期间的刻耗时和区块数。
            if (!DISABLED) {
                report.append(waitPlanning(context, world, "出生点"));
            }
            int[] area = area(world, spawn);
            List<int[]> flight = flight(world, spawn, area);
            report.append("生成窗口西北角区块 ").append(area[0]).append(',').append(area[1]).append("（-Proads.area=")
                    .append(area[0]).append(',').append(area[1]).append("）\n航线 -Proads.flight=")
                    .append(String.join(";", flight.stream().map(p -> p[0] + "," + p[1]).toList())).append('\n');
            if (!DISABLED) {
                // 不开路的对照轮没有路网可挑，照抄开路轮的窗口和航线，两边量的是同一片地。
                write(WINDOW_FILE, area[0] + "," + area[1] + "\n"
                        + String.join(";", flight.stream().map(p -> p[0] + "," + p[1]).toList()) + "\n");
            }

            // 二、区块生成：同一片 32×32 区块，主线程逐行要整块（FULL），量总时长和每块耗时。
            report.append(generate(context, world, area));

            // 三、跑图：先到起点等附近规划完、区块铺满，再沿官道高速移动（每刻传送 1 格）穿过没生成过的地，量刻耗时。
            host.runCommand("tp @a " + flight.getFirst()[0] + " " + FLIGHT_Y + " " + flight.getFirst()[1]);
            if (!DISABLED) {
                report.append(waitPlanning(context, world, "航线起点"));
            }
            context.waitTicks(IDLE_TICKS);
            report.append(fly(context, world, flight, FLIGHT_STEP));
            // 飞得比生成快，停下后还在补生成：收尾这段单独量。
            long tailPaved = paved(world);
            startRecording();
            context.waitTicks(IDLE_TICKS * 2);
            report.append("  停下后 ").append(summary(stopRecording())).append("；生成时又铺 ").append(paved(world) - tailPaved).append(" 块次\n");

            // 四、补铺：先关着规划和铺设到远处生成一大片，再打开，量补铺期间的刻耗时；然后在这片里沿路飞一趟。
            if (!DISABLED) {
                report.append(backfill(context, world, spawn));
                report.append(status(world));
                // 数字先落盘：截图要等渲染，超时也不丢前面量的。
                write("roads-client-" + ROUND + ".txt", report.toString());
                if (SHOTS) {
                    report.append(shots(context, world, area, flight));
                    report.append(postShot(context, world, flight));
                }
            }
            write("roads-client-" + ROUND + ".txt", report.toString());
            write("roads-client-results.txt", "success=true\n" + report);
        }
    }

    /**
     * 避让对照（12-13 发布阻塞，修前修后同一份测试代码各跑一轮）：
     * <ol>
     *   <li>剑冢：等剧情把剑冢建成，再收下一条东西向穿过它的试验官道，补铺完从正上方和斜侧各拍一张；</li>
     *   <li>起点村：出生点四周规划、补铺完，从起点（村钟旁）正上方拍一张。</li>
     * </ol>
     */
    private static String keepoutShots(ClientGameTestContext context, TestSingleplayerContext world) {
        var host = world.getServer();
        StringBuilder text = new StringBuilder();
        context.runOnClient(client -> {
            client.options.renderDistance().set(SHOT_DISTANCE);
            client.options.broadcastOptions();
        });
        Optional<BoundingBox> grave = Optional.empty();
        Optional<BlockPos> bell = Optional.empty();
        for (int waited = 0; waited < KEEPOUT_TIMEOUT && (grave.isEmpty() || bell.isEmpty()); waited += SETTLE) {
            grave = host.computeOnServer(server -> StoryClaims.of(server.overworld()).stream()
                    .filter(claim -> claim.key().startsWith("grave") && claim.state() == StoryClaims.State.BUILT)
                    .map(StoryClaims.Claim::box).findFirst());
            bell = host.computeOnServer(server -> JianghuSites.of(server.overworld()).flatMap(layout -> layout.sites().stream()
                    .filter(site -> site.key().equals(JianghuSites.START)).map(JianghuSites.Site::anchor).findFirst()));
            context.waitTicks(SETTLE);
        }
        if (grave.isPresent()) {
            BoundingBox box = grave.get();
            int cx = (box.minX() + box.maxX()) / 2;
            int cz = (box.minZ() + box.maxZ()) / 2;
            int west = box.minX() - GRAVE_REACH;
            int east = box.maxX() + GRAVE_REACH;
            text.append("剑冢占地 ").append(box).append('\n');
            host.runCommand("tp @a " + cx + " " + FLIGHT_Y + " " + cz);
            context.waitTicks(SETTLE);
            waitRender(world);
            Route route = Route.planned("test:keepout-grave", RoadKind.TRUNK, "剑冢西", "剑冢东",
                    List.of(new int[] {west, cz}, new int[] {east, cz}), Optional.empty(), new int[0]);
            host.runOnServer(server -> Roads.current().adoptForTest(route, Forecast.regionOf(cx), Forecast.regionOf(cz)));
            int waited = 0;
            while (waited < BACKFILL_TIMEOUT && !route.paved.containsAll(route.chunks())) {
                context.waitTick();
                waited++;
            }
            text.append("穿过剑冢的试验官道：").append(route.paved.size()).append('/').append(route.chunks().size())
                    .append(" 块铺完，等了 ").append(waited).append(" 刻\n");
            int ground = host.computeOnServer(server -> server.overworld().getHeight(Heightmap.Types.WORLD_SURFACE, cx, cz));
            shoot(context, world, "roads-keepout-grave-aerial-" + ROUND, new BlockPos(cx, ground + GRAVE_AERIAL, cz + 1),
                    new BlockPos(cx, ground, cz), 90);
            shoot(context, world, "roads-keepout-grave-side-" + ROUND, new BlockPos(cx - 6, ground + 18, cz + 34),
                    new BlockPos(cx, ground, cz), 0);
        } else {
            text.append("剑冢：").append(KEEPOUT_TIMEOUT).append(" 刻内没建成\n");
        }
        if (bell.isPresent()) {
            BlockPos at = bell.get();
            text.append("起点（村钟旁）").append(at.toShortString()).append('\n');
            host.runCommand("tp @a " + at.getX() + " " + FLIGHT_Y + " " + at.getZ());
            context.waitTicks(SETTLE);
            waitRender(world);
            for (int waited = 0; waited < BACKFILL_TIMEOUT && host.computeOnServer(server -> Roads.current().pendingBackfill() > 0); waited++) {
                context.waitTick();
            }
            int ground = host.computeOnServer(server -> server.overworld().getHeight(Heightmap.Types.WORLD_SURFACE, at.getX(), at.getZ()));
            shoot(context, world, "roads-keepout-bell-aerial-" + ROUND, new BlockPos(at.getX(), ground + AERIAL, at.getZ() + 1),
                    new BlockPos(at.getX(), ground, at.getZ()), 90);
        } else {
            text.append("起点：").append(KEEPOUT_TIMEOUT).append(" 刻内江湖布局没定\n");
        }
        return text.toString();
    }

    static String waitPlanning(ClientGameTestContext context, TestSingleplayerContext world, String where) {
        var host = world.getServer();
        int chunksBefore = host.computeOnServer(server -> server.overworld().getChunkSource().getLoadedChunksCount());
        startRecording();
        int waited = 0;
        // 先等后台排上，再等算完。
        context.waitTicks(SETTLE);
        while (waited < PLAN_TIMEOUT && host.computeOnServer(server -> Roads.current().runningJobs()) > 0) {
            context.waitTick();
            waited++;
        }
        List<Long> ticks = stopRecording();
        int chunksAfter = host.computeOnServer(server -> server.overworld().getChunkSource().getLoadedChunksCount());
        RoadStats stats = host.computeOnServer(server -> Roads.current().stats);
        int routes = host.computeOnServer(server -> Roads.current().routes().size());
        long failed = host.computeOnServer(server -> Roads.current().routes().stream().filter(Route::failed).count());
        return where + "规划：等了 " + (waited + SETTLE) + " 刻，" + stats.regionsPlanned.get() + " 块区域、" + routes + " 条路（失败 "
                + failed + "），后台共 " + stats.planNanos.get() / 1_000_000 + " ms（推算聚落 " + stats.forecastNanos.get() / 1_000_000
                + " ms，问地形 " + stats.terrainSamples.get() + " 列 " + stats.terrainNanos.get() / 1_000_000 + " ms）；期间 "
                + summary(ticks) + "；载入区块数 " + chunksBefore + " → " + chunksAfter + "\n";
    }

    /** 生成窗口：给了就用；否则挑离出生点 700–2500 格、离路最近的那一片（窗口中心落在路上）。 */
    private static int[] area(TestSingleplayerContext world, BlockPos spawn) {
        String given = System.getProperty("meridian.roads.area", remembered(0));
        if (given != null) {
            String[] parts = given.split(",");
            return new int[] {Integer.parseInt(parts[0].strip()), Integer.parseInt(parts[1].strip())};
        }
        return world.getServer().computeOnServer(server -> {
            int[] best = null;
            double bestScore = Double.MAX_VALUE;
            for (Route route : Roads.current() == null ? List.<Route>of() : Roads.current().routes()) {
                if (route.failed()) {
                    continue;
                }
                for (int[] point : route.points()) {
                    double distance = Math.hypot(point[0] - spawn.getX(), point[1] - spawn.getZ());
                    // 偏好官道、离出生点约 1000 格。
                    double score = Math.abs(distance - 1000) + (route.kind() == RoadKind.TRUNK ? 0 : 300);
                    if (distance >= 700 && distance <= 2500 && score < bestScore) {
                        bestScore = score;
                        best = point;
                    }
                }
            }
            if (best == null) {
                best = new int[] {spawn.getX() + 1000, spawn.getZ()};
            }
            return new int[] {(best[0] >> 4) - WINDOW / 2, (best[1] >> 4) - WINDOW / 2};
        });
    }

    /**
     * 航线：给了就用；否则取离出生点最近、不穿过生成窗口的那条官道，从头到尾：沿途还没生成过，
     * 飞的时候边生成边铺。出生点附近没有官道才退回窗口中心那条路。
     */
    private static List<int[]> flight(TestSingleplayerContext world, BlockPos spawn, int[] area) {
        String given = System.getProperty("meridian.roads.flight", remembered(1));
        if (given != null) {
            return Arrays.stream(given.split(";")).map(p -> p.split(","))
                    .map(p -> new int[] {Integer.parseInt(p[0].strip()), Integer.parseInt(p[1].strip())}).toList();
        }
        int cx = (area[0] + WINDOW / 2) * 16;
        int cz = (area[1] + WINDOW / 2) * 16;
        return world.getServer().computeOnServer(server -> {
            List<Route> open = (Roads.current() == null ? List.<Route>of() : Roads.current().routes()).stream()
                    .filter(route -> !route.failed()).toList();
            Optional<Route> trunk = open.stream().filter(route -> route.kind() == RoadKind.TRUNK)
                    .filter(route -> route.points().stream().noneMatch(p -> Math.max(Math.abs(p[0] - cx), Math.abs(p[1] - cz)) < WINDOW * 8 + 320))
                    .min(Comparator.comparingDouble(route -> nearest(route, spawn.getX(), spawn.getZ())));
            return trunk.or(() -> open.stream().min(Comparator.comparingDouble(route -> nearest(route, cx, cz))))
                    .map(route -> thin(route.points()))
                    .orElse(List.of(new int[] {cx - 600, cz}, new int[] {cx + 600, cz}));
        });
    }

    private static double nearest(Route route, int x, int z) {
        return route.points().stream().mapToDouble(p -> Math.hypot(p[0] - x, p[1] - z)).min().orElse(1e9);
    }

    /** 到现在生成时铺了多少块次；不开路是 0。 */
    private static long paved(TestSingleplayerContext world) {
        return world.getServer().computeOnServer(server -> Roads.current() == null ? 0L : Roads.current().stats.generatedChunks.get());
    }

    private static List<int[]> thin(List<int[]> points) {
        List<int[]> thin = new ArrayList<>();
        for (int i = 0; i < points.size(); i += 16) {
            thin.add(points.get(i));
        }
        thin.add(points.getLast());
        return thin;
    }

    private static String generate(ClientGameTestContext context, TestSingleplayerContext world, int[] area) {
        var host = world.getServer();
        long pavedBefore = host.computeOnServer(server -> Roads.current() == null ? 0 : Roads.current().stats.generatedChunks.get());
        long paveNanosBefore = host.computeOnServer(server -> Roads.current() == null ? 0 : Roads.current().stats.generatedNanos.get());
        long total = 0;
        long slowestRow = 0;
        for (int row = 0; row < WINDOW; row++) {
            int z = area[1] + row;
            long nanos = host.computeOnServer(server -> {
                ServerLevel level = server.overworld();
                long started = System.nanoTime();
                for (int x = area[0]; x < area[0] + WINDOW; x++) {
                    level.getChunkSource().getChunk(x, z, ChunkStatus.FULL, true);
                }
                return System.nanoTime() - started;
            });
            total += nanos;
            slowestRow = Math.max(slowestRow, nanos);
            context.waitTick();
        }
        long paved = host.computeOnServer(server -> Roads.current() == null ? 0 : Roads.current().stats.generatedChunks.get()) - pavedBefore;
        long paveNanos = host.computeOnServer(server -> Roads.current() == null ? 0 : Roads.current().stats.generatedNanos.get())
                - paveNanosBefore;
        int chunks = WINDOW * WINDOW;
        return String.format("生成 %d×%d 区块：共 %.0f ms，每块 %.2f ms，最慢一行 %.0f ms；其中生成时铺路 %d 块次、%.1f ms（每块次 %.2f ms）%n",
                WINDOW, WINDOW, total / 1e6, total / 1e6 / chunks, slowestRow / 1e6, paved, paveNanos / 1e6,
                paved == 0 ? 0 : paveNanos / 1e6 / paved);
    }

    private static String fly(ClientGameTestContext context, TestSingleplayerContext world, List<int[]> flight, double speed) {
        var host = world.getServer();
        long pavedBefore = host.computeOnServer(server -> Roads.current() == null ? 0 : Roads.current().stats.generatedChunks.get());
        long backfilledBefore = host.computeOnServer(server -> Roads.current() == null ? 0 : Roads.current().stats.backfilledChunks.get());
        startRecording();
        double travelled = 0;
        int steps = 0;
        int ready = 0;
        long began = System.nanoTime();
        for (int i = 0; i + 1 < flight.size(); i++) {
            int[] a = flight.get(i);
            int[] b = flight.get(i + 1);
            double length = Math.hypot(b[0] - a[0], b[1] - a[1]);
            for (double t = 0; t < length; t += speed) {
                double x = a[0] + (b[0] - a[0]) * t / length;
                double z = a[1] + (b[1] - a[1]) * t / length;
                host.runCommand(String.format("tp @a %.1f %d %.1f", x, FLIGHT_Y, z));
                boolean here = host.computeOnServer(server -> {
                    // 每刻都传送，客户端对上一次传送的确认总对不上号，移动包全被丢掉，服务器不会自己跟着换载区中心；替它换。
                    server.getPlayerList().getPlayers().forEach(player -> player.level().getChunkSource().move(player));
                    return server.overworld().getChunkSource().getChunkNow((int) Math.floor(x) >> 4, (int) Math.floor(z) >> 4) != null;
                });
                steps++;
                ready += here ? 1 : 0;
                context.waitTick();
            }
            travelled += length;
        }
        List<Long> ticks = stopRecording();
        double seconds = (System.nanoTime() - began) / 1e9;
        long paved = host.computeOnServer(server -> Roads.current() == null ? 0 : Roads.current().stats.generatedChunks.get()) - pavedBefore;
        long backfilled = host.computeOnServer(server -> Roads.current() == null ? 0 : Roads.current().stats.backfilledChunks.get())
                - backfilledBefore;
        return String.format("跑图：沿路 %.0f 格、每刻 %.0f 格（按满 20 刻每秒 %.0f 格，实际 %.0f 秒、每秒 %.1f 格）：%s；飞到时脚下区块已生成 %d/%d 刻；途中生成时铺 %d 块次、补铺 %d 块%n", travelled,
                speed, speed * 20, seconds, travelled / seconds, summary(ticks), ready, steps, paved, backfilled);
    }

    private static String backfill(ClientGameTestContext context, TestSingleplayerContext world, BlockPos spawn) {
        var host = world.getServer();
        // 先关着铺设、开着规划到远处，等那里的区域规划完，再挑离那儿最近的一段路，以它为中心关着铺设生成一大片：
        // 「先去过、后来才有路」的地方。不先规划就挑不准，一大片里可能一条路也没有。
        host.runOnServer(server -> Roads.current().paving = false);
        int far = spawn.getX() + FAR;
        int[] center = {far, spawn.getZ()};
        host.runCommand("tp @a " + far + " " + FLIGHT_Y + " " + spawn.getZ());
        context.waitTicks(SETTLE);
        int planned = 0;
        while (planned < PLAN_TIMEOUT && host.computeOnServer(server -> Roads.current().runningJobs()) > 0) {
            context.waitTick();
            planned++;
        }
        int[] onRoad = host.computeOnServer(server -> Roads.current().routes().stream().filter(r -> !r.failed())
                .flatMap(r -> r.points().stream())
                .min(Comparator.comparingDouble(p -> Math.hypot(p[0] - center[0], p[1] - center[1])))
                .orElse(null));
        if (onRoad != null && Math.hypot(onRoad[0] - center[0], onRoad[1] - center[1]) < Forecast.REGION * 2) {
            center[0] = onRoad[0];
            center[1] = onRoad[1];
        }
        int fx = center[0];
        int fz = center[1];
        host.runCommand("tp @a " + fx + " " + FLIGHT_Y + " " + fz);
        context.waitFor(client -> client.level != null && client.level.getChunkSource().hasChunk(fx >> 4, fz >> 4), CHUNK_TIMEOUT);
        // 关着铺设先生成一大片（40×40 区块）。
        long pregen = 0;
        for (int row = 0; row < PREGEN; row++) {
            int z = (fz >> 4) - PREGEN / 2 + row;
            pregen += host.computeOnServer(server -> {
                long started = System.nanoTime();
                for (int x = (fx >> 4) - PREGEN / 2; x < (fx >> 4) + PREGEN / 2; x++) {
                    server.overworld().getChunkSource().getChunk(x, z, ChunkStatus.FULL, true);
                }
                return System.nanoTime() - started;
            });
            context.waitTick();
        }
        world.getConnection().waitForChunksRender();
        startRecording();
        context.waitTicks(IDLE_TICKS);
        List<Long> idle = stopRecording();
        int loaded = host.computeOnServer(server -> server.overworld().getChunkSource().getLoadedChunksCount());

        // 打开铺设：载入着、路经过的区块排进补铺，每刻限 2 ms 慢慢铺。
        long backfilledBefore = host.computeOnServer(server -> Roads.current().stats.backfilledChunks.get());
        host.runOnServer(server -> {
            Roads.current().stats.resetBackfillTimes();
            Roads.current().setPaving(true);
        });
        int queued = host.computeOnServer(server -> Roads.current().pendingBackfill());
        startRecording();
        int waited = 0;
        while (waited < BACKFILL_TIMEOUT && host.computeOnServer(server -> Roads.current().runningJobs() > 0
                || Roads.current().pendingBackfill() > 0)) {
            context.waitTick();
            waited++;
        }
        List<Long> during = stopRecording();
        RoadStats stats = host.computeOnServer(server -> Roads.current().stats);
        long backfilled = stats.backfilledChunks.get() - backfilledBefore;
        int loadedAfter = host.computeOnServer(server -> server.overworld().getChunkSource().getLoadedChunksCount());
        String first = String.format("补铺：出生点 +%d 格处等规划 %d 刻；以最近的路点 %d,%d 为中心关着铺设生成 %d×%d 区块（%.0f ms），载入 %d 块；空转 %d 刻 %s。%n"
                        + "  打开铺设排上 %d 块，%d 刻里：补铺 %d 块，%s；补铺本身最慢一刻 %.0f µs（CPU %.0f µs）、超 2 ms 的刻 %d（按 CPU %d）、补铺刻平均 %.0f µs（CPU %.0f µs）；载入区块数 %d → %d%n",
                FAR, planned + SETTLE, fx, fz, PREGEN, PREGEN, pregen / 1e6, loaded, IDLE_TICKS, summary(idle), queued, waited,
                backfilled, summary(during), stats.slowestBackfillTick.get() / 1e3, stats.slowestBackfillCpu.get() / 1e3,
                stats.overBudgetTicks.get(), stats.overBudgetCpuTicks.get(), stats.backfillNanos.get() / 1e3 / Math.max(1, stats.backfillTicks.get()),
                stats.backfillCpuNanos.get() / 1e3 / Math.max(1, stats.backfillTicks.get()), loaded, loadedAfter)
                + backfillDetail(stats);
        // 再在这片已生成的地里沿路飞一趟：路过的区块载入时补铺。
        List<int[]> route = host.computeOnServer(server -> Roads.current().routes().stream()
                .filter(r -> !r.failed() && r.points().stream().anyMatch(p -> Math.abs(p[0] - fx) < PREGEN * 8 && Math.abs(p[1] - fz) < PREGEN * 8))
                .findFirst().map(r -> clip(r.points(), fx, fz)).orElse(List.of()));
        String second = "  这片里没有路可飞\n";
        if (route.size() >= 2) {
            host.runOnServer(server -> {
                Roads.current().stats.resetBackfillTimes();
            });
            long before = host.computeOnServer(server -> Roads.current().stats.backfilledChunks.get());
            String flown = fly(context, world, thin(route), BACKFILL_STEP);
            int tail = 0;
            startRecording();
            while (tail < BACKFILL_TIMEOUT && host.computeOnServer(server -> Roads.current().pendingBackfill() > 0)) {
                context.waitTick();
                tail++;
            }
            List<Long> rest = stopRecording();
            long after = host.computeOnServer(server -> Roads.current().stats.backfilledChunks.get());
            second = "  在这片里沿路飞：" + flown.strip() + "；之后补铺收尾 " + tail + " 刻 " + summary(rest) + "，这一趟共补铺 "
                    + (after - before) + " 块，补铺本身最慢一刻 " + stats.slowestBackfillTick.get() / 1000 + " µs、超 2 ms 的刻 "
                    + stats.overBudgetTicks.get() + "（CPU 最慢 " + stats.slowestBackfillCpu.get() / 1000 + " µs、按 CPU 超 "
                    + stats.overBudgetCpuTicks.get() + "）、补铺刻 " + stats.backfillTicks.get() + " 个\n" + backfillDetail(stats);
        }
        return first + second;
    }

    /** 补铺最慢一刻的构成、超预算的各刻、慢的各份（墙钟/CPU，µs）。两趟补铺都要打，不然超了查不出是哪一段。 */
    private static String backfillDetail(RoadStats stats) {
        return "  最慢那一刻做了 " + stats.slowestTickSlices.get() + " 份，份内共 " + stats.slowestTickSliceNanos.get() / 1000
                + " µs，最重一份 " + stats.slowestTickWorstStage + " " + stats.slowestTickWorstNanos.get() / 1000
                + " µs；超 1 ms 的份（头 32 份）：" + stats.slowSlices.stream().map(slice -> slice.stage() + " "
                        + slice.nanos() / 1000 + "/CPU " + slice.cpuNanos() / 1000).toList()
                + "；超 2 ms 的刻（头 32 刻）：" + stats.overTicks.stream().map(tick -> tick.nanos() / 1000 + "/CPU "
                        + tick.cpuNanos() / 1000 + "，" + tick.slices() + " 份共 " + tick.sliceNanos() / 1000 + "，最重 "
                        + tick.worstStage() + " " + tick.worstNanos() / 1000).toList() + "\n";
    }

    /** 只留在先生成的那一片里的点。 */
    private static List<int[]> clip(List<int[]> points, int fx, int fz) {
        return points.stream().filter(p -> Math.abs(p[0] - fx) < PREGEN * 8 - 32 && Math.abs(p[1] - fz) < PREGEN * 8 - 32).toList();
    }

    /**
     * 航拍和近景：村路在生成窗口里找，官道在跑图那条路的中段找。各挑铺好了、头顶没有树叶、不在水上的一段，
     * 上空俯拍一张，再贴地拍一张近景。渲染距离调大，不然俯拍时地面全在雾里。
     */
    private static String shots(ClientGameTestContext context, TestSingleplayerContext world, int[] area, List<int[]> flight) {
        var host = world.getServer();
        StringBuilder text = new StringBuilder();
        context.runOnClient(client -> {
            client.options.renderDistance().set(SHOT_DISTANCE);
            // 只改选项不告诉服务器，服务器仍按原来的 5 区块发，waitForChunksRender 永远等不齐。
            client.options.broadcastOptions();
        });
        int[] window = {(area[0] + WINDOW / 2) * 16, (area[1] + WINDOW / 2) * 16};
        for (RoadKind kind : RoadKind.values()) {
            String name = kind == RoadKind.TRUNK ? "官道" : "村路";
            String tag = kind == RoadKind.TRUNK ? "trunk" : "path";
            int[] center = kind == RoadKind.TRUNK ? flight.get(flight.size() / 2) : window;
            host.runCommand("tp @a " + center[0] + " " + FLIGHT_Y + " " + center[1]);
            context.waitTicks(SETTLE);
            waitRender(world);
            for (int waited = 0; waited < BACKFILL_TIMEOUT && host.computeOnServer(server -> Roads.current().pendingBackfill() > 0); waited++) {
                context.waitTick();
            }
            Optional<Spot> found = host.computeOnServer(server -> pavedSpot(server, kind, center));
            if (found.isEmpty()) {
                text.append(name).append("：附近没有铺好的一段\n");
                continue;
            }
            Spot spot = found.get();
            int ground = spot.y();
            shoot(context, world, "roads-aerial-" + tag + "-" + ROUND, new BlockPos(spot.x(), ground + AERIAL, spot.z() + 1),
                    new BlockPos(spot.x(), ground, spot.z()), 90);
            shoot(context, world, "roads-" + tag + "-" + ROUND, new BlockPos(spot.eyeX(), spot.eyeY(), spot.eyeZ()),
                    new BlockPos(spot.aheadX(), ground, spot.aheadZ()), 22);
            text.append(name).append("航拍（上空 ").append(AERIAL).append(" 格）和近景：").append(spot.x()).append(',').append(spot.z())
                    .append("，取景这一段露天的格子 ").append(spot.open()).append('/').append(SPOT_COLUMNS).append('\n');
        }
        return text.toString();
    }

    /**
     * 驿站一张：离航线中点最近的一座连着官道的驿站，镜头在站外官道上空斜着看回站里，看得出官道接进站。
     * 官道的折线从一座驿站的官道口到另一座的官道口，所以线头就是官道口。
     */
    private static String postShot(ClientGameTestContext context, TestSingleplayerContext world, List<int[]> flight) {
        var host = world.getServer();
        int[] middle = flight.get(flight.size() / 2);
        List<int[]> outward = host.computeOnServer(server -> Roads.current().routes().stream()
                .filter(route -> !route.failed() && route.id.startsWith("trunk:"))
                .flatMap(route -> java.util.stream.Stream.of(route.points(), route.points().reversed()))
                .min(Comparator.comparingDouble(points -> Math.hypot(points.getFirst()[0] - middle[0], points.getFirst()[1] - middle[1])))
                .orElse(List.of()));
        if (outward.isEmpty()) {
            return "驿站：没有连着官道的驿站\n";
        }
        int[] mouth = outward.getFirst();
        int[] eye = along(outward, POST_BACK);
        host.runCommand("tp @a " + mouth[0] + " " + FLIGHT_Y + " " + mouth[1]);
        context.waitTicks(SETTLE);
        context.waitFor(client -> client.level != null && client.level.getChunkSource().hasChunk(mouth[0] >> 4, mouth[1] >> 4)
                && client.level.getChunkSource().hasChunk(eye[0] >> 4, eye[1] >> 4), CHUNK_TIMEOUT);
        waitRender(world);
        for (int waited = 0; waited < BACKFILL_TIMEOUT && host.computeOnServer(server -> Roads.current().pendingBackfill() > 0); waited++) {
            context.waitTick();
        }
        // 镜头要高过两点之间的树梢，看向官道口再往站里 POST_INSIDE 格。
        double out = Math.max(1, Math.hypot(eye[0] - mouth[0], eye[1] - mouth[1]));
        int insideX = (int) Math.round(mouth[0] - (eye[0] - mouth[0]) / out * POST_INSIDE);
        int insideZ = (int) Math.round(mouth[1] - (eye[1] - mouth[1]) / out * POST_INSIDE);
        int[] heights = host.computeOnServer(server -> {
            ServerLevel level = server.overworld();
            int canopy = Integer.MIN_VALUE;
            for (int i = 0; i <= 8; i++) {
                canopy = Math.max(canopy, level.getHeight(Heightmap.Types.MOTION_BLOCKING,
                        mouth[0] + (eye[0] - mouth[0]) * i / 8, mouth[1] + (eye[1] - mouth[1]) * i / 8));
            }
            return new int[] {canopy, level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, mouth[0], mouth[1])};
        });
        shoot(context, world, "roads-post-" + ROUND, new BlockPos(eye[0], Math.max(heights[0] + 6, heights[1] + POST_HEIGHT), eye[1]),
                new BlockPos(insideX, heights[1], insideZ), 30);
        return "驿站：官道口 " + mouth[0] + "," + mouth[1] + "，镜头 " + eye[0] + "," + eye[1] + "\n";
    }

    /** 沿折线走 distance 格到的那一点。 */
    private static int[] along(List<int[]> points, double distance) {
        double left = distance;
        for (int i = 0; i + 1 < points.size(); i++) {
            int[] a = points.get(i);
            int[] b = points.get(i + 1);
            double length = Math.hypot(b[0] - a[0], b[1] - a[1]);
            if (length >= left && length > 0) {
                return new int[] {(int) Math.round(a[0] + (b[0] - a[0]) * left / length), (int) Math.round(a[1] + (b[1] - a[1]) * left / length)};
            }
            left -= length;
        }
        return points.getLast();
    }

    /** 取景点：路上一点、镜头位置（沿路退约 10 格、离地 5 格）、看向的点（沿路往前约 12 格），和这一段有几格露天。 */
    private record Spot(int x, int z, int y, int eyeX, int eyeY, int eyeZ, int aheadX, int aheadZ, int open) { }

    /** center 附近某种路上铺好了的、最开阔的一点。 */
    private static Optional<Spot> pavedSpot(MinecraftServer server, RoadKind kind, int[] center) {
        ServerLevel level = server.overworld();
        Spot best = null;
        for (Route route : Roads.current().routes()) {
            if (route.failed() || route.kind() != kind) {
                continue;
            }
            List<int[]> points = route.points();
            for (int i = 6; i + 7 < points.size(); i += 2) {
                int[] p = points.get(i);
                if (Math.max(Math.abs(p[0] - center[0]), Math.abs(p[1] - center[1])) > SHOT_REACH) {
                    continue;
                }
                boolean ready = true;
                int open = 0;
                int eyeGround = Integer.MIN_VALUE;
                for (int k = -6; k <= 6 && ready; k++) {
                    int[] q = points.get(i + k);
                    ready = route.paved.contains(Raster.chunk(q[0] >> 4, q[1] >> 4))
                            && level.getChunkSource().getChunkNow(q[0] >> 4, q[1] >> 4) != null;
                    for (int side = -3; side <= 3 && ready; side += 3) {
                        // 沿 x、z 两向各偏一下，不管路朝哪边都查到两侧。
                        int x = q[0] + side;
                        int z = q[1] + side;
                        if (level.getChunkSource().getChunkNow(x >> 4, z >> 4) == null) {
                            continue;
                        }
                        int top = level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z);
                        int solid = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
                        if (top == solid && level.getFluidState(new BlockPos(x, top - 1, z)).isEmpty()) {
                            open++;
                        }
                        if (k <= 0) {
                            eyeGround = Math.max(eyeGround, solid);
                        }
                    }
                }
                if (ready && (best == null || open > best.open())) {
                    int[] eye = points.get(i - 5);
                    int[] ahead = points.get(i + 6);
                    int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, p[0], p[1]);
                    best = new Spot(p[0], p[1], y, eye[0], eyeGround + 5, eye[1], ahead[0], ahead[1], open);
                }
            }
        }
        return Optional.ofNullable(best);
    }

    static void shoot(ClientGameTestContext context, TestSingleplayerContext world, String name, BlockPos eye,
                              BlockPos subject, int pitch) {
        double dx = subject.getX() - eye.getX();
        double dz = subject.getZ() - eye.getZ();
        int yaw = (int) Math.round(Math.toDegrees(Math.atan2(-dx, dz)));
        if (pitch < 90) {
            pitch = (int) Math.round(Math.toDegrees(Math.atan2(eye.getY() - subject.getY(), Math.hypot(dx, dz))));
        }
        world.getServer().runCommand("tp @a " + eye.getX() + " " + eye.getY() + " " + eye.getZ() + " " + yaw + " " + pitch);
        context.waitFor(client -> client.level != null
                && client.level.getChunkSource().hasChunk(eye.getX() >> 4, eye.getZ() >> 4)
                && client.level.getChunkSource().hasChunk(subject.getX() >> 4, subject.getZ() >> 4), CHUNK_TIMEOUT);
        context.waitTicks(SETTLE);
        waitRender(world);
        context.takeScreenshot(name);
    }

    /** 截图前等区块渲完。软件渲染、机器忙时很慢，等到 {@link #RENDER_TIMEOUT} 刻还没渲完就照拍，日志里记一笔，图由人看。 */
    static void waitRender(TestSingleplayerContext world) {
        try {
            world.getConnection().waitForChunksRender(RENDER_TIMEOUT);
        } catch (AssertionError error) {
            org.slf4j.LoggerFactory.getLogger("meridian_roads").warn("铺路截图：等了 {} 刻区块还没渲完，照拍", RENDER_TIMEOUT);
        }
    }

    private static String status(TestSingleplayerContext world) {
        return world.getServer().computeOnServer(server -> {
            // 通不出去的聚落：沾着它的路全失败。
            java.util.Map<String, Boolean> linked = new java.util.TreeMap<>();
            for (Route route : Roads.current().routes()) {
                for (String end : route.id.substring(route.id.indexOf(':') + 1).split("\\|")) {
                    linked.merge(end, !route.failed(), Boolean::logicalOr);
                }
            }
            List<String> stranded = linked.entrySet().stream().filter(e -> !e.getValue()).map(java.util.Map.Entry::getKey).toList();
            StringBuilder text = new StringBuilder("路全失败的聚落 " + stranded.size() + " 处：" + String.join("、", stranded) + "\n");
            text.append("路表（共 ").append(Roads.current().routes().size()).append(" 条）：\n");
            for (Route route : Roads.current().routes()) {
                text.append("  ").append(route.id).append(' ').append(route.from).append(" — ").append(route.to).append("：")
                        .append(route.failed() ? "失败 " + route.failure : Math.round(route.length()) + " 格，" + route.state()
                                + "，" + route.chunks().stream().filter(route.paved::contains).count() + "/" + route.chunks().size()
                                + " 块，过水 " + route.crossingCount() + (route.pavilion.isPresent() ? "，路亭" : ""))
                        .append('\n');
            }
            RoadStats stats = Roads.current().stats;
            text.append("合计：生成时铺 ").append(stats.generatedChunks.get()).append(" 块次 ")
                    .append(stats.generatedNanos.get() / 1_000_000).append(" ms；补铺 ").append(stats.backfilledChunks.get())
                    .append(" 块，补铺刻 ").append(stats.backfillTicks.get()).append(" 个，共 ")
                    .append(stats.backfillNanos.get() / 1_000_000).append(" ms\n");
            return text.toString();
        });
    }

    static void startRecording() {
        synchronized (TICKS) {
            TICKS.clear();
        }
        RECORDING.set(true);
    }

    static List<Long> stopRecording() {
        RECORDING.set(false);
        synchronized (TICKS) {
            return new ArrayList<>(TICKS);
        }
    }

    /** 刻耗时摘要：平均、九五分位、最慢一刻（毫秒）。 */
    static String summary(List<Long> ticks) {
        if (ticks.isEmpty()) {
            return "没有刻";
        }
        long[] sorted = ticks.stream().mapToLong(Long::longValue).sorted().toArray();
        double mean = Arrays.stream(sorted).average().orElse(0) / 1e6;
        double p95 = sorted[Math.min(sorted.length - 1, (int) Math.ceil(sorted.length * 0.95) - 1)] / 1e6;
        double max = sorted[sorted.length - 1] / 1e6;
        return String.format("%d 刻，MSPT 平均 %.2f ms、九五分位 %.2f ms、最慢 %.2f ms", sorted.length, mean, p95, max);
    }

    /** 不开路的轮次读开路轮留下的窗口（第 0 行）和航线（第 1 行）；开路轮或没留时返回 null。 */
    private static String remembered(int line) {
        Path file = Path.of(WINDOW_FILE);
        if (!DISABLED || !Files.isRegularFile(file)) {
            return null;
        }
        try {
            List<String> lines = Files.readAllLines(file);
            return line < lines.size() ? lines.get(line).strip() : null;
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private static void write(String name, String text) {
        try {
            Files.writeString(Path.of(name), text);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }
}
