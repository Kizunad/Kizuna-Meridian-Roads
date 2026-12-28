package dev.kizuna.meridian.roads.world;

import dev.kizuna.meridian.roads.plan.Bridge;
import dev.kizuna.meridian.roads.plan.BridgePlanner;
import dev.kizuna.meridian.roads.plan.BridgeStyle;
import dev.kizuna.meridian.roads.plan.Network;
import dev.kizuna.meridian.roads.plan.Raster;
import dev.kizuna.meridian.roads.plan.Rect;
import dev.kizuna.meridian.roads.plan.RoadKind;
import dev.kizuna.meridian.roads.plan.Router;
import dev.kizuna.meridian.roads.plan.Smoother;
import dev.kizuna.meridian.story.api.JianghuSites;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructureSet;

/**
 * 规划（后台线程，只问生成器）：一块区域里的聚落连成路网，逐条寻路，算出折线、过水段和半道路亭。
 *
 * <p>连法：
 * <ul>
 *   <li>官道：驿站之间按相对邻域图连，相距超过 {@link #MAX_LINK} 格不直接连；路从驿站两头的官道口接出去。</li>
 *   <li>小路：每个村（原版村庄、柴家村）接到最近的另一个村、驿站或官道（{@link #MAX_LINK} 格内）；接官道时碰到官道就停。</li>
 *   <li>江湖据点：照剧情仓定下的连线，起点村到灰栈是官道主干，其余是小路，路过连线上的路亭。</li>
 * </ul>
 * 同一条路不论哪块区域来算，都按编号里的先后从同一头算起，结果一样，所以收下时按编号去重即可。
 */
final class Planner {
    /** 两点相距超过这么多格不直接连。 */
    static final int MAX_LINK = 1500;
    /** 路长过这么多才在半道放路亭。 */
    static final int PAVILION_LENGTH = 600;
    /** 路亭沿路前后挪的范围（格）。 */
    private static final int PAVILION_SHIFT = 150;
    private static final int PAVILION_FLAT = 3;
    /** 官道折线上每隔几个点取一个，当小路接官道的目标。 */
    private static final int TRUNK_TARGET_STEP = 4;
    /** 接官道时，官道上离选中点这么近的点都算目标（碰到哪儿停哪儿）。 */
    private static final int TRUNK_CATCH = 96;
    /** 据点门口在占地外几格。 */
    private static final int DOOR_GAP = 3;
    /** 寻路超限时重找一遍用的贪心系数：路的代价至多是最优的这么多倍。 */
    static final double RETRY_GREED = 3.0;
    /** 格点折线压了房子时依次换的找法：逐格查，再多隔 1 格、2 格。 */
    private static final List<Router.Options> STRICTER = List.of(Router.Options.DEFAULT.withDense(),
            Router.Options.DEFAULT.withDense().withMargin(1), Router.Options.DEFAULT.withDense().withMargin(2));
    /** 一个村最多试几处去处。 */
    private static final int MAX_TARGETS = 5;
    /** 小路绕着路亭走：贴着路亭长边外几格。 */
    private static final int PAVILION_GAP = 3;
    static final String TRUNK_NAME = "官道";

    /** 一次规划的结果：每条路和它归哪块区域存档（江湖那份为空）。 */
    record Planned(Optional<long[]> owner, Route route) { }

    record Result(long region, List<Planned> routes, long nanos) { }

    private final Forecast.Sources sources;
    private final RoadStats stats;
    /** 障碍分桶的边长（格）。 */
    private static final int BUCKET = 64;
    /** 聚落的建筑最远伸出起点区块所在区域多少格（原版村庄拼装半径 80 格以内，柴家村、驿站更小）。 */
    static final int SPILL = 128;
    /** 桶里收进离桶这么近的建筑（比寻路让出的余地宽）。 */
    private static final int BUCKET_MARGIN = 8;

    private final Map<Long, CompletableFuture<List<Settlement>>> villageForecasts = new ConcurrentHashMap<>();
    private final Map<Long, CompletableFuture<List<Settlement>>> postForecasts = new ConcurrentHashMap<>();
    /** 路要整片绕开的结构集，和按区域推算出的占地。 */
    private final List<Holder<StructureSet>> avoid;
    private final Map<Long, List<Rect>> avoided = new ConcurrentHashMap<>();
    /** 问过的地形列，各条路共用。 */
    private final GeneratorTerrain.Cache terrain;
    /** 按 {@link #BUCKET} 格分桶的建筑：寻路走到哪个桶才推算那一带的聚落（只推算路真正经过的区域）。 */
    private final Map<Long, List<Rect>> buckets = new ConcurrentHashMap<>();
    private final Map<String, Route> memo = new ConcurrentHashMap<>();

    Planner(Forecast.Sources sources, RoadStats stats) {
        this(sources, stats, new GeneratorTerrain.Cache(), Forecast.avoidSets(sources));
    }

    private Planner(Forecast.Sources sources, RoadStats stats, GeneratorTerrain.Cache terrain, List<Holder<StructureSet>> avoid) {
        this.sources = sources;
        this.stats = stats;
        this.terrain = terrain;
        this.avoid = avoid;
    }

    /**
     * 一个新规划器（路线从头算），共用这个的推算结果和地形列（推算是原版的结构判定、地形是噪声，本身都确定，
     * 谁先算都一样）。测试查重算稳定用：查的是寻路和连法。
     */
    Planner sharingForecasts(RoadStats otherStats) {
        return sharingForecasts(otherStats, avoid);
    }

    /** 同上，换一份要绕开的结构集（测试里比绕和不绕）。 */
    Planner sharingForecasts(RoadStats otherStats, List<Holder<StructureSet>> otherAvoid) {
        Planner other = new Planner(sources, otherStats, terrain, otherAvoid);
        other.villageForecasts.putAll(villageForecasts);
        other.postForecasts.putAll(postForecasts);
        return other;
    }

    /** 一块区域里推算出的村（原版村庄、柴家村），缓存在内存里，不存档。 */
    List<Settlement> villages(int regionX, int regionZ) {
        return forecast(villageForecasts, regionX, regionZ, Forecast.VILLAGE_SETS, "村");
    }

    /** 一块区域里推算出的驿站。 */
    List<Settlement> posts(int regionX, int regionZ) {
        return forecast(postForecasts, regionX, regionZ, Forecast.hubSets(), "驿站");
    }

    /** 一块区域里推算出的全部聚落。 */
    List<Settlement> forecast(int regionX, int regionZ) {
        List<Settlement> all = new ArrayList<>(villages(regionX, regionZ));
        all.addAll(posts(regionX, regionZ));
        return all;
    }

    private List<Settlement> forecast(Map<Long, CompletableFuture<List<Settlement>>> cache, int regionX, int regionZ,
                                      List<net.minecraft.resources.ResourceKey<net.minecraft.world.level.levelgen.structure.StructureSet>> sets,
                                      String what) {
        return forecastLater(cache, regionX, regionZ, sets, what, Runnable::run).join();
    }

    /**
     * 推算一块区域，在 executor 上跑；同一块区域只推算一次，别的线程同时要的等同一份结果。
     * 缓存里放的是还没完成的结果，推算本身不在 computeIfAbsent 里做（不占着 map 的锁）。
     */
    private CompletableFuture<List<Settlement>> forecastLater(Map<Long, CompletableFuture<List<Settlement>>> cache,
                                                              int regionX, int regionZ,
                                                              List<net.minecraft.resources.ResourceKey<net.minecraft.world.level.levelgen.structure.StructureSet>> sets,
                                                              String what, Executor executor) {
        CompletableFuture<List<Settlement>> mine = new CompletableFuture<>();
        CompletableFuture<List<Settlement>> known = cache.putIfAbsent(Forecast.region(regionX, regionZ), mine);
        if (known != null) {
            return known;
        }
        executor.execute(() -> {
            try {
                long started = System.nanoTime();
                List<Settlement> found = List.copyOf(Forecast.region(sources, regionX, regionZ, sets));
                long nanos = System.nanoTime() - started;
                stats.forecastNanos.addAndGet(nanos);
                Roads.LOGGER.info("铺路推算：区域 {},{} {} {} 处，{} ms（{}）", regionX, regionZ, what, found.size(),
                        nanos / 1_000_000, Thread.currentThread().getName());
                mine.complete(found);
            } catch (Throwable error) {
                cache.remove(Forecast.region(regionX, regionZ), mine);
                mine.completeExceptionally(error);
            }
        });
        return mine;
    }

    /** 推算并行的线程数：留一个核给服务器主线程，最多 4 个。 */
    private static final int FORECAST_THREADS = Math.clamp(Runtime.getRuntime().availableProcessors() - 1, 1, 4);

    /**
     * 几条路同时寻（寻路线程数同推算），按给的顺序收结果。地形缓存、建筑桶、推算缓存、memo 都是并发安全的；
     * 寻路里要推算新区域时在本线程里就地算（见 {@link #forecast(int, int)}），不排到这个池子里，不会互相等死。
     */
    private static List<Route> parallel(List<Supplier<Route>> jobs) {
        if (jobs.size() <= 1) {
            return jobs.stream().map(Supplier::get).toList();
        }
        ExecutorService workers = Executors.newFixedThreadPool(Math.min(FORECAST_THREADS, jobs.size()), runnable -> {
            Thread thread = new Thread(runnable, "Meridian Roads 寻路");
            thread.setDaemon(true);
            thread.setPriority(Thread.MIN_PRIORITY);
            return thread;
        });
        try {
            List<CompletableFuture<Route>> futures = jobs.stream()
                    .map(job -> CompletableFuture.supplyAsync(job, workers))
                    .toList();
            return futures.stream().map(CompletableFuture::join).toList();
        } finally {
            workers.shutdownNow();
        }
    }

    /** 区域四周 reach 圈的村，加 postReach 圈的驿站，按编号排好。 */
    private List<Settlement> around(int regionX, int regionZ, int reach, int postReach) {
        prefetch(regionX, regionZ, reach, postReach);
        List<Settlement> all = new ArrayList<>();
        int widest = Math.max(reach, postReach);
        for (int dx = -widest; dx <= widest; dx++) {
            for (int dz = -widest; dz <= widest; dz++) {
                if (Math.abs(dx) <= reach && Math.abs(dz) <= reach) {
                    all.addAll(villages(regionX + dx, regionZ + dz));
                }
                if (Math.abs(dx) <= postReach && Math.abs(dz) <= postReach) {
                    all.addAll(posts(regionX + dx, regionZ + dz));
                }
            }
        }
        all.sort(Comparator.comparing(Settlement::id));
        return all;
    }

    /**
     * 把要的各块区域分到几个低优先级线程上同时推算（各块互不相干，原版结构拼装本来就在多个生成线程上跑），
     * 等全部推算完。推算过的直接用缓存。
     */
    private void prefetch(int regionX, int regionZ, int reach, int postReach) {
        int widest = Math.max(reach, postReach);
        List<CompletableFuture<List<Settlement>>> jobs = new ArrayList<>();
        ExecutorService workers = Executors.newFixedThreadPool(FORECAST_THREADS, runnable -> {
            Thread thread = new Thread(runnable, "Meridian Roads 推算");
            thread.setDaemon(true);
            thread.setPriority(Thread.MIN_PRIORITY);
            return thread;
        });
        try {
            // 村比驿站贵得多，先排村。
            for (int dx = -reach; dx <= reach; dx++) {
                for (int dz = -reach; dz <= reach; dz++) {
                    jobs.add(forecastLater(villageForecasts, regionX + dx, regionZ + dz, Forecast.VILLAGE_SETS, "村", workers));
                }
            }
            for (int dx = -postReach; dx <= postReach; dx++) {
                for (int dz = -postReach; dz <= postReach; dz++) {
                    jobs.add(forecastLater(postForecasts, regionX + dx, regionZ + dz, Forecast.hubSets(), "驿站", workers));
                }
            }
            CompletableFuture.allOf(jobs.toArray(CompletableFuture[]::new)).join();
        } finally {
            workers.shutdownNow();
        }
    }

    /** 规划一块区域时看得到的聚落：四邻的村（村只接 1500 格内的），两圈内的驿站（官道的相对邻域图要看全见证点）。 */
    List<Settlement> near(int regionX, int regionZ) {
        return around(regionX, regionZ, 1, 2);
    }

    /** 一块区域里路要绕开的占地；寻路走到那一带才推算，不存档。 */
    List<Rect> avoided(int regionX, int regionZ) {
        if (avoid.isEmpty()) {
            return List.of();
        }
        long key = Forecast.region(regionX, regionZ);
        List<Rect> known = avoided.get(key);
        if (known != null) {
            return known;
        }
        // 推算在 map 的锁外面做；两个线程撞上了各算一遍，结果一样，留先到的。
        long started = System.nanoTime();
        List<Rect> found = List.copyOf(Forecast.avoided(sources, regionX, regionZ, avoid));
        List<Rect> first = avoided.putIfAbsent(key, found);
        if (first != null) {
            return first;
        }
        long nanos = System.nanoTime() - started;
        stats.forecastNanos.addAndGet(nanos);
        if (!found.isEmpty()) {
            Roads.LOGGER.info("铺路推算：区域 {},{} 要绕开的占地 {} 处 {}，{} ms", regionX, regionZ, found.size(), found, nanos / 1_000_000);
        }
        return found;
    }

    /** 可能挡住 (x, z) 的建筑和要绕开的占地：所在桶里的；第一次问到这个桶才推算它附近的区域。 */
    List<Rect> buildingsNear(int x, int z) {
        long key = Forecast.region(Math.floorDiv(x, BUCKET), Math.floorDiv(z, BUCKET));
        return buckets.computeIfAbsent(key, unused -> {
            int bx = Math.floorDiv(x, BUCKET) * BUCKET;
            int bz = Math.floorDiv(z, BUCKET) * BUCKET;
            Rect cell = new Rect(bx, bz, bx + BUCKET - 1, bz + BUCKET - 1).inflate(BUCKET_MARGIN);
            List<Rect> found = new ArrayList<>();
            for (int rx = Forecast.regionOf(cell.minX() - SPILL); rx <= Forecast.regionOf(cell.maxX() + SPILL); rx++) {
                for (int rz = Forecast.regionOf(cell.minZ() - SPILL); rz <= Forecast.regionOf(cell.maxZ() + SPILL); rz++) {
                    for (Settlement settlement : forecast(rx, rz)) {
                        for (Rect building : settlement.buildings()) {
                            if (building.intersects(cell)) {
                                found.add(building);
                            }
                        }
                    }
                    avoided(rx, rz).stream().filter(cell::intersects).forEach(found::add);
                }
            }
            return List.copyOf(found);
        });
    }

    /** 矩形压不压建筑：固定的几处，加它经过的各桶里的。 */
    private boolean obstructed(Rect rect, List<Rect> fixed) {
        if (fixed.stream().anyMatch(rect::intersects)) {
            return true;
        }
        for (int x = Math.floorDiv(rect.minX(), BUCKET); x <= Math.floorDiv(rect.maxX(), BUCKET); x++) {
            for (int z = Math.floorDiv(rect.minZ(), BUCKET); z <= Math.floorDiv(rect.maxZ(), BUCKET); z++) {
                if (buildingsNear(x * BUCKET, z * BUCKET).stream().anyMatch(rect::intersects)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 规划一块区域：区域里的村接出去的小路，和一头在本区域四邻以内的官道。 */
    Result region(int regionX, int regionZ, List<Rect> extraObstacles) {
        long started = System.nanoTime();
        List<Settlement> near = near(regionX, regionZ);
        Roads.LOGGER.info("铺路规划：区域 {},{} 推算四邻的村、两圈的驿站共 {} 处，用了 {} ms", regionX, regionZ, near.size(),
                (System.nanoTime() - started) / 1_000_000);
        // 建筑按位置现查（见 buildingsNear），这里只放固定的几处。
        List<Rect> obstacles = List.copyOf(extraObstacles);
        List<Planned> planned = new ArrayList<>();

        // 官道：五乘五区域里的驿站做相对邻域图（见证点在 1500 格内，四邻以内的边都看得全）。
        List<Settlement> posts = near.stream().filter(s -> s.kind().hub()).toList();
        // 各条官道互不相干，分到几个线程上同时寻路；小路要看官道，等官道全好了再一起寻。结果按原顺序收，和串行一样。
        List<Settlement> trunkOwners = new ArrayList<>();
        List<Supplier<Route>> trunkJobs = new ArrayList<>();
        for (int[] edge : Network.relativeNeighbourhood(posts.stream().map(Settlement::center).toList(), MAX_LINK)) {
            Settlement a = posts.get(edge[0]);
            Settlement b = posts.get(edge[1]);
            if (within(a, regionX, regionZ, 1) || within(b, regionX, regionZ, 1)) {
                trunkOwners.add(a);
                trunkJobs.add(() -> link("trunk:" + a.id() + "|" + b.id(), RoadKind.TRUNK, a, b, a.doors(), b.doors(),
                        obstacles, List.of()));
            }
        }
        List<Route> trunks = new ArrayList<>(parallel(trunkJobs));
        for (int i = 0; i < trunks.size(); i++) {
            planned.add(new Planned(Optional.of(owner(trunkOwners.get(i))), trunks.get(i)));
        }
        // 镇一定要有官道：相对邻域图里没边（最近的驿站在 MAX_LINK 外）或者边都修不成（隔着河），就按远近另接。
        for (Settlement town : near) {
            if (town.kind() == Settlement.Kind.TOWN && within(town, regionX, regionZ, 0) && !linked(town, trunks)) {
                Route route = townLink(town, posts, trunks, obstacles);
                trunks.add(route);
                planned.add(new Planned(Optional.of(owner(town)), route));
            }
        }

        // 小路：本区域的每个村接最近的村、驿站或官道。
        List<Settlement> villages = near.stream()
                .filter(village -> village.kind().village() && within(village, regionX, regionZ, 0))
                .toList();
        List<Route> paths = parallel(villages.stream()
                .<Supplier<Route>>map(village -> () -> path(village, near, trunks, obstacles))
                .toList());
        for (int i = 0; i < paths.size(); i++) {
            planned.add(new Planned(Optional.of(owner(owningEnd(paths.get(i), villages.get(i), near))), paths.get(i)));
        }
        long nanos = System.nanoTime() - started;
        stats.planNanos.addAndGet(nanos);
        stats.regionsPlanned.incrementAndGet();
        return new Result(Forecast.region(regionX, regionZ), planned, nanos);
    }

    /**
     * 一个村接出去的小路：可接的去处（村、驿站、官道）按远近排，最近的修不成（隔着陡坡、宽水）就试下一处，
     * 最多试 {@link #MAX_TARGETS} 处；都不成才算失败，报最近那处的原因。
     */
    private Route path(Settlement village, List<Settlement> near, List<Route> trunks, List<Rect> obstacles) {
        List<Target> targets = new ArrayList<>();
        for (Settlement other : near) {
            if (other == village || !(other.kind().village() || other.kind().hub())) {
                continue;
            }
            double distance = village.distance(other.x(), other.z());
            if (distance <= MAX_LINK) {
                targets.add(new Target(distance, other, null));
            }
        }
        // 官道上的点：所有官道里离村最近的一点算一处。
        Target trunkTarget = null;
        for (Route trunk : trunks) {
            if (trunk.failed()) {
                continue;
            }
            List<int[]> points = trunk.points();
            for (int i = 0; i < points.size(); i += TRUNK_TARGET_STEP) {
                double distance = village.distance(points.get(i)[0], points.get(i)[1]);
                if (distance < MAX_LINK && (trunkTarget == null || distance < trunkTarget.distance())) {
                    trunkTarget = new Target(distance, null, points.get(i));
                }
            }
        }
        if (trunkTarget != null) {
            targets.add(trunkTarget);
        }
        if (targets.isEmpty()) {
            return Route.failed("path:" + village.id(), RoadKind.PATH, village.name(), "", village.center(),
                    MAX_LINK + " 格内没有可连的村、驿站或官道");
        }
        // 一样远时聚落排在官道前、聚落之间按编号，重算时次序不变。
        targets.sort(Comparator.comparingDouble(Target::distance)
                .thenComparing(target -> target.settlement() == null ? "~" : target.settlement().id()));
        Route nearest = null;
        for (Target target : targets.subList(0, Math.min(MAX_TARGETS, targets.size()))) {
            Route route = target.settlement() == null ? toTrunk(village, target.point(), trunks, obstacles)
                    : link("path:" + first(village, target.settlement()).id() + "|" + second(village, target.settlement()).id(),
                            RoadKind.PATH, first(village, target.settlement()), second(village, target.settlement()),
                            first(village, target.settlement()).doors(), second(village, target.settlement()).doors(),
                            obstacles, List.of());
            if (!route.failed()) {
                return route;
            }
            nearest = nearest == null ? route : nearest;
        }
        return nearest;
    }

    private static boolean linked(Settlement town, List<Route> trunks) {
        String[] ends = {":" + town.id() + "|", "|" + town.id()};
        return trunks.stream().anyMatch(route -> !route.failed()
                && (route.id.contains(ends[0]) || route.id.endsWith(ends[1])));
    }

    /**
     * 没接上官道的镇另接一条官道：别的驿站、镇按远近（不限 MAX_LINK），和已有官道上最近的一点，
     * 最近的修不成就试下一处，最多 {@link #MAX_TARGETS} 处；都不成报最近那处的原因。
     */
    private Route townLink(Settlement town, List<Settlement> hubs, List<Route> trunks, List<Rect> obstacles) {
        List<Target> targets = new ArrayList<>();
        for (Settlement other : hubs) {
            if (other != town) {
                targets.add(new Target(town.distance(other.x(), other.z()), other, null));
            }
        }
        Target trunkTarget = null;
        for (Route trunk : trunks) {
            if (trunk.failed()) {
                continue;
            }
            List<int[]> points = trunk.points();
            for (int i = 0; i < points.size(); i += TRUNK_TARGET_STEP) {
                double distance = town.distance(points.get(i)[0], points.get(i)[1]);
                if (trunkTarget == null || distance < trunkTarget.distance()) {
                    trunkTarget = new Target(distance, null, points.get(i));
                }
            }
        }
        if (trunkTarget != null) {
            targets.add(trunkTarget);
        }
        if (targets.isEmpty()) {
            return Route.failed("trunk:" + town.id(), RoadKind.TRUNK, town.name(), "", town.center(), "推算范围里没有别的驿站、镇或官道");
        }
        targets.sort(Comparator.comparingDouble(Target::distance)
                .thenComparing(target -> target.settlement() == null ? "~" : target.settlement().id()));
        Route nearest = null;
        for (Target target : targets.subList(0, Math.min(MAX_TARGETS, targets.size()))) {
            Route route;
            if (target.settlement() == null) {
                List<Rect> goals = new ArrayList<>();
                for (Route trunk : trunks) {
                    for (int[] point : trunk.failed() ? List.<int[]>of() : trunk.points()) {
                        if (Math.hypot(point[0] - target.point()[0], point[1] - target.point()[1]) <= TRUNK_CATCH) {
                            goals.add(Rect.around(point[0], point[1], 1));
                        }
                    }
                }
                route = route("trunk:" + town.id() + "|trunk", RoadKind.TRUNK, town.name(), TRUNK_NAME, town.doors(), goals,
                        obstacles, List.of(), town, null);
            } else {
                Settlement a = first(town, target.settlement());
                Settlement b = second(town, target.settlement());
                route = link("trunk:" + a.id() + "|" + b.id(), RoadKind.TRUNK, a, b, a.doors(), b.doors(), obstacles, List.of());
            }
            Roads.LOGGER.info("铺路规划：镇 {} 相对邻域图里没接上官道，另接 {}：{}", town.id(), route.id,
                    route.failed() ? "没修成" : "修成");
            if (!route.failed()) {
                return route;
            }
            nearest = nearest == null ? route : nearest;
        }
        return nearest;
    }

    /** 小路的一处去处：聚落，或官道上的一点（settlement 为空）。 */
    private record Target(double distance, Settlement settlement, int[] point) { }

    private Route toTrunk(Settlement village, int[] catchPoint, List<Route> trunks, List<Rect> obstacles) {
        List<Rect> goals = new ArrayList<>();
        for (Route trunk : trunks) {
            for (int[] point : trunk.failed() ? List.<int[]>of() : trunk.points()) {
                if (Math.hypot(point[0] - catchPoint[0], point[1] - catchPoint[1]) <= TRUNK_CATCH) {
                    goals.add(Rect.around(point[0], point[1], 1));
                }
            }
        }
        return route("path:" + village.id() + "|trunk", RoadKind.PATH, village.name(), TRUNK_NAME, village.doors(), goals,
                obstacles, List.of(), village, null);
    }

    /** 两村之间的路归编号小的那头所在区域存档，两头各自规划时存到同一份里、按编号去重。 */
    private static Settlement owningEnd(Route route, Settlement village, List<Settlement> near) {
        String[] ends = route.id.substring(route.id.indexOf(':') + 1).split("\\|");
        return near.stream().filter(s -> s.id().equals(ends[0])).findFirst().orElse(village);
    }

    private static Settlement first(Settlement a, Settlement b) {
        return a.id().compareTo(b.id()) <= 0 ? a : b;
    }

    private static Settlement second(Settlement a, Settlement b) {
        return a.id().compareTo(b.id()) <= 0 ? b : a;
    }

    /** 两处之间的一条路，从编号小的那头算起；同一编号算过就用记下的。 */
    private Route link(String id, RoadKind kind, Settlement a, Settlement b, List<Rect> starts, List<Rect> goals,
                       List<Rect> obstacles, List<Rect> waypoints) {
        return memo.computeIfAbsent(id, unused -> route(id, kind, a.name(), b.name(), starts, goals, obstacles, waypoints, a, b));
    }

    private Route route(String id, RoadKind kind, String from, String to, List<Rect> starts, List<Rect> goals,
                        List<Rect> obstacles, List<Rect> waypoints, Settlement a, Settlement b) {
        long started = System.nanoTime();
        GeneratorTerrain terrain = new GeneratorTerrain(sources, this.terrain, id);
        Search found = search(terrain, kind, Router.Options.DEFAULT, starts, goals, obstacles, waypoints);
        int expanded = found.expanded();
        Search dry = found;
        // 只因为水太宽走不通的，放宽到摆渡的宽度再找一次；原来走得通的路不受影响。
        boolean ferrying = found.path() == null && found.wide();
        if (ferrying) {
            found = search(terrain, kind, Router.Options.DEFAULT.withSpan(BridgeStyle.FERRY_WIDEST), starts, goals, obstacles, waypoints);
            expanded += found.expanded();
        }
        List<int[]> smooth = null;
        if (found.path() != null) {
            // 平滑（去折点、切角）会把线往房子那边挪一两格：平滑后再按路面格子查一遍，压房子就退回格点折线，
            // 格点折线还压（斜着擦过房角、收尾那一段），就照 STRICTER 一档档重找。
            smooth = Smoother.smooth(found.path());
            if (clip(smooth, kind) != null) {
                smooth = Smoother.plain(found.path());
                stats.routesUnsmoothed.incrementAndGet();
                Roads.LOGGER.info("铺路规划：{} 平滑后压到房子，退回格点折线", id);
                String clipped = clip(smooth, kind);
                if (clipped != null) {
                    // 先只把格点之间也逐格查上：一上来就多隔几格，会把据点、村子的窄口子一起堵死。
                    smooth = null;
                    for (Router.Options stricter : STRICTER) {
                        Roads.LOGGER.info("铺路规划：{} 格点折线也压房子（{}），逐格查、离房子再隔 {} 格重找", id, clipped, stricter.margin());
                        found = search(terrain, kind, ferrying ? stricter.withSpan(BridgeStyle.FERRY_WIDEST) : stricter, starts, goals,
                                obstacles, waypoints);
                        expanded += found.expanded();
                        if (found.path() == null) {
                            break;
                        }
                        List<int[]> plain = Smoother.plain(found.path());
                        clipped = clip(plain, kind);
                        if (clipped == null) {
                            smooth = plain;
                            break;
                        }
                        found = new Search(null, "绕不开房子", 0, false);
                    }
                }
            }
        }
        if (smooth == null) {
            record(terrain);
            logRoute(id, started, expanded, terrain, found.reason());
            int[] anchor = a != null ? a.center() : new int[] {starts.getFirst().centerX(), starts.getFirst().centerZ()};
            return Route.failed(id, kind, from, to, anchor, found.reason());
        }
        smooth = leadIn(smooth, a, b);
        int[] crossings = crossings(terrain, smooth);
        Optional<Route.Pavilion> pavilion = waypoints.isEmpty() ? pavilion(terrain, kind, smooth, obstacles, a, b) : Optional.empty();
        BridgePlanner.Plan spans = bridges(terrain, id, kind, smooth, obstacles, pavilion, false);
        if (ferrying && spans.gaps() > 0) {
            // 摆渡也过不去：和从前一样算修不成。
            record(terrain);
            logRoute(id, started, expanded, terrain, dry.reason());
            return Route.failed(id, kind, from, to, a != null ? a.center() : smooth.getFirst(), dry.reason());
        }
        record(terrain);
        logRoute(id, started, expanded, terrain, Math.round(Smoother.length(smooth)) + " 格");
        stats.routesPlanned.incrementAndGet();
        // 两头是原版村庄（含起点村）的，村子四周论剑观武台的候选地记成软地带。
        List<Rect> villages = new ArrayList<>();
        for (Settlement end : new Settlement[] {a, b}) {
            if (end != null && end.kind() == Settlement.Kind.VILLAGE) {
                villages.add(end.bounds());
            }
        }
        Route planned = Route.planned(id, kind, from, to, smooth, pavilion, crossings, villages);
        planned.bridge(spans.bridges(), false);
        // 路面格子和路牌的字在这里（规划线程）先算好，铺的时候不在主线程算。
        planned.cells();
        planned.signs();
        return planned;
    }

    /** 给一条定下的路配桥。onlyGaps 见 {@link BridgePlanner#plan}。 */
    private BridgePlanner.Plan bridges(GeneratorTerrain terrain, String id, RoadKind kind, List<int[]> points, List<Rect> obstacles,
                                       Optional<Route.Pavilion> pavilion, boolean onlyGaps) {
        long started = System.nanoTime();
        int before = terrain.samples();
        Rect kiosk = pavilion.map(found -> Forecast.rect(Waysides.pavilionBox(found)).inflate(2)).orElse(null);
        BridgePlanner planner = new BridgePlanner(terrain, kind, points,
                box -> kiosk != null && kiosk.intersects(box) || obstacles.stream().anyMatch(box::intersects) || built(box),
                this::built, id.hashCode());
        BridgePlanner.Plan plan = planner.plan(onlyGaps);
        long nanos = System.nanoTime() - started;
        stats.bridgeNanos.addAndGet(nanos);
        if (!plan.bridges().isEmpty() || plan.gaps() > 0) {
            Roads.LOGGER.info("铺路配桥：{} {} ms，新问地形 {} 列，还断 {} 处，{}", id, nanos / 1_000_000, terrain.samples() - before, plan.gaps(),
                    plan.bridges().stream().map(bridge -> bridge.style() + "@" + bridge.line().getFirst()[0] + "," + bridge.line().getFirst()[1]
                            + "+" + (bridge.to() - bridge.from())).toList());
        }
        return plan;
    }

    /** 老存档的路补配桥：只管 5 格以上的断口。 */
    List<Bridge> bridges(Route route) {
        GeneratorTerrain terrain = new GeneratorTerrain(sources, this.terrain, route.id);
        List<Bridge> found = bridges(terrain, route.id, route.kind, route.points(), List.of(), route.pavilion, true).bridges();
        record(terrain);
        return found;
    }

    private boolean built(Rect box) {
        for (int x : new int[] {box.minX(), box.centerX(), box.maxX()}) {
            for (int z : new int[] {box.minZ(), box.centerZ(), box.maxZ()}) {
                if (buildingsNear(x, z).stream().anyMatch(box::intersects)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 镇的城门引道：寻路只找到城门外 {@link Forecast#GATE_LEAD} 格的路口，这里补上路口正中和城门正中两点，
     * 最后一段笔直对着城门、和门内大街一条线。别的端点不动。
     */
    static List<int[]> leadIn(List<int[]> path, Settlement a, Settlement b) {
        List<int[]> out = new ArrayList<>(path);
        if (b != null && b.kind() == Settlement.Kind.TOWN) {
            attach(out, b, false);
        }
        if (a != null && a.kind() == Settlement.Kind.TOWN) {
            attach(out, a, true);
        }
        return out;
    }

    private static void attach(List<int[]> path, Settlement town, boolean atStart) {
        int[] end = atStart ? path.getFirst() : path.getLast();
        for (Rect door : town.doors()) {
            if (!door.inflate(1).contains(end[0], end[1])) {
                continue;
            }
            int[] lead = {door.centerX(), door.centerZ()};
            int[] gate = Forecast.gateOf(town.bounds(), door);
            List<int[]> tail = new ArrayList<>();
            if (end[0] != lead[0] || end[1] != lead[1]) {
                tail.add(lead);
            }
            tail.add(gate);
            if (atStart) {
                java.util.Collections.reverse(tail);
                path.addAll(0, tail);
            } else {
                path.addAll(tail);
            }
            return;
        }
    }

    /** 一次寻路（分几段过路亭）：折线，或失败原因；expanded 是几段合计展开的状态数，wide 是走不通而且有水太宽拦着。 */
    private record Search(List<int[]> path, String reason, int expanded, boolean wide) { }

    private Search search(GeneratorTerrain terrain, RoadKind kind, Router.Options options, List<Rect> starts, List<Rect> goals,
                          List<Rect> obstacles, List<Rect> waypoints) {
        Router router = new Router(terrain, kind, options, obstacles, this::buildingsNear);
        int expanded = 0;
        List<int[]> path = new ArrayList<>();
        List<List<Rect>> legs = new ArrayList<>();
        legs.add(starts);
        waypoints.forEach(point -> legs.add(List.of(point)));
        legs.add(goals);
        for (int leg = 0; leg + 1 < legs.size(); leg++) {
            List<Rect> from_ = leg == 0 ? legs.get(leg) : List.of(Rect.around(path.getLast()[0], path.getLast()[1], 0));
            Router.Result result = router.route(from_, legs.get(leg + 1));
            expanded += result.expanded();
            if (!result.ok() && result.expanded() > options.maxExpanded()) {
                // 超限多是长官道（近 1500 格）走廊太大：换更贪的启发式再找一遍，地形问过的都在缓存里。
                Router greedy = new Router(terrain, kind, options.withGreed(RETRY_GREED), obstacles, this::buildingsNear);
                result = greedy.route(from_, legs.get(leg + 1));
                expanded += result.expanded();
                stats.routesRetried.incrementAndGet();
            }
            if (!result.ok()) {
                return new Search(null, result.reason(), expanded, result.wide() > 0);
            }
            path.addAll(leg == 0 ? result.path() : result.path().subList(1, result.path().size()));
        }
        return new Search(path, "ok", expanded, false);
    }

    /** 路面第一处落进聚落建筑的格子和那座建筑，没有就是 null（固定的几处是让路的范围，两头的口子在里面，不拿来查）。 */
    private String clip(List<int[]> points, RoadKind kind) {
        for (List<Raster.Cell> cells : Raster.cells(points, kind).values()) {
            for (Raster.Cell cell : cells) {
                for (Rect rect : buildingsNear(cell.x(), cell.z())) {
                    if (rect.contains(cell.x(), cell.z())) {
                        return cell.x() + "," + cell.z() + " 在 " + rect + "，沿路第 " + Math.round(cell.along()) + " 格";
                    }
                }
            }
        }
        return null;
    }

    /** 每条路一行：总耗时、展开状态数、问地形列数和耗时（量规划慢在哪）。 */
    private static void logRoute(String id, long started, int expanded, GeneratorTerrain terrain, String outcome) {
        Roads.LOGGER.info("铺路规划：{} {} ms，展开 {}，地形 {} 列 {} ms，{}", id, (System.nanoTime() - started) / 1_000_000,
                expanded, terrain.samples(), terrain.nanos() / 1_000_000, outcome);
    }

    private void record(GeneratorTerrain terrain) {
        stats.terrainNanos.addAndGet(terrain.nanos());
        stats.terrainSamples.addAndGet(terrain.samples());
    }

    /** 过水段：沿折线看生成器的水，连着有水的一段记下起止（沿路第几格）和宽。 */
    static int[] crossings(dev.kizuna.meridian.roads.plan.Terrain terrain, List<int[]> points) {
        List<Integer> spans = new ArrayList<>();
        double along = 0;
        double wetFrom = -1;
        for (int i = 0; i < points.size(); i++) {
            if (i > 0) {
                along += Math.hypot(points.get(i)[0] - points.get(i - 1)[0], points.get(i)[1] - points.get(i - 1)[1]);
            }
            boolean wet = terrain.water(points.get(i)[0], points.get(i)[1]) > 0;
            if (wet && wetFrom < 0) {
                wetFrom = along;
            } else if (!wet && wetFrom >= 0) {
                spans.add((int) Math.floor(wetFrom) - 2);
                spans.add((int) Math.ceil(along) + 1);
                spans.add((int) Math.round(along - wetFrom));
                wetFrom = -1;
            }
        }
        return spans.stream().mapToInt(Integer::intValue).toArray();
    }

    /** 半道路亭：路够长才放，在中点前后 {@link #PAVILION_SHIFT} 格里找路边一块平地（五点高差 ≤ 3、不压水、不压聚落）。 */
    private Optional<Route.Pavilion> pavilion(GeneratorTerrain terrain, RoadKind kind, List<int[]> points, List<Rect> obstacles,
                                              Settlement a, Settlement b) {
        double length = Smoother.length(points);
        if (length < PAVILION_LENGTH || points.size() < 8) {
            return Optional.empty();
        }
        Waysides.Kiosk kiosk = kind == RoadKind.TRUNK ? Waysides.Kiosk.STONE
                : horseNear(a) || horseNear(b) ? Waysides.Kiosk.HORSE : Waysides.Kiosk.TEA;
        int mid = points.size() / 2;
        int reach = (int) (PAVILION_SHIFT / Smoother.STEP);
        for (int k = 0; k <= reach; k++) {
            for (int sign : new int[] {1, -1}) {
                int i = mid + sign * k;
                if (i < 3 || i + 3 >= points.size()) {
                    continue;
                }
                Optional<Route.Pavilion> found = pavilionAt(terrain, kind, kiosk, points, i, obstacles);
                if (found.isPresent()) {
                    return found;
                }
            }
        }
        return Optional.empty();
    }

    private static boolean horseNear(Settlement settlement) {
        return settlement != null && (settlement.kind() == Settlement.Kind.HAMLET || settlement.kind().hub());
    }

    private Optional<Route.Pavilion> pavilionAt(GeneratorTerrain terrain, RoadKind kind, Waysides.Kiosk kiosk,
                                                       List<int[]> points, int i, List<Rect> obstacles) {
        int[] at = points.get(i);
        double dx = points.get(i + 3)[0] - points.get(i - 3)[0];
        double dz = points.get(i + 3)[1] - points.get(i - 3)[1];
        double norm = Math.hypot(dx, dz);
        if (norm == 0) {
            return Optional.empty();
        }
        Rotation rotation = Waysides.rotationAlong(dx, dz);
        boolean alongX = rotation == Rotation.NONE;
        int spanX = alongX ? kiosk.size.getX() : kiosk.size.getZ();
        int spanZ = alongX ? kiosk.size.getZ() : kiosk.size.getX();
        double across = (alongX ? spanZ : spanX) / 2.0 + kind.halfWidth() + 2;
        for (int side : new int[] {1, -1}) {
            int cx = (int) Math.round(at[0] - dz / norm * across * side);
            int cz = (int) Math.round(at[1] + dx / norm * across * side);
            Rect rect = new Rect(cx - spanX / 2, cz - spanZ / 2, cx - spanX / 2 + spanX - 1, cz - spanZ / 2 + spanZ - 1);
            if (obstructed(rect, obstacles) || nearRoad(rect, points, kind)) {
                continue;
            }
            int[] xs = {rect.minX(), rect.maxX(), rect.minX(), rect.maxX(), rect.centerX()};
            int[] zs = {rect.minZ(), rect.minZ(), rect.maxZ(), rect.maxZ(), rect.centerZ()};
            int low = Integer.MAX_VALUE;
            int high = Integer.MIN_VALUE;
            long sum = 0;
            boolean wet = false;
            for (int s = 0; s < xs.length; s++) {
                wet |= terrain.water(xs[s], zs[s]) > 0;
                int y = terrain.floor(xs[s], zs[s]);
                low = Math.min(low, y);
                high = Math.max(high, y);
                sum += y;
            }
            if (wet || high - low > PAVILION_FLAT) {
                continue;
            }
            int y = (int) Math.round(sum / (double) xs.length);
            BlockPos origin = alongX ? new BlockPos(rect.minX(), y, rect.minZ()) : new BlockPos(rect.maxX(), y, rect.minZ());
            var pavilion = new Route.Pavilion(kiosk.template, origin, rotation, kiosk.size);
            BoundingBox box = Waysides.pavilionBox(pavilion);
            if (box.minX() != rect.minX() || box.minZ() != rect.minZ()) {
                continue;
            }
            return Optional.of(pavilion);
        }
        return Optional.empty();
    }

    /** 路亭不压路面：占地里不能有折线点（连路宽）。 */
    private static boolean nearRoad(Rect rect, List<int[]> points, RoadKind kind) {
        Rect wide = rect.inflate((int) Math.ceil(kind.halfWidth()) + 1);
        return points.stream().anyMatch(point -> wide.contains(point[0], point[1]));
    }

    /** 江湖据点之间：照剧情仓的连线，路过连线上的路亭（贴着它的长边外侧走）。 */
    List<Planned> jianghu(JianghuSites.Layout layout, List<Rect> extraObstacles) {
        long started = System.nanoTime();
        List<Planned> planned = new ArrayList<>();
        List<Rect> obstacles = new ArrayList<>(extraObstacles);
        List<Settlement> sites = new ArrayList<>();
        for (JianghuSites.Site site : layout.sites()) {
            sites.add(site(site));
            site.bounds().ifPresent(box -> obstacles.add(Forecast.rect(box)));
        }
        for (JianghuSites.Wayside side : layout.waysides()) {
            if (!side.abandoned()) {
                obstacles.add(Forecast.rect(side.bounds()));
            }
        }
        for (int l = 0; l < layout.links().size(); l++) {
            JianghuSites.Link link = layout.links().get(l);
            Settlement a = sites.get(link.a());
            Settlement b = sites.get(link.b());
            List<Rect> near = List.copyOf(obstacles);
            int regionX = Forecast.regionOf((a.x() + b.x()) / 2);
            int regionZ = Forecast.regionOf((a.z() + b.z()) / 2);
            List<Rect> starts = a.doors();
            List<Rect> goals = b.doors();
            if (a.kind() == Settlement.Kind.VILLAGE || b.kind() == Settlement.Kind.VILLAGE) {
                // 起点村：接村里的街道（推算出的那座村子），推算不到就接起点。
                starts = streets(a, regionX, regionZ);
                goals = streets(b, regionX, regionZ);
            }
            List<Rect> waypoints = new ArrayList<>();
            for (JianghuSites.Wayside side : layout.waysides()) {
                if (side.link() == l && side.kind().equals("pavilion") && !side.abandoned()) {
                    waypoints.add(besidePavilion(side.bounds(), a, b));
                }
            }
            RoadKind kind = link.trunk() ? RoadKind.TRUNK : RoadKind.PATH;
            String id = "jianghu:" + a.id() + "|" + b.id();
            planned.add(new Planned(Optional.empty(), route(id, kind, a.name(), b.name(), starts, goals, near, waypoints, a, b)));
        }
        stats.planNanos.addAndGet(System.nanoTime() - started);
        return planned;
    }

    private Settlement site(JianghuSites.Site site) {
        int x = site.anchor().getX();
        int z = site.anchor().getZ();
        if (site.bounds().isEmpty()) {
            return new Settlement("jianghu/" + site.key(), Settlement.Kind.VILLAGE, site.name(), x, z, Rect.around(x, z, 0),
                    List.of(), List.of(Rect.around(x, z, 2)));
        }
        Rect box = Forecast.rect(site.bounds().get());
        List<Rect> doors = List.of(
                Rect.around(box.centerX(), box.minZ() - DOOR_GAP, 1), Rect.around(box.centerX(), box.maxZ() + DOOR_GAP, 1),
                Rect.around(box.minX() - DOOR_GAP, box.centerZ(), 1), Rect.around(box.maxX() + DOOR_GAP, box.centerZ(), 1));
        return new Settlement("jianghu/" + site.key(), Settlement.Kind.JIANGHU, site.name(), x, z, box, List.of(box), doors);
    }

    /** 起点村接进推算出的那座村子的街道；没推算到（离起点 160 格内没有村）就接起点本身。 */
    private List<Rect> streets(Settlement end, int regionX, int regionZ) {
        if (end.kind() != Settlement.Kind.VILLAGE) {
            return end.doors();
        }
        return around(regionX, regionZ, 1, 0).stream()
                .filter(s -> s.kind() == Settlement.Kind.VILLAGE && s.distance(end.x(), end.z()) <= 160)
                .min(Comparator.comparingDouble(s -> s.distance(end.x(), end.z())))
                .map(Settlement::doors).orElse(end.doors());
    }

    /** 路亭长边外侧、靠两头连线那一边的正中。 */
    private static Rect besidePavilion(BoundingBox box, Settlement a, Settlement b) {
        boolean alongX = box.getXSpan() >= box.getZSpan();
        int cx = (box.minX() + box.maxX()) / 2;
        int cz = (box.minZ() + box.maxZ()) / 2;
        double lineX = (a.x() + b.x()) / 2.0;
        double lineZ = (a.z() + b.z()) / 2.0;
        if (alongX) {
            int z = lineZ <= cz ? box.minZ() - PAVILION_GAP : box.maxZ() + PAVILION_GAP;
            return Rect.around(cx, z, 0);
        }
        int x = lineX <= cx ? box.minX() - PAVILION_GAP : box.maxX() + PAVILION_GAP;
        return Rect.around(x, cz, 0);
    }

    private static boolean within(Settlement settlement, int regionX, int regionZ, int reach) {
        return Math.abs(Forecast.regionOf(settlement.x()) - regionX) <= reach
                && Math.abs(Forecast.regionOf(settlement.z()) - regionZ) <= reach;
    }

    private static long[] owner(Settlement settlement) {
        return new long[] {Forecast.regionOf(settlement.x()), Forecast.regionOf(settlement.z())};
    }
}
