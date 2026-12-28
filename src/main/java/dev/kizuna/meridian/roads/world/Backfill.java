package dev.kizuna.meridian.roads.world;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Set;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;

/**
 * 补铺：路线定下以前就已生成过的区块，在主线程慢慢铺。只铺已经载入的区块，不为铺路去载入或生成区块；
 * 每刻至多 {@link #BUDGET_NANOS}，一份 {@link Paver#SLICE} 格，按同一种活最近几份的耗时估计下一份做不做得完，做不完留到下一刻。
 */
final class Backfill {
    static final long BUDGET_NANOS = 2_000_000L;
    /** 一份超过这么久就记进统计（找出哪一段重）。只记不写日志：写日志是同步的，算在这一刻的预算里，自己就能顶出去。 */
    private static final long SLOW_SLICE_NANOS = 1_000_000L;
    /** 排下一份时按这个算，给每刻收尾（记账、标脏）和估计误差留 0.5 ms，整刻才落在 {@link #BUDGET_NANOS} 以内。 */
    static final long PLAN_NANOS = 1_500_000L;
    /** 估计每做一份衰减多少：一刻能做上百份，衰减快了，一串便宜的格子几份就把偏慢的那份忘了。 */
    private static final double DECAY = 0.98;
    /** 主线程 CPU 时间：和墙钟一起记，机器忙、GC 停顿时分得清是补铺自己慢还是被抢了。 */
    private static final java.lang.management.ThreadMXBean CPU = java.lang.management.ManagementFactory.getThreadMXBean();
    /** 补铺不通知邻格重算形状（路面、半砖、清树都不需要），省掉连锁更新。 */
    static final int FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;

    /** 排在补铺里的一件活：一条路在一块区块里的路面，或一座桥。 */
    interface Work {
        String name();

        Route route();

        /** 下一份属于哪一段（按段估耗时）。 */
        int stage();

        /** 要写的区块都还载入着。 */
        boolean loaded(ServerLevel level);

        /** 做一份；整件做完返回 true。 */
        boolean step(ServerLevel level);

        /** 做完记账；存档有变化返回 true。 */
        boolean finished(RoadStats stats);
    }

    private final Deque<Work> queue = new ArrayDeque<>();
    private final Set<String> queued = new HashSet<>();
    private final RoadStats stats;
    /**
     * 下一份的估计耗时，量地面、铺路面、立牌、落路亭各记各的：取最近几份里慢的那份（慢慢衰减的最大值），不取平均。
     * 合在一起记的话，上百格便宜的活会把估计磨得很小，接着一份重的就顶出预算。开头按半刻预算估。
     */
    private final double[] estimates = new double[Paver.Job.STAGES + BridgeJob.STAGES];

    Backfill(RoadStats stats) {
        this.stats = stats;
        java.util.Arrays.fill(estimates, BUDGET_NANOS / 2.0);
    }

    void offer(RoadIndex.Entry entry, long chunk) {
        if (!entry.route().paved.contains(chunk) && queued.add(entry.route().id + "@" + chunk)) {
            queue.add(new Paver.Job(entry.route(), chunk));
        }
    }

    /** 排一座桥；桥位的区块已经全载入才排。 */
    void offer(String key, java.util.function.Supplier<BridgeJob> job) {
        if (queued.add(key)) {
            queue.add(job.get());
        }
    }

    boolean queued(String key) {
        return queued.contains(key);
    }

    int pending() {
        return queue.size();
    }

    void tick(ServerLevel level, RoadIndex index) {
        if (queue.isEmpty()) {
            return;
        }
        long started = System.nanoTime();
        long cpuStarted = CPU.getCurrentThreadCpuTime();
        int slices = 0;
        long sliceNanos = 0;
        long worst = 0;
        int worstStage = 0;
        // 上一份的收尾时刻就是这一份的开头：一份只读一次 CPU 时钟（读一次要半微秒多，一刻上百份）。
        long cpuMark = cpuStarted;
        while (!queue.isEmpty()) {
            long iterStarted = System.nanoTime();
            Work job = queue.peek();
            int stage = job.stage();
            if (iterStarted - started + estimates[stage] > PLAN_NANOS) {
                if (slices == 0) {
                    // 一刻刚开头就排不下（多半是偶发的卡顿、GC 把估计拉高了）：这一刻不做，估计减半，几刻后必定再试一份；
                    // 不然估计只在做了以后才更新，会永远卡在这里一份也不做。
                    estimates[stage] /= 2;
                }
                break;
            }
            if (!job.loaded(level)) {
                // 区块卸了：丢掉，下次载入时再排上。
                finish(job);
                continue;
            }
            boolean done = job.step(level);
            if (done) {
                finish(job);
                if (job.finished(stats)) {
                    RoadIndex.Entry entry = index.byId(job.route().id);
                    if (entry != null) {
                        entry.owner().setDirty();
                    }
                }
            }
            // 一份从头算到尾（含查区块、收尾），不只算铺的那段。
            long cpuNow = CPU.getCurrentThreadCpuTime();
            long took = System.nanoTime() - iterStarted;
            long tookCpu = Math.max(0, cpuNow - cpuMark);
            cpuMark = cpuNow;
            slices++;
            sliceNanos += took;
            if (took > worst) {
                worst = took;
                worstStage = stage;
            }
            if (took > SLOW_SLICE_NANOS || tookCpu > SLOW_SLICE_NANOS) {
                // 慢的一份记下墙钟和 CPU：墙钟高 CPU 低是被别的进程、GC 抢了；CPU 也高才是这一份自己重。
                stats.slowSlice(new RoadStats.Slice(job.name(), Paver.Job.stageName(stage), took, tookCpu));
            }
            estimates[stage] = Math.max(took, DECAY * estimates[stage]);
        }
        stats.backfillTick(System.nanoTime() - started, Math.max(0, CPU.getCurrentThreadCpuTime() - cpuStarted), slices, sliceNanos,
                Paver.Job.stageName(worstStage), worst);
    }

    private void finish(Work job) {
        queue.poll();
        queued.remove(job.name());
    }
}
