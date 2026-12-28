package dev.kizuna.meridian.roads.world;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * 路和桥开出来以后悬着的树：树干叫路砍断了，剩下的横枝和树冠还挂在半空。从桥头那几列找起，连着的原木没有一根落地的整片清掉；
 * 再清离剩下的原木太远的树叶（和原版枯叶同一个算法），旁边还站着的树一格不动。
 *
 * <p>分份做，一份只看几格。只碰已经载入的区块：够到没载入的区块，就当那边还连着，不清。
 */
final class Loose {
    /** 哪些格子不算树、哪些列不许动。 */
    interface Bounds {
        /** 桥、路亭自己的木头：当它不在，既不清，也撑不住树枝树叶。 */
        boolean aside(int x, int y, int z);

        /** 剧情占地、别的建筑、玩家待过的区块：不清，连着它的也不清。 */
        boolean shut(ServerLevel level, int x, int z);
    }

    private static final int SCAN = 0;
    private static final int LOGS = 1;
    private static final int FELL = 2;
    private static final int SPREAD = 3;
    private static final int HOLD = 4;
    private static final int CLEAR = 5;
    /** 一列从树顶往下最多看几格。 */
    private static final int TALL = 40;
    /** 连着的原木多过这么多就不认是一棵树，不清。 */
    private static final int MOST = 400;
    /** 树叶离原木最远几格还活着（原版）。 */
    private static final int ALIVE = 6;
    /** 一份看几根原木、几片树叶、动几格。 */
    private static final int LOGS_A_SLICE = 3;
    private static final int LEAVES_A_SLICE = 10;
    private static final int BLOCKS_A_SLICE = 3;

    private final Bounds bounds;
    private final List<int[]> columns;
    private int stage;
    private int next;
    /** 看见的原木，等着查连不连地。 */
    private final LongArrayFIFOQueue seen = new LongArrayFIFOQueue();
    /** 正在查的这一片，和其中还没看过四周的。 */
    private final LongOpenHashSet part = new LongOpenHashSet();
    private final LongArrayFIFOQueue open = new LongArrayFIFOQueue();
    /** 查过、站得住的。 */
    private final LongOpenHashSet standing = new LongOpenHashSet();
    private final LongArrayList doomed = new LongArrayList();
    /** 树叶离桥头那几列（或清掉的原木）几格，离剩下的原木几格。 */
    private final Long2IntOpenHashMap reach = new Long2IntOpenHashMap();
    private final Long2IntOpenHashMap held = new Long2IntOpenHashMap();
    private final LongArrayFIFOQueue spreading = new LongArrayFIFOQueue();
    private final LongArrayFIFOQueue holding = new LongArrayFIFOQueue();
    private final BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();

    Loose(Bounds bounds, List<int[]> columns) {
        this.bounds = bounds;
        this.columns = columns;
    }

    /** 做一份；全部做完返回 true。 */
    boolean step(ServerLevel level) {
        switch (stage) {
            case SCAN -> {
                if (next < columns.size()) {
                    int[] column = columns.get(next++);
                    scan(level, column[0], column[1]);
                } else {
                    stage = LOGS;
                }
            }
            case LOGS -> logs(level);
            case FELL -> {
                for (int i = 0; i < BLOCKS_A_SLICE && next < doomed.size(); i++) {
                    long pos = doomed.getLong(next++);
                    if (drop(level, pos)) {
                        for (Direction side : Direction.values()) {
                            leaf(level, BlockPos.offset(pos, side), 0);
                        }
                    }
                }
                if (next >= doomed.size()) {
                    doomed.clear();
                    stage = LOGS;
                }
            }
            case SPREAD -> spread(level);
            case HOLD -> hold();
            default -> {
                for (int i = 0; i < BLOCKS_A_SLICE && next < doomed.size(); i++) {
                    drop(level, doomed.getLong(next++));
                }
                return next >= doomed.size();
            }
        }
        return false;
    }

    /** 不载入区块；没载入为 null。 */
    private static BlockState read(ServerLevel level, long pos) {
        int x = BlockPos.getX(pos);
        int z = BlockPos.getZ(pos);
        LevelChunk chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
        return chunk == null ? null : chunk.getBlockState(new BlockPos(x, BlockPos.getY(pos), z));
    }

    private boolean aside(long pos) {
        return bounds.aside(BlockPos.getX(pos), BlockPos.getY(pos), BlockPos.getZ(pos));
    }

    /** 这一列从最高处往下，到地面为止，记下原木和树叶。 */
    private void scan(ServerLevel level, int x, int z) {
        LevelChunk chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
        if (chunk == null) {
            return;
        }
        int top = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, x & 15, z & 15);
        for (int y = top; y > top - TALL; y--) {
            BlockState state = chunk.getBlockState(at.set(x, y, z));
            if (state.isAir() || bounds.aside(x, y, z)) {
                continue;
            }
            if (state.is(BlockTags.LOGS)) {
                seen.enqueue(at.asLong());
            } else if (state.is(BlockTags.LEAVES)) {
                leaf(level, at.asLong(), 0);
            } else if (!Paver.vegetation(state) && !hanging(state)) {
                return;
            }
        }
    }

    private void logs(ServerLevel level) {
        if (part.isEmpty()) {
            for (int i = 0; i < 2 * LEAVES_A_SLICE; i++) {
                if (seen.isEmpty()) {
                    stage = SPREAD;
                    return;
                }
                long pos = seen.dequeueLong();
                BlockState state = standing.contains(pos) ? null : read(level, pos);
                if (state != null && BridgeJob.tree(state)) {
                    part.add(pos);
                    open.enqueue(pos);
                    return;
                }
            }
            return;
        }
        boolean stands = false;
        for (int i = 0; i < LOGS_A_SLICE && !open.isEmpty() && !stands; i++) {
            stands = stands(level, open.dequeueLong());
        }
        if (stands) {
            standing.addAll(part);
            part.clear();
            open.clear();
        } else if (open.isEmpty()) {
            doomed.addAll(part);
            part.clear();
            next = 0;
            stage = FELL;
        }
    }

    /** 这根原木落不落地、连不连着站得住的；都不是就把挨着的原木收进来接着查。 */
    private boolean stands(ServerLevel level, long pos) {
        if (bounds.shut(level, BlockPos.getX(pos), BlockPos.getZ(pos))) {
            return true;
        }
        long under = BlockPos.offset(pos, Direction.DOWN);
        BlockState below = read(level, under);
        if (below == null || footing(below) && !aside(under)) {
            return true;
        }
        for (int dx = -1; dx <= 1; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
                for (int dz = -1; dz <= 1; dz++) {
                    long beside = BlockPos.offset(pos, dx, dy, dz);
                    if (beside == pos || part.contains(beside)) {
                        continue;
                    }
                    BlockState state = read(level, beside);
                    if (state == null) {
                        return true;
                    }
                    if (!state.is(BlockTags.LOGS) || aside(beside)) {
                        continue;
                    }
                    // 挨着去过皮的木头：有人在这儿盖过东西。
                    if (standing.contains(beside) || !BridgeJob.tree(state) || part.size() >= MOST) {
                        return true;
                    }
                    part.add(beside);
                    open.enqueue(beside);
                }
            }
        }
        return false;
    }

    private static boolean footing(BlockState state) {
        return state.is(Blocks.MANGROVE_ROOTS) || state.is(Blocks.MUDDY_MANGROVE_ROOTS)
                || !state.isAir() && state.getFluidState().isEmpty() && !Paver.vegetation(state) && !hanging(state);
    }

    /** 记一片野生的树叶：离起头的地方 far 格。 */
    private void leaf(ServerLevel level, long pos, int far) {
        if (reach.containsKey(pos)) {
            return;
        }
        BlockState state = read(level, pos);
        if (state != null && state.is(BlockTags.LEAVES) && BridgeJob.tree(state) && !aside(pos)) {
            reach.put(pos, far);
            spreading.enqueue(pos);
        }
    }

    /** 顺着树叶往外摸，碰到原木的记下来。要清的只有 {@link #ALIVE} 格以内的，再远一倍是为了看清它们连着谁。 */
    private void spread(ServerLevel level) {
        for (int i = 0; i < LEAVES_A_SLICE; i++) {
            if (spreading.isEmpty()) {
                stage = HOLD;
                return;
            }
            long pos = spreading.dequeueLong();
            int far = reach.get(pos);
            for (Direction side : Direction.values()) {
                long beside = BlockPos.offset(pos, side);
                BlockState state = read(level, beside);
                if (state == null || state.is(BlockTags.LOGS) && !aside(beside)) {
                    if (held.putIfAbsent(pos, 1) == 0) {
                        holding.enqueue(pos);
                    }
                } else if (far < 2 * ALIVE && state.is(BlockTags.LEAVES)) {
                    leaf(level, beside, far + 1);
                }
            }
        }
    }

    private void hold() {
        for (int i = 0; i < 4 * LEAVES_A_SLICE; i++) {
            if (holding.isEmpty()) {
                reach.long2IntEntrySet().fastForEach(entry -> {
                    if (entry.getIntValue() <= ALIVE && !held.containsKey(entry.getLongKey())) {
                        doomed.add(entry.getLongKey());
                    }
                });
                next = 0;
                stage = CLEAR;
                return;
            }
            long pos = holding.dequeueLong();
            int far = held.get(pos);
            for (Direction side : Direction.values()) {
                long beside = BlockPos.offset(pos, side);
                if (far < ALIVE && reach.containsKey(beside) && held.putIfAbsent(beside, far + 1) == 0) {
                    holding.enqueue(beside);
                }
            }
        }
    }

    /** 清掉一格树，挂在它上面、压在它上面的藤和雪一起清。没清成返回 false。 */
    private boolean drop(ServerLevel level, long pos) {
        BlockState state = read(level, pos);
        if (state == null || !BridgeJob.tree(state) || bounds.shut(level, BlockPos.getX(pos), BlockPos.getZ(pos))) {
            return false;
        }
        BridgeJob.fell(level, BlockPos.of(pos), state);
        for (Direction side : Direction.values()) {
            shed(level, BlockPos.offset(pos, side));
        }
        return true;
    }

    private void shed(ServerLevel level, long from) {
        // 藤挂不挂得住要看四边，四边有没载入的就不动。
        for (Direction side : Direction.Plane.HORIZONTAL) {
            if (read(level, BlockPos.offset(from, side)) == null) {
                return;
            }
        }
        if (bounds.shut(level, BlockPos.getX(from), BlockPos.getZ(from))) {
            return;
        }
        BlockPos.MutableBlockPos hung = BlockPos.of(from).mutable();
        for (int i = 0; i < TALL; i++) {
            BlockState state = level.getBlockState(hung);
            if (!hanging(state) || state.canSurvive(level, hung)) {
                return;
            }
            level.setBlock(hung, Blocks.AIR.defaultBlockState(), Backfill.FLAGS);
            hung.move(Direction.DOWN);
        }
    }

    private static boolean hanging(BlockState state) {
        return state.is(Blocks.VINE) || state.is(Blocks.COCOA) || state.is(Blocks.PALE_HANGING_MOSS) || state.is(Blocks.SNOW)
                || state.is(Blocks.BEE_NEST);
    }
}
