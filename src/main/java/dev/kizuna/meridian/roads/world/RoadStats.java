package dev.kizuna.meridian.roads.world;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/** 耗时统计（只在内存里）：规划、生成时铺、补铺。调试命令和测试读。 */
public final class RoadStats {
    public final AtomicLong planNanos = new AtomicLong();
    public final AtomicLong forecastNanos = new AtomicLong();
    public final AtomicLong terrainNanos = new AtomicLong();
    public final AtomicLong terrainSamples = new AtomicLong();
    public final AtomicLong regionsPlanned = new AtomicLong();
    public final AtomicLong routesPlanned = new AtomicLong();
    /** 寻路超限、换贪心系数重找的次数。 */
    public final AtomicLong routesRetried = new AtomicLong();
    /** 平滑后压到房子、退回格点折线（或再离远些重找）的路数。 */
    public final AtomicLong routesUnsmoothed = new AtomicLong();
    public final AtomicLong generatedChunks = new AtomicLong();
    public final AtomicLong generatedNanos = new AtomicLong();
    public final AtomicLong backfilledChunks = new AtomicLong();
    public final AtomicLong backfillNanos = new AtomicLong();
    public final AtomicLong backfillTicks = new AtomicLong();
    public final AtomicLong slowestBackfillTick = new AtomicLong();
    public final AtomicLong overBudgetTicks = new AtomicLong();
    /** 补铺这一刻主线程实际用掉的 CPU 时间（不算被别的进程抢走、GC 停顿的墙钟）；最慢一刻。 */
    public final AtomicLong backfillCpuNanos = new AtomicLong();
    public final AtomicLong slowestBackfillCpu = new AtomicLong();
    /** 按主线程 CPU 时间算超出 2 ms 的补铺刻。 */
    public final AtomicLong overBudgetCpuTicks = new AtomicLong();

    /** 补铺最慢那一刻做了几份、这几份一共多久：和整刻的差就是份外的开销。 */
    public final AtomicLong slowestTickSlices = new AtomicLong();
    public final AtomicLong slowestTickSliceNanos = new AtomicLong();
    /** 最慢那一刻里最重的一份：哪一段、多久。 */
    public volatile String slowestTickWorstStage = "";
    public final AtomicLong slowestTickWorstNanos = new AtomicLong();
    /** 慢的几份，只留头 {@link #SLOW_KEPT} 份。 */
    public final List<Slice> slowSlices = new CopyOnWriteArrayList<>();
    private static final int SLOW_KEPT = 32;

    /** 放好的桥（含码头）座数、因为桥位上有别的东西没放的座数。 */
    public final AtomicLong bridgeNanos = new AtomicLong();
    public final AtomicLong bridgesBuilt = new AtomicLong();
    public final AtomicLong bridgesRefused = new AtomicLong();

    /** 补铺的一份：哪件活（路编号加区块或桥）、在做哪一段，墙钟和主线程 CPU 各多久。 */
    public record Slice(String work, String stage, long nanos, long cpuNanos) { }

    /** 墙钟超出预算的补铺刻，只留头 {@link #SLOW_KEPT} 刻。 */
    public final List<OverTick> overTicks = new CopyOnWriteArrayList<>();

    /** 超出预算的一刻：整刻墙钟和 CPU、做了几份、份内共多久、最重一份是哪一段、多久。 */
    public record OverTick(long nanos, long cpuNanos, int slices, long sliceNanos, String worstStage, long worstNanos) { }

    /**
     * 开服时把记账要用的类先载进来，返回用了多久：第一次记慢份、超时刻要现载 {@link Slice}、{@link OverTick}，
     * 落在补铺那一刻里就是一两毫秒，记账自己把这一刻顶出预算。
     */
    static long preload() {
        long started = System.nanoTime();
        RoadStats scratch = new RoadStats();
        scratch.slowSlice(new Slice("", Paver.Job.stageName(0), 0, 0));
        scratch.backfillTick(Backfill.BUDGET_NANOS + 1, 0, 0, 0, "", 0);
        return System.nanoTime() - started;
    }

    void slowSlice(Slice slice) {
        if (slowSlices.size() < SLOW_KEPT) {
            slowSlices.add(slice);
        }
    }

    void backfillTick(long nanos, long cpuNanos, int slices, long sliceNanos, String worstStage, long worstNanos) {
        if (nanos > slowestBackfillTick.get()) {
            slowestTickSlices.set(slices);
            slowestTickSliceNanos.set(sliceNanos);
            slowestTickWorstStage = worstStage;
            slowestTickWorstNanos.set(worstNanos);
        }
        backfillCpuNanos.addAndGet(cpuNanos);
        slowestBackfillCpu.accumulateAndGet(cpuNanos, Math::max);
        backfillNanos.addAndGet(nanos);
        backfillTicks.incrementAndGet();
        slowestBackfillTick.accumulateAndGet(nanos, Math::max);
        if (nanos > Backfill.BUDGET_NANOS) {
            overBudgetTicks.incrementAndGet();
            if (overTicks.size() < SLOW_KEPT) {
                overTicks.add(new OverTick(nanos, cpuNanos, slices, sliceNanos, worstStage, worstNanos));
            }
        }
        if (cpuNanos > Backfill.BUDGET_NANOS) {
            overBudgetCpuTicks.incrementAndGet();
        }
    }

    /** 只清补铺的耗时（块数不清）。 */
    public void resetBackfillTimes() {
        for (AtomicLong counter : new AtomicLong[] {backfillNanos, backfillTicks, slowestBackfillTick, overBudgetTicks,
                backfillCpuNanos, slowestBackfillCpu, overBudgetCpuTicks, slowestTickSlices, slowestTickSliceNanos,
                slowestTickWorstNanos}) {
            counter.set(0);
        }
        slowestTickWorstStage = "";
        slowSlices.clear();
        overTicks.clear();
    }

    public void reset() {
        resetBackfillTimes();
        for (AtomicLong counter : new AtomicLong[] {planNanos, forecastNanos, terrainNanos, terrainSamples, regionsPlanned,
                routesPlanned, routesRetried, routesUnsmoothed, generatedChunks, generatedNanos, backfilledChunks}) {
            counter.set(0);
        }
    }
}
