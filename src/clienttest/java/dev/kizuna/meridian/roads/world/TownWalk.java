package dev.kizuna.meridian.roads.world;

import dev.kizuna.meridian.roads.plan.Rect;
import dev.kizuna.meridian.roads.town.TestTown;
import dev.kizuna.meridian.wildhouses.api.WildHouse;
import dev.kizuna.meridian.wildhouses.api.WildSettlement;
import dev.kizuna.meridian.wildhouses.api.WildSettlements;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * 空壳镇走查（{@code -Proads.round=townwalk}，要带 {@code -ProadsTownWalk} 把 gametest 里的原型镇装进客户端）：
 * 新世界里推算出原型镇，到镇上等路网规划、补铺完，找一条接到城门的路；从路上离城门 {@link #APPROACH} 格处
 * 按疾跑速度走进城门、走到十字口、右转走到侧门，逐刻录一帧；再拍一张俯视。走之前逐间查空壳屋的地基：
 * 悬空（圆石轮廓下面是空气或水）、埋地（轮廓上一格或屋里地面一格是实心地形）。只报数，不判过不过；
 * 镇推算不出、没有路接到城门才算没过。帧写到 {@code -Proads.frames=<目录>}（不给就写运行目录下 townwalk-frames）。
 */
final class TownWalk {
    /** 城门外沿路走多少格再进门。 */
    static final double APPROACH = 48;
    /** 每帧走多少格：疾跑约每秒 5.6 格，20 帧一秒。 */
    static final double STEP = 0.28;
    /** 镜头看向前方多少格（转弯自然变平滑）。 */
    static final double LOOK_AHEAD = 9;
    static final int WIDTH = 960;
    static final int HEIGHT = 540;
    static final int SHOT_DISTANCE = 12;
    static final int SETTLE = 40;
    static final int BACKFILL_TIMEOUT = 20 * 60 * 6;
    /** 地面平滑：前后各几帧取平均（不低于实地）。 */
    static final int SMOOTH = 8;

    private TownWalk() { }

    /**
     * walk 为假（{@code -Proads.round=townground…}）：只落镇、查地基台面和残留的树、拍俯视，不走不录帧；配
     * {@code -Proads.townFlat=true} 量整地以前的老做法。报告写到 report 这个文件名。
     */
    static String run(ClientGameTestContext context, TestSingleplayerContext world, long seed, boolean walk, String report) {
        var host = world.getServer();
        StringBuilder text = new StringBuilder(walk ? "空壳镇走查，种子 " : "空壳镇场地（不走），种子 ").append(seed)
                .append(TestTown.flat() ? "，老做法（不整地）" : "，分台整地").append('\n');
        context.runOnClient(client -> {
            client.options.renderDistance().set(SHOT_DISTANCE);
            client.options.broadcastOptions();
        });

        // 一、推算镇在哪（后台线程，和铺路 GameTest 同一套推算）。
        CompletableFuture<Optional<Settlement>> forecast = host.computeOnServer(server -> {
            ServerLevel level = server.overworld();
            return CompletableFuture.supplyAsync(() -> Forecast.region(RoadsGameTest.overworld(level, seed), TestTown.SITE_REGION,
                    TestTown.SITE_REGION).stream().filter(s -> s.kind() == Settlement.Kind.TOWN).findFirst());
        });
        int waited = 0;
        while (!forecast.isDone() && waited < 20 * 60 * 20) {
            context.waitTicks(SETTLE);
            waited += SETTLE;
        }
        Optional<Settlement> town = forecast.isDone() ? forecast.join() : Optional.empty();
        if (town.isEmpty()) {
            throw new AssertionError("推算不出原型镇（等了 " + waited + " 刻）");
        }
        Settlement forecastTown = town.get();
        text.append("推算：镇心 ").append(forecastTown.x()).append(',').append(forecastTown.z()).append("，推算用了 ").append(waited)
                .append(" 刻\n");

        // 二、到镇上：等规划、等镇落地登记、等补铺。
        host.runCommand("tp @a " + forecastTown.x() + " 200 " + forecastTown.z());
        context.waitTicks(SETTLE);
        long planBegan = System.nanoTime();
        text.append(waitTown(context, world, forecastTown));
        text.append(String.format(Locale.ROOT, "镇上规划墙钟 %.0f 秒（规划在 Roads 后台线程池算，主线程只收结果）%n", (System.nanoTime() - planBegan) / 1e9));
        // 数字先落盘：后面等渲染、等补铺可能超时。
        write(report, text.toString());
        long placeBegan = System.nanoTime();
        RoadsClientTest.startRecording();
        RoadsClientTest.waitRender(world);
        Optional<WildSettlement> placed = Optional.empty();
        for (int i = 0; i < BACKFILL_TIMEOUT && placed.isEmpty(); i += SETTLE) {
            placed = host.computeOnServer(server -> WildSettlements.nearest(server.overworld(),
                    new BlockPos(forecastTown.x(), 64, forecastTown.z()), TestTown.KIND));
            context.waitTicks(SETTLE);
        }
        if (placed.isEmpty()) {
            throw new AssertionError("镇上区块生成完了，聚落登记里没有原型镇");
        }
        WildSettlement settlement = placed.get();
        for (int i = 0; i < BACKFILL_TIMEOUT && host.computeOnServer(server -> Roads.current().pendingBackfill() > 0); i++) {
            context.waitTick();
        }
        String groundwork = settlement.id();
        int groundWaited = 0;
        while (groundWaited < BACKFILL_TIMEOUT
                && !host.computeOnServer(server -> dev.kizuna.meridian.wildhouses.world.SettlementGroundwork.done(server.overworld(), groundwork))) {
            context.waitTicks(SETTLE);
            groundWaited += SETTLE;
        }
        text.append(String.format(Locale.ROOT, "落地加补铺（主线程生成区块、落镇、补铺）墙钟 %.0f 秒；期间 %s%n",
                (System.nanoTime() - placeBegan) / 1e9, slow(RoadsClientTest.stopRecording())));
        text.append("落地：镇心 ").append(settlement.center().toShortString()).append("，").append(settlement.houses().size())
                .append(" 间空壳屋，城门 ").append(settlement.gates().stream().map(BlockPos::toShortString).toList()).append('\n');

        // 三、找接到城门的路：路头离哪扇城门最近。
        record Reach(Route route, BlockPos gate, boolean gateAtEnd, double gap) { }
        List<Reach> reaches = host.computeOnServer(server -> {
            List<Reach> out = new ArrayList<>();
            for (Route route : Roads.current().routes()) {
                if (route.failed()) {
                    continue;
                }
                List<int[]> points = route.points();
                for (BlockPos gate : settlement.gates()) {
                    for (boolean atEnd : new boolean[] {false, true}) {
                        int[] end = atEnd ? points.getLast() : points.getFirst();
                        double gap = Math.hypot(end[0] - gate.getX(), end[1] - gate.getZ());
                        if (gap <= 6) {
                            out.add(new Reach(route, gate, atEnd, gap));
                        }
                    }
                }
            }
            return out;
        });
        text.append("接到城门的路头 ").append(reaches.size()).append(" 个：");
        reaches.forEach(r -> text.append(r.route().id).append("→").append(r.gate().toShortString())
                .append(String.format(Locale.ROOT, "（差 %.1f 格，%s）", r.gap(), r.route().state())).append("；"));
        text.append('\n');
        if (reaches.isEmpty()) {
            // 地基、台面的数字照样数完落盘，再判没过。
            text.append(foundations(world, settlement));
            text.append(terraces(world, settlement, groundWaited));
            write(report, text.toString());
            throw new AssertionError("没有路接到城门：" + text);
        }
        Reach reach = reaches.stream().min(Comparator.comparingDouble(Reach::gap)).orElseThrow();
        String gateGround = host.computeOnServer(server -> {
            ServerLevel level = server.overworld();
            int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, reach.gate().getX(), reach.gate().getZ());
            return level.getBlockState(new BlockPos(reach.gate().getX(), y - 1, reach.gate().getZ())).getBlock().getName().getString()
                    + "@y" + (y - 1);
        });
        text.append("走的这条：").append(reach.route().id).append("，城门 ").append(reach.gate().toShortString())
                .append("，门口地面 ").append(gateGround).append('\n');

        // 四、地基：逐间查悬空、埋地；台面；残留的树。
        text.append(foundations(world, settlement));
        text.append(terraces(world, settlement, groundWaited));
        text.append(entries(world, settlement));
        // 地基数字先落盘：后面拍照、走查等渲染可能超时。
        write(report, text.toString());
        if (!walk) {
            int cx = settlement.center().getX();
            int cz = settlement.center().getZ();
            int top = host.computeOnServer(server -> server.overworld().getHeight(Heightmap.Types.WORLD_SURFACE, cx, cz));
            host.runCommand("tp @a " + cx + " " + (top + 40) + " " + cz);
            context.waitTicks(SETTLE);
            RoadsClientTest.waitRender(world);
            RoadsClientTest.shoot(context, world, "roads-townground-aerial", new BlockPos(cx, top + 150, cz + 1), new BlockPos(cx, top, cz), 90);
            RoadsClientTest.shoot(context, world, "roads-townground-oblique", new BlockPos(cx - 70, top + 45, cz + 130),
                    new BlockPos(cx, top, cz), 22);
            return text.toString();
        }

        // 五、走：路上 → 城门 → 十字口 → 右手那扇侧门。
        List<double[]> path = path(reach.route().points(), reach.gateAtEnd(), reach.gate(), settlement);
        List<double[]> steps = resample(path, STEP);
        int[] ground = host.computeOnServer(server -> {
            ServerLevel level = server.overworld();
            int[] out = new int[steps.size()];
            for (int i = 0; i < out.length; i++) {
                double[] p = steps.get(i);
                out[i] = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, (int) Math.floor(p[0]), (int) Math.floor(p[1]));
            }
            return out;
        });
        double[] feet = smooth(ground);
        Path frames = Path.of(System.getProperty("meridian.roads.frames", "townwalk-frames"));
        try {
            Files.createDirectories(frames);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        // 先站在十字口等整镇渲完（走的全程都在渲染距离里）。
        int cx = settlement.center().getX();
        int cz = settlement.center().getZ();
        host.runCommand("tp @a " + cx + " " + (settlement.center().getY() + 40) + " " + cz);
        context.waitTicks(SETTLE);
        RoadsClientTest.waitRender(world);
        double[] first = steps.getFirst();
        host.runCommand(String.format(Locale.ROOT, "tp @a %.2f %.2f %.2f", first[0], feet[0], first[1]));
        context.waitTicks(SETTLE);
        RoadsClientTest.waitRender(world);
        for (int i = 0; i < steps.size(); i++) {
            double[] p = steps.get(i);
            double[] ahead = steps.get(Math.min(steps.size() - 1, i + (int) Math.round(LOOK_AHEAD / STEP)));
            double dx = ahead[0] - p[0];
            double dz = ahead[1] - p[1];
            float yaw = dx == 0 && dz == 0 ? 0 : (float) Math.toDegrees(Math.atan2(-dx, dz));
            double y = feet[i];
            Path frame = frames.resolve(String.format(Locale.ROOT, "frame-%05d.png", i));
            context.runOnClient(client -> {
                client.player.snapTo(p[0], y, p[1], yaw, 6);
                ClientFrames.capture(client, frame, WIDTH, HEIGHT);
            });
            context.waitTick();
        }
        text.append(String.format(Locale.ROOT, "走查：%d 帧（%.1f 秒），共 %.0f 格；进城门在第 %d 帧，到十字口在第 %d 帧\n", steps.size(),
                steps.size() / 20.0, steps.size() * STEP, (int) Math.round(APPROACH / STEP),
                (int) Math.round((APPROACH + Math.hypot(reach.gate().getX() - cx, reach.gate().getZ() - cz)) / STEP)));

        // 六、俯视一张。
        int top = host.computeOnServer(server -> server.overworld().getHeight(Heightmap.Types.WORLD_SURFACE, cx, cz));
        RoadsClientTest.shoot(context, world, "roads-townwalk-aerial", new BlockPos(cx, top + 150, cz + 1), new BlockPos(cx, top, cz), 90);
        return text.toString();
    }

    /** 从路上离城门 APPROACH 格处到城门，再到十字口，再到右手边那扇城门内侧。 */
    static List<double[]> path(List<int[]> route, boolean gateAtEnd, BlockPos gate, WildSettlement town) {
        List<int[]> toward = new ArrayList<>(route);
        if (!gateAtEnd) {
            java.util.Collections.reverse(toward);
        }
        // 从城门那头往回量 APPROACH 格。
        List<double[]> back = new ArrayList<>();
        back.add(new double[] {gate.getX() + 0.5, gate.getZ() + 0.5});
        double left = APPROACH;
        for (int i = toward.size() - 1; i > 0 && left > 0; i--) {
            int[] a = toward.get(i);
            int[] b = toward.get(i - 1);
            double length = Math.hypot(b[0] - a[0], b[1] - a[1]);
            if (length >= left) {
                back.add(new double[] {a[0] + (b[0] - a[0]) * left / length + 0.5, a[1] + (b[1] - a[1]) * left / length + 0.5});
                left = 0;
            } else {
                back.add(new double[] {b[0] + 0.5, b[1] + 0.5});
                left -= length;
            }
        }
        java.util.Collections.reverse(back);
        List<double[]> path = new ArrayList<>(back);
        double cx = town.center().getX() + 0.5;
        double cz = town.center().getZ() + 0.5;
        path.add(new double[] {cx, cz});
        // 进城方向（城门 → 镇心）右手边：向量 (dx, dz) 顺时针转 90° 是 (-dz, dx)（x 东 z 南）。
        double inX = cx - (gate.getX() + 0.5);
        double inZ = cz - (gate.getZ() + 0.5);
        BlockPos side = town.gates().stream()
                .max(Comparator.comparingDouble(g -> (g.getX() + 0.5 - cx) * -inZ + (g.getZ() + 0.5 - cz) * inX)).orElseThrow();
        // 停在侧门里面 6 格（镇界内），不出城。
        double sx = side.getX() + 0.5 - cx;
        double sz = side.getZ() + 0.5 - cz;
        double length = Math.hypot(sx, sz);
        path.add(new double[] {cx + sx * (length - 10) / length, cz + sz * (length - 10) / length});
        return path;
    }

    static List<double[]> resample(List<double[]> path, double step) {
        List<double[]> out = new ArrayList<>();
        double carry = 0;
        for (int i = 0; i + 1 < path.size(); i++) {
            double[] a = path.get(i);
            double[] b = path.get(i + 1);
            double length = Math.hypot(b[0] - a[0], b[1] - a[1]);
            double at = carry;
            while (at < length) {
                out.add(new double[] {a[0] + (b[0] - a[0]) * at / length, a[1] + (b[1] - a[1]) * at / length});
                at += step;
            }
            carry = at - length;
        }
        out.add(path.getLast());
        return out;
    }

    /** 脚下高度：前后 SMOOTH 帧平均，不低于实地（不钻地）。 */
    static double[] smooth(int[] ground) {
        double[] out = new double[ground.length];
        for (int i = 0; i < ground.length; i++) {
            int from = Math.max(0, i - SMOOTH);
            int to = Math.min(ground.length - 1, i + SMOOTH);
            double sum = 0;
            for (int j = from; j <= to; j++) {
                sum += ground[j];
            }
            out[i] = Math.max(ground[i], sum / (to - from + 1));
        }
        return out;
    }

    /**
     * 等镇所在区域和四周一圈（3×3 块）都规划好（orch 12-16：只等镇周 9 块，不等江湖官道）。报刻耗时和规划用时。
     */
    static String waitTown(ClientGameTestContext context, TestSingleplayerContext world, Settlement town) {
        var host = world.getServer();
        int rx = Forecast.regionOf(town.x());
        int rz = Forecast.regionOf(town.z());
        RoadsClientTest.startRecording();
        long began = System.nanoTime();
        int waited = 0;
        context.waitTicks(SETTLE);
        while (waited < TOWN_PLAN_TIMEOUT && host.computeOnServer(server -> {
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (!RoadData.region(server.overworld(), rx + dx, rz + dz).planned()) {
                        return true;
                    }
                }
            }
            return false;
        })) {
            context.waitTicks(10);
            waited += 10;
        }
        List<Long> ticks = RoadsClientTest.stopRecording();
        RoadStats stats = host.computeOnServer(server -> Roads.current().stats);
        int routes = host.computeOnServer(server -> Roads.current().routes().size());
        return String.format(Locale.ROOT, "镇周 9 块（区域 %d,%d 四周）规划：等了 %d 刻%s，墙钟 %.0f 秒；全部已规划 %d 块、%d 条路，后台共 %d ms；期间 %s%n",
                rx, rz, waited + SETTLE, waited >= TOWN_PLAN_TIMEOUT ? "（超时）" : "", (System.nanoTime() - began) / 1e9,
                stats.regionsPlanned.get(), routes, stats.planNanos.get() / 1_000_000, RoadsClientTest.summary(ticks));
    }

    static final int TOWN_PLAN_TIMEOUT = 20 * 60 * 30;

    /**
     * 台面：每级几间屋；镇外一圈（{@link dev.kizuna.meridian.roads.town.TownTerrace#RING} 格）里相邻两列地面一步高过 1 格的陡坎数；
     * 镇里和外圈残留的原木、天然树叶格数（WH 整片清树做完以后）。
     */
    static String terraces(TestSingleplayerContext world, WildSettlement town, int groundWaited) {
        return world.getServer().computeOnServer(server -> {
            ServerLevel level = server.overworld();
            java.util.Map<Integer, Integer> perLevel = new java.util.TreeMap<>();
            town.houses().forEach(house -> perLevel.merge(house.bounds().minY(), 1, Integer::sum));
            var b = town.bounds();
            int ring = dev.kizuna.meridian.roads.town.TownTerrace.RING;
            int cliffs = 0;
            int worst = 0;
            int walls = 0;
            int tallest = 0;
            int wallTallest = 0;
            int groundSteps = 0;
            List<String> steepGround = new ArrayList<>();
            int mid = b.minX() + b.getXSpan() / 2;
            int midZ = b.minZ() + b.getZSpan() / 2;
            int streetHalf = dev.kizuna.meridian.roads.town.TownLayout.STREET / 2;
            int streetSteps = 0;
            int streetTallest = 0;
            int logs = 0;
            int lava = 0;
            int leaves = 0;
            BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
            for (int x = b.minX() - ring; x <= b.maxX() + ring; x++) {
                for (int z = b.minZ() - ring; z <= b.maxZ() + ring; z++) {
                    int h = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
                    boolean inside = x >= b.minX() && x <= b.maxX() && z >= b.minZ() && z <= b.maxZ();
                    if (!inside) {
                        int hx = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x + 1, z);
                        int hz = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z + 1);
                        int step = Math.max(Math.abs(h - hx), Math.abs(h - hz));
                        if (step > 1) {
                            cliffs++;
                            worst = Math.max(worst, step);
                        }
                    } else if (x < b.maxX() && z < b.maxZ()) {
                        // 镇里台与台之间的台坎（orch 12-17 ②：每级不过 TownTerrace.STEP 格）。
                        int hx = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x + 1, z);
                        int hz = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z + 1);
                        // 两个方向各算一处；一边在屋里（地基包围盒内）的算屋墙，不算地面台坎（orch 12-18 ①）。
                        for (int[] next : new int[][] {{x + 1, z, hx}, {x, z + 1, hz}}) {
                            int step = Math.abs(h - next[2]);
                            // 十字大街：同一条街上相邻两格（横着、顺着都算）一步高过 1 格就走不顺（12-19 种子 17 被逐屋接坡抹歪过）。
                            if (step > 1 && (Math.abs(x - mid) <= streetHalf && Math.abs(next[0] - mid) <= streetHalf
                                    || Math.abs(z - midZ) <= streetHalf && Math.abs(next[1] - midZ) <= streetHalf)) {
                                streetSteps++;
                                streetTallest = Math.max(streetTallest, step);
                            }
                            if (step <= dev.kizuna.meridian.roads.town.TownTerrace.STEP) {
                                continue;
                            }
                            if (inHouse(town, x, z) || inHouse(town, next[0], next[1])) {
                                walls++;
                                wallTallest = Math.max(wallTallest, step);
                            } else {
                                tallest = Math.max(tallest, step);
                                if (steepGround.size() < 60) {
                                    steepGround.add(String.format(Locale.ROOT, "%d,%d→%d,%d（%d→%d）", x, z, next[0], next[1], h, next[2]));
                                }
                                groundSteps++;
                            }
                        }
                    }
                    if (level.getFluidState(pos.set(x, h - 1, z)).is(net.minecraft.tags.FluidTags.LAVA)) {
                        lava++;
                    }
                    int top = level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z);
                    for (int y = h; y < top; y++) {
                        BlockState state = level.getBlockState(pos.set(x, y, z));
                        if (state.is(net.minecraft.tags.BlockTags.LOGS)) {
                            logs++;
                        } else if (state.is(net.minecraft.tags.BlockTags.LEAVES)
                                && !state.getValue(net.minecraft.world.level.block.LeavesBlock.PERSISTENT)) {
                            leaves++;
                        }
                    }
                }
            }
            return String.format(Locale.ROOT, "台面：%d 级 %s（地面高=间数）；镇里地面一步高过 %d 格的 %d 处（最高一步 %d 格）%s；"
                            + "挨着屋的（屋墙、屋基，不计）%d 处（最高 %d 格）；十字大街上一步高过 1 格的 %d 处（最高 %d 格）；"
                            + "镇外 %d 格接坡里一步高过 1 格的 %d 处（最陡一步 %d 格）；"
                            + "地面上露着的岩浆 %d 格；WH 整片清树%s，镇里和外圈残留原木 %d 格、天然树叶 %d 格%n",
                    perLevel.size(), perLevel, dev.kizuna.meridian.roads.town.TownTerrace.STEP, groundSteps, tallest,
                    steepGround.isEmpty() ? "" : "：" + String.join("；", steepGround), walls, wallTallest,
                    streetSteps, streetTallest, ring, cliffs, worst, lava,
                    groundWaited >= BACKFILL_TIMEOUT ? "等超时了" : "做完了（等了 " + groundWaited + " 刻）", logs, leaves);
        });
    }

    /**
     * 每间空壳屋：圆石地基轮廓下一格是空气或液体算悬空格；轮廓上一格、屋里地面上一格是实心方块算埋地格
     * （空壳里只有轮廓和被扔掉的结构方块，地面上一层本该全空）。另记屋里地面比地基最高高出几格。
     */
    static String foundations(TestSingleplayerContext world, WildSettlement town) {
        return world.getServer().computeOnServer(server -> {
            ServerLevel level = server.overworld();
            int floating = 0;
            int buried = 0;
            int ringCells = 0;
            int floorCells = 0;
            List<String> worst = new ArrayList<>();
            record Bad(String line, int weight) { }
            List<Bad> bad = new ArrayList<>();
            for (WildHouse house : town.houses()) {
                var box = house.bounds();
                int y = box.minY();
                int hangs = 0;
                int sunk = 0;
                int cells = 0;
                int rise = 0;
                for (int x = box.minX(); x <= box.maxX(); x++) {
                    for (int z = box.minZ(); z <= box.maxZ(); z++) {
                        BlockPos at = new BlockPos(x, y, z);
                        boolean ring = level.getBlockState(at).is(Blocks.COBBLESTONE);
                        cells++;
                        if (ring) {
                            BlockState below = level.getBlockState(at.below());
                            if (below.isAir() || !below.getFluidState().isEmpty()) {
                                hangs++;
                            }
                        }
                        BlockState above = level.getBlockState(at.above());
                        if (!above.isAir() && above.isSolidRender()) {
                            sunk++;
                        }
                        int surface = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
                        rise = Math.max(rise, surface - y);
                    }
                }
                floorCells += cells;
                ringCells += 2 * (box.getXSpan() + box.getZSpan()) - 4;
                floating += hangs;
                buried += sunk;
                if (hangs > 0 || sunk > 0) {
                    bad.add(new Bad(String.format(Locale.ROOT, "%s（%dx%d，悬空 %d 格、埋地 %d 格、地形最高高出地基 %d 格）", house.id(),
                            box.getXSpan(), box.getZSpan(), hangs, sunk, rise), hangs + sunk));
                }
            }
            bad.sort(Comparator.comparingInt(Bad::weight).reversed());
            bad.forEach(b -> worst.add(b.line()));
            long hanging = bad.stream().filter(b -> b.line().contains("悬空 0 格") == false).count();
            return String.format(Locale.ROOT,
                    "地基：%d 间，轮廓格约 %d、占地格 %d；悬空格 %d（%d 间有）、埋地格 %d；有问题的 %d 间，逐间（重的在前）：\n  %s\n",
                    town.houses().size(), ringCells, floorCells, floating, hanging, buried, bad.size(),
                    worst.isEmpty() ? "无" : String.join("\n  ", worst));
        });
    }

    /** 走近对照：离镇心多远起步（正北，沿经线走到北城门）。 */
    static final int APPROACH_FROM = 900;
    /** 走近对照：起步前在起点停多少刻（不计），到城门后站多少刻（计）。 */
    static final int APPROACH_SETTLE = 600;
    static final int APPROACH_HOLD = 20 * 120;
    /** 走近对照的飞行高度（旁观模式，只为让服务端按玩家位置载区块）。 */
    static final int APPROACH_Y = 120;

    /**
     * 开路、不开路对照（{@code -Proads.round=townapproach}，不开路那一轮再加 {@code meridian.roads.disabled=true}）：
     * 新世界里推算出原型镇，从镇心正北 {@link #APPROACH_FROM} 格起步，按疾跑速度每刻挪一步、服务端 tp，
     * 沿经线走到镇心（穿过北城门），再在镇心站 {@link #APPROACH_HOLD} 刻。两段分开记每刻服务端耗时。
     * 两轮同种子、同路线、同刻数，只差开不开路；起步前的推算和停留不计。
     */
    static String approach(ClientGameTestContext context, TestSingleplayerContext world, long seed, boolean disabled) {
        var host = world.getServer();
        StringBuilder text = new StringBuilder("走近对照，种子 ").append(seed).append(disabled ? "，不开路\n" : "，开路\n");
        CompletableFuture<Optional<Settlement>> forecast = host.computeOnServer(server -> {
            ServerLevel level = server.overworld();
            return CompletableFuture.supplyAsync(() -> Forecast.region(RoadsGameTest.overworld(level, seed), TestTown.SITE_REGION,
                    TestTown.SITE_REGION).stream().filter(s -> s.kind() == Settlement.Kind.TOWN).findFirst());
        });
        int waited = 0;
        while (!forecast.isDone() && waited < 20 * 60 * 20) {
            context.waitTicks(SETTLE);
            waited += SETTLE;
        }
        Optional<Settlement> town = forecast.isDone() ? forecast.join() : Optional.empty();
        if (town.isEmpty()) {
            throw new AssertionError("推算不出原型镇（等了 " + waited + " 刻）");
        }
        int cx = town.get().x();
        int cz = town.get().z();
        int startZ = cz - APPROACH_FROM;
        text.append(String.format(Locale.ROOT, "路线：%d,%d → %d,%d（正南 %d 格，每刻 %.2f 格，%d 刻），到了站 %d 刻%n", cx, startZ, cx, cz,
                APPROACH_FROM, STEP, (int) Math.ceil(APPROACH_FROM / STEP), (int) Math.ceil(APPROACH_FROM / STEP), APPROACH_HOLD));
        host.runCommand(String.format(Locale.ROOT, "tp @a %d.5 %d %d.5 180 20", cx, APPROACH_Y, startZ));
        context.waitTicks(APPROACH_SETTLE);
        long began = System.nanoTime();
        RoadsClientTest.startRecording();
        int steps = (int) Math.ceil(APPROACH_FROM / STEP);
        for (int i = 1; i <= steps; i++) {
            double z = Math.min(cz + 0.5, startZ + 0.5 + i * STEP);
            host.runCommand(String.format(Locale.ROOT, "tp @a %d.5 %d %.2f 180 20", cx, APPROACH_Y, z));
            context.waitTick();
        }
        List<Long> walk = RoadsClientTest.stopRecording();
        double walkWall = (System.nanoTime() - began) / 1e9;
        began = System.nanoTime();
        RoadsClientTest.startRecording();
        context.waitTicks(APPROACH_HOLD);
        List<Long> hold = RoadsClientTest.stopRecording();
        double holdWall = (System.nanoTime() - began) / 1e9;
        List<Long> both = new ArrayList<>(walk);
        both.addAll(hold);
        text.append(String.format(Locale.ROOT, "走近（%d 刻，墙钟 %.0f 秒）：%s%n", walk.size(), walkWall, slow(walk)));
        text.append(String.format(Locale.ROOT, "到镇心站着（%d 刻，墙钟 %.0f 秒）：%s%n", hold.size(), holdWall, slow(hold)));
        text.append(String.format(Locale.ROOT, "两段合计（%d 刻）：%s%n", both.size(), slow(both)));
        if (!disabled) {
            String after = host.computeOnServer(server -> {
                Roads roads = Roads.current();
                long near = roads.routes().stream().filter(r -> !r.failed() && r.points().stream()
                        .anyMatch(p -> Math.abs(p[0] - cx) < 300 && Math.abs(p[1] - cz) < 300)).count();
                return String.format(Locale.ROOT, "站完时：规划还剩 %d 件、待补铺 %d 块、镇心 300 格内的路 %d 条%n", roads.runningJobs(),
                        roads.pendingBackfill(), near);
            });
            text.append(after);
        }
        return text.toString();
    }

    /** 刻耗时摘要再加超过 50 ms 的刻数和最长连续超时刻数。 */
    static String slow(List<Long> ticks) {
        int over = 0;
        int run = 0;
        int longest = 0;
        for (long t : ticks) {
            if (t > 50_000_000L) {
                over++;
                longest = Math.max(longest, ++run);
            } else {
                run = 0;
            }
        }
        return RoadsClientTest.summary(ticks) + "，超 50 ms 的 " + over + " 刻（最长连着 " + longest + " 刻）";
    }

    static boolean inHouse(WildSettlement town, int x, int z) {
        for (WildHouse house : town.houses()) {
            var box = house.bounds();
            if (x >= box.minX() && x <= box.maxX() && z >= box.minZ() && z <= box.maxZ()) {
                return true;
            }
        }
        return false;
    }

    /** 进镇的路从城门往外量多远。 */
    static final int ENTRY_OUT = dev.kizuna.meridian.roads.town.TownTerrace.RING + 24;
    /** 引道走到头再往外量几格自然地面。 */
    static final int LEAD_LOOK = 8;
    /** 城门往镇里量多远（看门口接缝）。 */
    static final int ENTRY_IN = 10;

    /**
     * 进镇的路（orch 12-18 ②③）：每扇城门，接上的每条路从镇里 {@link #ENTRY_IN} 格经城门往外走 {@link #ENTRY_OUT} 格，
     * 逐格量脚下高（下半砖、台阶算半格），一步高过 1 格的算走不上；每扇城门的引道另走一遍。
     * 引道走到水边就算到头（orch 12-20：门外是海不填、不搭桥），「引道末端邻水」单列，不计进走不上。
     * 另把城门前后各 12 格的路面方块按段列出来，看材质接不接得上。
     */
    static String entries(TestSingleplayerContext world, WildSettlement town) {
        return world.getServer().computeOnServer(server -> {
            ServerLevel level = server.overworld();
            StringBuilder out = new StringBuilder("进镇的路（每步高过 1 格算走不上；下半砖、台阶算半格）：\n");
            double cx = town.center().getX() + 0.5;
            double cz = town.center().getZ() + 0.5;
            for (BlockPos gate : town.gates()) {
                double gx = gate.getX() + 0.5;
                double gz = gate.getZ() + 0.5;
                double inX = cx - gx;
                double inZ = cz - gz;
                double length = Math.hypot(inX, inZ);
                double[] inside = {gx + inX / length * ENTRY_IN, gz + inZ / length * ENTRY_IN};
                List<List<double[]>> ways = new ArrayList<>();
                List<String> names = new ArrayList<>();
                for (Route route : Roads.current().routes()) {
                    if (route.failed()) {
                        continue;
                    }
                    List<int[]> points = new ArrayList<>(route.points());
                    if (Math.hypot(points.getLast()[0] - gate.getX(), points.getLast()[1] - gate.getZ()) <= 6) {
                        java.util.Collections.reverse(points);
                    } else if (Math.hypot(points.getFirst()[0] - gate.getX(), points.getFirst()[1] - gate.getZ()) > 6) {
                        continue;
                    }
                    List<double[]> way = new ArrayList<>();
                    way.add(inside);
                    way.add(new double[] {gx, gz});
                    double left = ENTRY_OUT;
                    double[] last = {gx, gz};
                    for (int[] p : points) {
                        double[] next = {p[0] + 0.5, p[1] + 0.5};
                        double d = Math.hypot(next[0] - last[0], next[1] - last[1]);
                        if (d >= left) {
                            way.add(new double[] {last[0] + (next[0] - last[0]) * left / d, last[1] + (next[1] - last[1]) * left / d});
                            break;
                        }
                        way.add(next);
                        left -= d;
                        last = next;
                    }
                    ways.add(way);
                    names.add("路 " + route.id() + "（" + route.kind + "）");
                }
                boolean road = !ways.isEmpty();
                // 引道（orch 12-19）：每扇城门都量，走到头再往外走 LEAD_LOOK 格自然地面。
                var leads = TestTown.LEADS.getOrDefault(town.id(), List.of());
                int index = town.gates().indexOf(gate);
                if (index < leads.size()) {
                    List<double[]> way = new ArrayList<>(List.of(inside, new double[] {gx, gz}));
                    leads.get(index).forEach(cell -> way.add(new double[] {cell.getX() + 0.5, cell.getZ() + 0.5}));
                    double[] end = way.getLast();
                    double outX = Math.abs(inX) > Math.abs(inZ) ? -Math.signum(inX) : 0;
                    double outZ = outX == 0 ? -Math.signum(inZ) : 0;
                    way.add(new double[] {end[0] + outX * LEAD_LOOK, end[1] + outZ * LEAD_LOOK});
                    ways.add(way);
                    names.add((road ? "引道（另有路接）" : "引道（没路接）") + leads.get(index).size() + " 格");
                } else {
                    ways.add(List.of(inside, new double[] {gx, gz}, new double[] {gx - inX / length * ENTRY_OUT, gz - inZ / length * ENTRY_OUT}));
                    names.add("没有引道，顺出城方向直走");
                }
                for (int w = 0; w < ways.size(); w++) {
                    out.append("  城门 ").append(gate.toShortString()).append("，").append(names.get(w)).append("：")
                            .append(walkCells(level, ways.get(w), gate, names.get(w).startsWith("引道"))).append('\n');
                }
            }
            return out.toString();
        });
    }

    /** lead 为真时走到水边就停，水边坐标单列。沿折线逐格（去重）量脚下高：报走不上的步数、最高一步、前几处坐标，城门前后的路面方块分段。 */
    static String walkCells(ServerLevel level, List<double[]> way, BlockPos gate, boolean lead) {
        List<int[]> cells = new ArrayList<>();
        for (double[] p : resample(way, 0.25)) {
            int x = (int) Math.floor(p[0]);
            int z = (int) Math.floor(p[1]);
            if (cells.isEmpty() || cells.getLast()[0] != x || cells.getLast()[1] != z) {
                cells.add(new int[] {x, z});
            }
        }
        int bad = 0;
        double steepest = 0;
        List<String> where = new ArrayList<>();
        StringBuilder blocks = new StringBuilder();
        String run = null;
        int runCount = 0;
        double prev = Double.NaN;
        String shore = "";
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int[] c : cells) {
            int y = Paver.ground(level, c[0], c[1]);
            BlockState top = level.getBlockState(pos.set(c[0], y + 1, c[1]));
            BlockState state = level.getBlockState(pos.set(c[0], y, c[1]));
            if (lead && !top.getFluidState().isEmpty()) {
                shore = String.format(Locale.ROOT, "；引道末端邻水，水从 %d,%d 起", c[0], c[1]);
                break;
            }
            double feet = y + 1;
            String name = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
            if (top.getBlock() instanceof net.minecraft.world.level.block.SlabBlock
                    || top.getBlock() instanceof net.minecraft.world.level.block.StairBlock) {
                feet += 0.5;
                name += "+" + net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(top.getBlock()).getPath();
            }
            if (!Double.isNaN(prev)) {
                double step = Math.abs(feet - prev);
                steepest = Math.max(steepest, step);
                if (step > 1) {
                    bad++;
                    if (where.size() < 12) {
                        where.add(String.format(Locale.ROOT, "%d,%d（%.1f→%.1f）", c[0], c[1], prev, feet));
                    }
                }
            }
            prev = feet;
            if (Math.abs(c[0] - gate.getX()) <= 12 && Math.abs(c[1] - gate.getZ()) <= 12) {
                String key = name + "@" + (int) Math.floor(feet * 2) / 2.0;
                if (key.equals(run)) {
                    runCount++;
                } else {
                    if (run != null) {
                        blocks.append(run).append('×').append(runCount).append(' ');
                    }
                    run = key;
                    runCount = 1;
                }
            }
        }
        if (run != null) {
            blocks.append(run).append('×').append(runCount);
        }
        return String.format(Locale.ROOT, "%d 格，走不上的 %d 步（最高一步 %.1f 格）%s%s；城门前后路面（镇里→镇外）：%s", cells.size(), bad, steepest,
                where.isEmpty() ? "" : "：" + String.join("；", where), shore, blocks);
    }

    static void write(String name, String text) {
        try {
            Files.writeString(Path.of(name), text);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }
}
