package dev.kizuna.meridian.roads.world;

import dev.kizuna.meridian.roads.plan.Bridge;
import dev.kizuna.meridian.roads.plan.Raster;
import dev.kizuna.meridian.roads.plan.Rect;
import dev.kizuna.meridian.story.api.JianghuSites;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.chunk.LevelChunk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 一个服务器上的铺路：路线索引、后台规划、补铺。主线程每刻推进；规划在单独的后台线程里跑，主线程只收结果。
 * 系统属性 {@code meridian.roads.disabled=true} 时整套不开（量「不开路」的对照用）。
 */
public final class Roads {
    static final Logger LOGGER = LoggerFactory.getLogger("meridian_roads");
    /** 玩家所在区域四周几块区域的存档收进索引（生成区块时要查得到）。 */
    private static final int INDEX_REACH = 2;
    /** 玩家所在区域四周几块区域要规划。 */
    private static final int PLAN_REACH = 1;
    private static final int SCHEDULE_EVERY = 20;
    /** 隔几刻重抄一次剧情占地（剧情先定址、过好些刻才动土，这点延迟碰不上）。 */
    private static final int KEEPOUT_EVERY = 10;
    private static final int BRIDGE_EVERY = 10;
    /** 一块区域规划出错后，隔这么多刻再试。 */
    private static final int RETRY = 6000;
    /** 玩家离老路多近才给它补配桥。 */
    private static final double BRIDGE_REACH = 1024;
    /** 离得远的老路，算玩家每刻最多走近这么多格，据此定下回什么时候再看；最久隔 {@link #FAR_LONGEST} 刻（会传送）。 */
    private static final double FAR_SPEED = 2;
    private static final int FAR_LONGEST = 600;
    /** 桥和引道四周这么近有人就先不放，免得把人埋进去。 */
    private static final int BRIDGE_CLEAR = 4;
    private static volatile Roads current;

    public final RoadIndex index = new RoadIndex();
    public final RoadStats stats = new RoadStats();
    final ServerLevel level;
    final Planner planner;
    final Backfill backfill;
    private final ExecutorService pool;
    /** 区块生成时铺、补铺开不开；测试用。 */
    public volatile boolean paving = true;
    /** 规划开不开；测试用。 */
    public volatile boolean planning = true;
    private final Map<Long, CompletableFuture<Planner.Result>> regionJobs = new HashMap<>();
    private final Map<Long, Integer> retryAt = new HashMap<>();
    private CompletableFuture<List<Planner.Planned>> jianghuJob;
    /** 上次排程时玩家四周还没交给后台的区域块数。 */
    private int waiting;
    /** 测试用：当作在线玩家站的位置（方块坐标 {x, z}），和真玩家一起参加排程。 */
    final List<int[]> testViewers = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** 测试用：这些区域不真算，交给给定的替身（还是在规划线程上跑）。 */
    final Map<Long, java.util.function.Supplier<Planner.Result>> testRegions = new java.util.concurrent.ConcurrentHashMap<>();
    private int ticks;
    /** 桥的模板，规划线程上读好才有。 */
    private volatile BridgeTemplates templates;
    /** 等着放的桥，只在主线程动。 */
    private final java.util.Set<Waiting> waitingBridges = new java.util.LinkedHashSet<>();
    private CompletableFuture<Void> bridging;
    /** 还没配桥、离玩家又远的老路，到这一刻再看。 */
    private final Map<String, Integer> lookAgain = new HashMap<>();

    private record Waiting(RoadIndex.Entry entry, Route.Span span) { }
    /** 铺路不碰的剧情占地和起点村钟旁，主线程每刻抄一份，世界生成线程只读。 */
    private volatile Keepout.Snapshot keepout = Keepout.Snapshot.EMPTY;

    private Roads(ServerLevel level) {
        this.level = level;
        this.planner = new Planner(Forecast.Sources.of(level), stats);
        this.backfill = new Backfill(stats);
        this.pool = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "Meridian Roads 规划");
            thread.setDaemon(true);
            thread.setPriority(Thread.MIN_PRIORITY);
            return thread;
        });
        LOGGER.info("铺路：预载补铺记账的类，用了 {} µs", RoadStats.preload() / 1000);
        // 告示牌的字表在规划线程上先读进来，别让第一次补铺立牌时在主线程读文件。
        pool.execute(Signage::get);
        // 路亭模板同理：第一次取要读文件、解析，规划线程上先取一遍，之后主线程取的是缓存。
        pool.execute(this::preloadKiosks);
        pool.execute(() -> templates = BridgeTemplates.load(level));
        // 登记过的镇：推算出落在哪，报给剧情（榜文上听说得到）。没有镇登记时是空操作。
        Forecast.Sources sources = Forecast.Sources.of(level);
        pool.execute(() -> {
            try {
                TownAnnounce.run(level, sources);
            } catch (RuntimeException error) {
                LOGGER.error("铺路：推算镇址出错", error);
            }
        });
    }

    /** 老存档的路补配桥：离谁最近的先配，一次一条。 */
    private void bridgeOld() {
        if (bridging != null) {
            if (!bridging.isDone()) {
                return;
            }
            bridging = null;
        }
        List<int[]> viewers = viewers();
        if (viewers.isEmpty()) {
            return;
        }
        RoadIndex.Entry nearest = null;
        double best = BRIDGE_REACH;
        for (RoadIndex.Entry entry : index.all()) {
            if (!entry.route().bridgeless() || entry.route().failed()
                    || lookAgain.getOrDefault(entry.route().id, 0) > ticks) {
                continue;
            }
            double closest = Double.MAX_VALUE;
            List<int[]> points = entry.route().points();
            for (int i = 0; i < points.size(); i += 16) {
                for (int[] viewer : viewers) {
                    closest = Math.min(closest, Math.hypot(points.get(i)[0] - viewer[0], points.get(i)[1] - viewer[1]));
                }
            }
            if (closest >= BRIDGE_REACH) {
                lookAgain.put(entry.route().id, ticks + (int) Math.clamp((closest - BRIDGE_REACH) / FAR_SPEED, SCHEDULE_EVERY, FAR_LONGEST));
            } else if (closest < best) {
                best = closest;
                nearest = entry;
            }
        }
        if (nearest == null) {
            return;
        }
        RoadIndex.Entry entry = nearest;
        bridging = CompletableFuture.supplyAsync(() -> planner.bridges(entry.route()), pool).handleAsync((bridges, error) -> {
            if (error != null) {
                // 配不出来就当没有桥，别每秒重试。
                LOGGER.error("铺路：给老路 {} 配桥出错", entry.route().id, error);
            }
            bridgeLate(entry, error != null ? List.of() : bridges);
            return null;
        }, level.getServer());
    }

    /** 给一条老路配上算好的桥，已经载入的地方排着放。 */
    void bridgeLate(RoadIndex.Entry entry, List<Bridge> bridges) {
        entry.route().bridge(bridges, true);
        lookAgain.remove(entry.route().id);
        entry.owner().setDirty();
        index.extend(entry);
        offerLoaded(entry);
    }

    private List<int[]> viewers() {
        List<int[]> found = new ArrayList<>(testViewers);
        level.players().forEach(player -> found.add(new int[] {player.getBlockX(), player.getBlockZ()}));
        return found;
    }

    /** 等着放的桥：桥位上的区块全载入、没有人站在上面，才排进补铺；一块都不在了就不等，下回载入再说。 */
    private void raiseBridges() {
        waitingBridges.removeIf(waiting -> {
            Route route = waiting.entry().route();
            Route.Span span = waiting.span();
            if (span.state == Route.Span.BUILT || span.state == Route.Span.REFUSED) {
                return true;
            }
            java.util.Set<Long> chunks = BridgeJob.chunks(route, span);
            if (chunks.stream().noneMatch(chunk -> level.getChunkSource().getChunkNow(Raster.chunkX(chunk), Raster.chunkZ(chunk)) != null)) {
                return true;
            }
            Optional<List<BridgeTemplates.Cell>> blocks = templates == null ? Optional.empty() : templates.of(span.bridge.style());
            if (span.state == Route.Span.WAITING && twinUnderway(span)) {
                return false;
            }
            if (blocks.isPresent() && !occupied(span.bridge) && BridgeJob.ready(level, chunks)) {
                backfill.offer(route.id + "#" + span.bridge.first(), () -> new BridgeJob(this, route, span, blocks.get()));
            }
            return false;
        });
    }

    /** 别的路的同一座桥排着队或正在放：等它放完再来，不然会撞上放了一半的桥，当成别人盖的。 */
    private boolean twinUnderway(Route.Span span) {
        for (RoadIndex.Entry entry : index.all()) {
            for (Route.Span other : entry.route().spans()) {
                if (other != span && other.bridge.samePlace(span.bridge)
                        && (other.state == Route.Span.BUILDING || backfill.queued(entry.route().id + "#" + other.bridge.first()))) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean occupied(Bridge bridge) {
        List<Rect> areas = new ArrayList<>();
        if (bridge.templated()) {
            areas.add(bridge.box().inflate(BRIDGE_CLEAR));
        }
        bridge.line().forEach(point -> areas.add(Rect.around(point[0], point[1], BRIDGE_CLEAR)));
        return level.players().stream().anyMatch(player -> !player.isSpectator()
                && areas.stream().anyMatch(area -> area.contains(player.getBlockX(), player.getBlockZ())));
    }

    private void preloadKiosks() {
        long started = System.nanoTime();
        int found = 0;
        for (Waysides.Kiosk kiosk : Waysides.Kiosk.values()) {
            if (level.getStructureManager().get(kiosk.template).isPresent()) {
                found++;
            } else {
                LOGGER.warn("铺路：路亭模板 {} 读不到，这种路亭不会落", kiosk.template);
            }
        }
        LOGGER.info("铺路：后台预读路亭模板 {} 种，用了 {} ms", found, (System.nanoTime() - started) / 1_000_000);
    }

    Keepout.Snapshot keepout() {
        return keepout;
    }

    /** 测试用：马上重抄一份剧情占地（不等下一刻）。 */
    public void refreshKeepout() {
        keepout = Keepout.refresh(level);
    }

    public static Roads current() {
        return current;
    }

    public static void start(MinecraftServer server) {
        if (Boolean.getBoolean("meridian.roads.disabled")) {
            LOGGER.info("铺路：meridian.roads.disabled=true，整套不开");
            return;
        }
        current = new Roads(server.overworld());
    }

    public static void stop() {
        Roads roads = current;
        current = null;
        if (roads != null) {
            roads.pool.shutdownNow();
        }
    }

    public void tick() {
        ticks++;
        if (ticks % KEEPOUT_EVERY == 1) {
            keepout = Keepout.refresh(level);
        }
        collect();
        if (paving) {
            if (ticks % BRIDGE_EVERY == 0) {
                raiseBridges();
            }
            backfill.tick(level, index);
        }
        if (planning && ticks % SCHEDULE_EVERY == 0) {
            schedule();
        }
    }

    /** 区块载入：落在这块里、还没铺的路排进补铺（载入当下不改方块）。 */
    public void loaded(ServerLevel loadedLevel, LevelChunk chunk) {
        if (loadedLevel != level || !paving) {
            return;
        }
        long key = chunk.getPos().pack();
        for (RoadIndex.Entry entry : index.at(key)) {
            backfill.offer(entry, key);
            awaitBridges(entry);
        }
    }

    /**
     * 开关铺设（主线程调）。关着时生成和载入的区块都不排补铺，所以打开时把所有收进索引的路里已经载入、还没铺的区块补排上。
     */
    public void setPaving(boolean on) {
        paving = on;
        if (on) {
            index.all().forEach(this::offerLoaded);
        }
    }

    private void awaitBridges(RoadIndex.Entry entry) {
        for (Route.Span span : entry.route().spans()) {
            if (span.state != Route.Span.BUILT && span.state != Route.Span.REFUSED) {
                waitingBridges.add(new Waiting(entry, span));
            }
        }
    }

    public int pendingBackfill() {
        return backfill.pending();
    }

    /** 后台在算的加上玩家四周还没轮到的区域（一次只交一块，没轮到的也算在等）；江湖据点的路没算完也算一份。 */
    public int runningJobs() {
        boolean jianghuDue = jianghuJob == null && !RoadData.jianghu(level).planned() && JianghuSites.of(level).isPresent();
        return (int) regionJobs.values().stream().filter(job -> !job.isDone()).count() + (jianghuJob != null && !jianghuJob.isDone() ? 1 : 0)
                + (bridging != null && !bridging.isDone() ? 1 : 0)
                + (planning ? waiting + (jianghuDue ? 1 : 0) : 0);
    }

    /**
     * 玩家附近的区域：收进索引；没规划过的由近及远一块一块交给后台。
     * 后台只有一条线程，一次只交一块：每块算完再按玩家当下的位置挑离谁最近的下一块。
     * 一次全排上的话是先进先出，玩家走远（传送、骑马）以后新地方的路要排在旧地方后面干等。
     * 玩家已离开的区域不再排；江湖据点之间的路在玩家四周的区域都排完以后再算。
     */
    private void schedule() {
        indexData(RoadData.JIANGHU, RoadData.jianghu(level));
        List<int[]> players = new ArrayList<>();
        for (ServerPlayer player : level.players()) {
            int regionX = Forecast.regionOf(player.getBlockX());
            int regionZ = Forecast.regionOf(player.getBlockZ());
            for (int dx = -INDEX_REACH; dx <= INDEX_REACH; dx++) {
                for (int dz = -INDEX_REACH; dz <= INDEX_REACH; dz++) {
                    indexRegion(regionX + dx, regionZ + dz);
                }
            }
            players.add(new int[] {regionX, regionZ});
        }
        for (int[] viewer : testViewers) {
            players.add(new int[] {Forecast.regionOf(viewer[0]), Forecast.regionOf(viewer[1])});
        }
        bridgeOld();
        PlanOrder order = PlanOrder.of(players, PLAN_REACH, this::wants);
        waiting = order.regions().size();
        boolean busy = regionJobs.values().stream().anyMatch(job -> !job.isDone()) || jianghuJob != null && !jianghuJob.isDone();
        if (busy) {
            return;
        }
        if (!order.isEmpty()) {
            int[] next = order.next();
            planRegion(next[0], next[1]);
            waiting--;
            return;
        }
        Optional<JianghuSites.Layout> layout = JianghuSites.of(level);
        if (layout.isPresent() && jianghuJob == null && !RoadData.jianghu(level).planned()) {
            JianghuSites.Layout snapshot = layout.get();
            jianghuJob = CompletableFuture.supplyAsync(() -> planner.jianghu(snapshot, List.of()), pool);
        }
    }

    /** 这块区域还要不要排：没规划过、没在算、没在出错后的冷却里。 */
    private boolean wants(int regionX, int regionZ) {
        long key = Forecast.region(regionX, regionZ);
        return !regionJobs.containsKey(key) && retryAt.getOrDefault(key, 0) <= ticks && !RoadData.region(level, regionX, regionZ).planned();
    }

    /** 排一块区域的规划；已规划、在算、刚出错的跳过。 */
    public void planRegion(int regionX, int regionZ) {
        long key = Forecast.region(regionX, regionZ);
        if (!wants(regionX, regionZ)) {
            return;
        }
        var stub = testRegions.get(key);
        if (stub != null) {
            regionJobs.put(key, CompletableFuture.supplyAsync(stub, pool));
            return;
        }
        List<Rect> sites = jianghuObstacles();
        regionJobs.put(key, CompletableFuture.supplyAsync(() -> planner.region(regionX, regionZ, sites), pool));
    }

    /** 测试用：这块区域有没有排着的规划（排上以后到下一刻收下之前都在）。 */
    boolean planningRegion(int regionX, int regionZ) {
        return regionJobs.containsKey(Forecast.region(regionX, regionZ));
    }

    private List<Rect> jianghuObstacles() {
        List<Rect> boxes = new ArrayList<>();
        JianghuSites.of(level).ifPresent(layout -> {
            layout.sites().forEach(site -> site.bounds().ifPresent(box -> boxes.add(Forecast.rect(box))));
            layout.waysides().stream().filter(side -> !side.abandoned()).forEach(side -> boxes.add(Forecast.rect(side.bounds())));
        });
        // 剑冢、客栈、论剑观武台这些已经定址或建成的剧情建筑，规划时也绕开（铺的时候另外再查一遍）。
        keepout.claims().forEach(boxes::add);
        return boxes;
    }

    /** 收下算完的规划：按编号去重，记进各自的存档、收进索引，已经载入的区块排进补铺。 */
    private void collect() {
        var done = regionJobs.entrySet().stream().filter(entry -> entry.getValue().isDone()).toList();
        for (var entry : done) {
            regionJobs.remove(entry.getKey());
            Planner.Result result;
            try {
                result = entry.getValue().join();
            } catch (RuntimeException error) {
                LOGGER.error("铺路：区域 {} 规划出错，{} 刻后再试", Raster.chunkX(entry.getKey()) + "," + Raster.chunkZ(entry.getKey()),
                        RETRY, error);
                retryAt.put(entry.getKey(), ticks + RETRY);
                continue;
            }
            for (Planner.Planned planned : result.routes()) {
                adopt(planned);
            }
            RoadData.region(level, Raster.chunkX(result.region()), Raster.chunkZ(result.region())).markPlanned();
            LOGGER.info("铺路：区域 {},{} 规划好了，{} 条路，用了 {} ms", Raster.chunkX(result.region()),
                    Raster.chunkZ(result.region()), result.routes().size(), result.nanos() / 1_000_000);
        }
        if (jianghuJob != null && jianghuJob.isDone()) {
            try {
                jianghuJob.join().forEach(this::adopt);
                RoadData.jianghu(level).markPlanned();
            } catch (RuntimeException error) {
                LOGGER.error("铺路：江湖据点之间的路规划出错", error);
            }
            jianghuJob = null;
        }
    }

    void adopt(Planner.Planned planned) {
        if (index.byId(planned.route().id) != null) {
            return;
        }
        RoadData data;
        if (planned.owner().isPresent()) {
            long[] owner = planned.owner().get();
            indexRegion((int) owner[0], (int) owner[1]);
            data = RoadData.region(level, (int) owner[0], (int) owner[1]);
        } else {
            data = RoadData.jianghu(level);
        }
        if (data.add(planned.route())) {
            index.add(planned.route(), data);
            offerLoaded(index.byId(planned.route().id));
        }
    }

    private void indexRegion(int regionX, int regionZ) {
        String name = RoadData.regionName(regionX, regionZ);
        if (!index.markLoaded(name)) {
            return;
        }
        indexData(null, RoadData.region(level, regionX, regionZ));
    }

    private void indexData(String name, RoadData data) {
        if (name != null && !index.markLoaded(name)) {
            return;
        }
        for (Route route : data.routes()) {
            if (index.add(route, data)) {
                offerLoaded(index.byId(route.id));
            }
        }
    }

    private void offerLoaded(RoadIndex.Entry entry) {
        if (entry == null || entry.route().failed()) {
            return;
        }
        awaitBridges(entry);
        for (long chunk : entry.route().chunks()) {
            if (!entry.route().paved.contains(chunk)
                    && level.getChunkSource().getChunkNow(Raster.chunkX(chunk), Raster.chunkZ(chunk)) != null) {
                backfill.offer(entry, chunk);
            }
        }
    }

    /** 测试和调试用：直接收下一条路（不经后台规划）。 */
    public void adoptForTest(Route route, int regionX, int regionZ) {
        adopt(new Planner.Planned(Optional.of(new long[] {regionX, regionZ}), route));
    }

    public Planner planner() {
        return planner;
    }

    public ServerLevel level() {
        return level;
    }

    /** 在规划线程上推算，结果交回服务端主线程。 */
    <T> CompletableFuture<T> forecasting(java.util.function.Supplier<T> work) {
        return CompletableFuture.supplyAsync(work, pool).whenCompleteAsync((done, error) -> { }, level.getServer());
    }

    /** 所有收进索引的路（调试命令用）。 */
    public List<Route> routes() {
        return index.all().stream().map(RoadIndex.Entry::route).toList();
    }
}
