package dev.kizuna.meridian.roads.world;

import dev.kizuna.meridian.roads.plan.Raster;
import dev.kizuna.meridian.roads.plan.Rect;
import dev.kizuna.meridian.roads.plan.RoadKind;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.ProblemReporter;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StandingSignBlock;
import net.minecraft.world.level.block.WallSignBlock;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignText;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;

/**
 * 把一条路落在一块区块里：只写这一块，不跨块。世界生成的装饰阶段整块一次铺完；补铺按份铺，每份几格，主线程看表。
 *
 * <p>顺地形：路面就是原地面那一层，换成路的材料；只把夹在两边路面之间、低一两格的小坑垫平（不填谷）。
 * 坡上相邻两格差一格时，低的那格上面补一块半砖。路面上的草花、树干树叶清掉。原地面不是天然方块（房子、村里的街）的格子不铺。
 * 过窄水（水面不超过 {@link #STEPPING} 格）在中心线放踏石；更宽的水等桥。
 */
public final class Paver {
    /** 水面不超过这么宽，放踏石。 */
    static final int STEPPING = 4;
    /** 小坑最多垫几格。 */
    private static final int FILL = 2;
    /** 找地面时从地表往下最多看几格（穿过树冠）。 */
    private static final int SCAN = 40;
    /** 路面上方清几格。 */
    private static final int HEADROOM = 4;
    /** 清树干时往上最多几格。 */
    private static final int TRUNK = 32;
    /** 补铺时一份铺几格路面：一格一份，每格做完都看一眼表（冷启动没编译时一格可能上毫秒，八格一份会顶出整刻预算）。 */
    static final int SLICE = 1;
    /** 补铺时路亭一份落几层。 */
    private static final int LAYERS = 1;
    private static final int[][] SIDES = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

    private Paver() { }

    /** 世界生成时：这一块里这条路的活一次做完。 */
    static void wholeChunk(WorldGenLevel level, Route route, long chunk) {
        Job job = new Job(route, chunk);
        while (!job.step(level, Block.UPDATE_CLIENTS, Integer.MAX_VALUE)) {
            // 一份接一份，直到做完。
        }
    }

    /** 一条路在一块区块里的活，可以分几份做。 */
    static final class Job {
        /** 量地面、铺路面、立牌、落路亭四段。 */
        static final int STAGES = 4;
        final Route route;
        final long chunk;
        private final List<Raster.Cell> cells;
        private Map<Long, Integer> ground;
        private final Map<Long, Integer> measured = new HashMap<>();
        private List<Waysides.Sign> signs;
        private int next;
        private int stage;
        private int layer;
        /** 这块里原版结构各部件的包围盒，量地面那一段第一份现查。 */
        private List<BoundingBox> structures;

        Job(Route route, long chunk) {
            this.route = route;
            this.chunk = chunk;
            this.cells = route.cells().getOrDefault(chunk, List.of());
        }

        /** 做至多 budget 格（量地面、铺路面），或立一块牌，或落一份路亭；做完返回 true。 */
        boolean step(WorldGenLevel level, int flags, int budget) {
            // 剧情占地和起点村钟旁：每份取最新的快照（补铺排队时还没登记的，开铺时登记了也要让开）。
            Roads roads = Roads.current();
            Keepout.Snapshot keep = roads == null ? Keepout.Snapshot.EMPTY : roads.keepout();
            switch (stage) {
                case 0 -> {
                    // 先量这块里各格的原地面（分份量），量完再算垫坑。
                    if (structures == null) {
                        structures = Keepout.structures(level, chunk);
                    }
                    int end = Math.min(cells.size(), next + budget);
                    for (int i = next; i < end; i++) {
                        Raster.Cell cell = cells.get(i);
                        measured.put(key(cell.x(), cell.z()), ground(level, cell.x(), cell.z()));
                    }
                    next = end;
                    if (next >= cells.size()) {
                        ground = filled(cells, measured);
                        next = 0;
                        stage = 1;
                    }
                }
                case 1 -> {
                    int end = Math.min(cells.size(), next + budget);
                    for (int i = next; i < end; i++) {
                        cell(level, route, cells.get(i), ground, flags, keep, structures);
                    }
                    next = end;
                    if (next >= cells.size()) {
                        next = 0;
                        signs = route.signs().stream()
                                .filter(sign -> Raster.chunk(sign.x() >> 4, sign.z() >> 4) == chunk).toList();
                        stage = 2;
                    }
                }
                case 2 -> {
                    // 一份立一块牌。
                    if (next < signs.size()) {
                        Waysides.Sign sign = signs.get(next++);
                        if (!kept(route, keep, sign.x(), sign.z()) && !kept(route, keep, sign.postX(), sign.postZ())) {
                            post(level, sign, flags);
                        }
                    }
                    if (next >= signs.size()) {
                        stage = route.pavilion.isPresent() ? 3 : 4;
                    }
                }
                case 3 -> {
                    if (pavilionKept(route, keep) || pavilion(level, route, route.pavilion.orElseThrow(), chunk, layer, flags)) {
                        stage = 4;
                    }
                    layer += LAYERS;
                }
                default -> {
                    return true;
                }
            }
            return stage == 4;
        }

        /** 下一份做哪一段，0 到 {@link #STAGES} - 1（补铺按段估耗时）。 */
        int stage() {
            return Math.min(stage, STAGES - 1);
        }

        static String stageName(int stage) {
            return switch (stage) {
                case 0 -> "量地面";
                case 1 -> "铺路面";
                case 2 -> "立牌";
                default -> "路亭";
            };
        }
    }

    /** 量好的各格原地面，垫平小坑以后的高度（铺之前量一遍，小坑和半砖都按它判）。 */
    private static Map<Long, Integer> filled(List<Raster.Cell> cells, Map<Long, Integer> found) {
        // 垫小坑：比四邻里的路面都低、低得不多，垫到四邻里最低的那格。
        Map<Long, Integer> filled = new HashMap<>(found);
        for (Raster.Cell cell : cells) {
            int y = found.get(key(cell.x(), cell.z()));
            int lowest = Integer.MAX_VALUE;
            int neighbours = 0;
            for (int[] side : SIDES) {
                Integer other = found.get(key(cell.x() + side[0], cell.z() + side[1]));
                if (other != null) {
                    lowest = Math.min(lowest, other);
                    neighbours++;
                }
            }
            if (neighbours >= 2 && lowest > y && lowest - y <= FILL) {
                filled.put(key(cell.x(), cell.z()), lowest);
            }
        }
        return filled;
    }

    /** 牌立不立：剧情占地、起点村钟旁、软地带里都不立。 */
    private static boolean kept(Route route, Keepout.Snapshot keep, int x, int z) {
        return keep.blocks(x, z) || route.soft(x, z);
    }

    /** 路亭落不落：整座碰上剧情占地、起点村钟旁或软地带就整座不落（各块判得一样，不会落半座）。 */
    private static boolean pavilionKept(Route route, Keepout.Snapshot keep) {
        BoundingBox box = Waysides.pavilionBox(route.pavilion.orElseThrow());
        Rect area = new Rect(box.minX(), box.minZ(), box.maxX(), box.maxZ());
        return keep.blocks(area) || route.soft(area);
    }

    private static void cell(WorldGenLevel level, Route route, Raster.Cell cell, Map<Long, Integer> grounds, int flags,
                             Keepout.Snapshot keep, List<BoundingBox> structures) {
        int x = cell.x();
        int z = cell.z();
        if (keep.blocks(x, z)) {
            return;
        }
        int original = ground(level, x, z);
        if (Keepout.inStructure(structures, x, original, z)) {
            return;
        }
        boolean soft = route.soft(x, z);
        int y = grounds.get(key(x, z));
        BlockState state = level.getBlockState(new BlockPos(x, original, z));
        if (!state.getFluidState().isEmpty() || state.is(BlockTags.ICE)) {
            // 过水：窄水在中心线放踏石，宽水留给桥。
            // 规划时没见到的水（湖、水坑）不知道多宽，只在一格深时当窄水。
            int width = route.crossingWidth(cell.along());
            boolean shallow = level.getBlockState(new BlockPos(x, original - 1, z)).getFluidState().isEmpty();
            boolean narrow = width == 0 ? shallow : width <= STEPPING;
            if (narrow && cell.center()) {
                level.setBlock(new BlockPos(x, original, z), soft ? Blocks.MOSSY_COBBLESTONE.defaultBlockState() : stone(x, z), flags);
            }
            return;
        }
        if (!natural(state)) {
            return;
        }
        for (int fill = original + 1; fill < y; fill++) {
            level.setBlock(new BlockPos(x, fill, z), Blocks.DIRT.defaultBlockState(), flags);
        }
        BlockPos at = new BlockPos(x, y, z);
        level.setBlock(at, surface(level, route.kind, at, soft), flags);
        clearAbove(level, at, flags);
        if (soft) {
            return;
        }
        // 半砖：四邻里有路面高出一格的，这格上面补半砖。
        for (int[] side : SIDES) {
            Integer other = grounds.get(key(x + side[0], z + side[1]));
            if (other == null) {
                other = beyond(level, route, x, z, x + side[0], z + side[1]);
            }
            if (other != null && other == y + 1 && level.getBlockState(at.above()).isAir()) {
                level.setBlock(at.above(), slab(x, z), flags);
                break;
            }
        }
    }

    /**
     * 邻块里挨着的那格路面的高：是这条路的路面、邻块也已经在了才看（只读，补铺时不去加载区块），否则为空。
     * 不看的话，坡正好跨在区块边上时低的那格不补半砖，高的那格有半砖，一步就高过 1 格、走不上去。
     */
    private static Integer beyond(WorldGenLevel level, Route route, int x, int z, int nx, int nz) {
        long chunk = Raster.chunk(nx >> 4, nz >> 4);
        if (chunk == Raster.chunk(x >> 4, z >> 4) || !level.hasChunk(nx >> 4, nz >> 4)
                || route.cells().getOrDefault(chunk, List.of()).stream().noneMatch(cell -> cell.x() == nx && cell.z() == nz)) {
            return null;
        }
        return ground(level, nx, nz);
    }

    /** 原地面：从地表往下，穿过空气、草花、树叶树干和路上的半砖，第一格别的方块。 */
    static int ground(WorldGenLevel level, int x, int z) {
        int top = level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z) - 1;
        BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos(x, top, z);
        for (int i = 0; i < SCAN; i++) {
            BlockState state = level.getBlockState(at);
            if (!(state.isAir() || vegetation(state) || ownSlab(state))) {
                return at.getY();
            }
            at.move(0, -1, 0);
        }
        return at.getY();
    }

    /** 草花、雪层、树苗、树叶、树干：路面上方清掉的东西，找地面时穿过去。 */
    static boolean vegetation(BlockState state) {
        return state.is(BlockTags.REPLACEABLE) || state.is(BlockTags.REPLACEABLE_BY_TREES) || state.is(BlockTags.FLOWERS)
                || state.getBlock() instanceof net.minecraft.world.level.block.SaplingBlock || state.is(BlockTags.LEAVES) || state.is(BlockTags.LOGS)
                || state.is(Blocks.SWEET_BERRY_BUSH) || state.is(Blocks.BROWN_MUSHROOM) || state.is(Blocks.RED_MUSHROOM)
                || state.is(Blocks.SNOW);
    }

    /** 天然地面：可以换成路面的。路自己的材料也算，重铺一遍结果不变。 */
    static boolean natural(BlockState state) {
        return state.is(BlockTags.SUBSTRATE_OVERWORLD) || state.is(BlockTags.DIRT) || state.is(BlockTags.SAND)
                || state.is(BlockTags.BASE_STONE_OVERWORLD) || state.is(BlockTags.TERRACOTTA) || state.is(Blocks.GRAVEL)
                || state.is(Blocks.SNOW_BLOCK) || state.is(Blocks.CLAY) || state.is(Blocks.SANDSTONE)
                || state.is(Blocks.RED_SANDSTONE) || state.is(Blocks.COARSE_DIRT) || state.is(Blocks.PODZOL)
                || state.is(Blocks.MYCELIUM) || state.is(Blocks.MUD) || state.is(Blocks.MOSS_BLOCK);
    }

    private static boolean ownSlab(BlockState state) {
        return (state.is(Blocks.COBBLESTONE_SLAB) || state.is(Blocks.MOSSY_COBBLESTONE_SLAB))
                && state.getValue(SlabBlock.TYPE) == SlabType.BOTTOM;
    }

    /** 官道的路面材料（按坐标定，和铺路铺的一模一样）：聚落自己铺的大街、城门口拿它接官道。下面那格要先放好。 */
    public static BlockState trunkSurface(WorldGenLevel level, BlockPos at) {
        return surface(level, RoadKind.TRUNK, at, false);
    }

    /**
     * 路面材料：官道碎石掺砂土、少量圆石；小路是土径掺砂土。按坐标定，重铺不变。
     * 软地带里不用圆石和土径（剧情论剑观武台定址时把它们当成「有人盖过」）：官道换成苔石，小路换成砂土掺缠根泥土。
     */
    private static BlockState surface(WorldGenLevel level, RoadKind kind, BlockPos at, boolean soft) {
        int roll = hash(at.getX(), at.getZ()) % 100;
        if (soft) {
            if (kind == RoadKind.TRUNK) {
                boolean solidBelow = level.getBlockState(at.below()).isSolid();
                if (roll < 50) {
                    return solidBelow ? Blocks.GRAVEL.defaultBlockState() : Blocks.MOSSY_COBBLESTONE.defaultBlockState();
                }
                return roll < 88 ? Blocks.COARSE_DIRT.defaultBlockState() : Blocks.MOSSY_COBBLESTONE.defaultBlockState();
            }
            return roll < 75 ? Blocks.COARSE_DIRT.defaultBlockState() : Blocks.ROOTED_DIRT.defaultBlockState();
        }
        if (kind == RoadKind.TRUNK) {
            boolean solidBelow = level.getBlockState(at.below()).isSolid();
            if (roll < 50) {
                return solidBelow ? Blocks.GRAVEL.defaultBlockState() : Blocks.COBBLESTONE.defaultBlockState();
            }
            if (roll < 82) {
                return Blocks.COARSE_DIRT.defaultBlockState();
            }
            return roll < 94 ? Blocks.COBBLESTONE.defaultBlockState() : Blocks.MOSSY_COBBLESTONE.defaultBlockState();
        }
        return roll < 75 ? Blocks.DIRT_PATH.defaultBlockState() : Blocks.COARSE_DIRT.defaultBlockState();
    }

    private static BlockState slab(int x, int z) {
        Block block = hash(x, z) % 10 < 7 ? Blocks.COBBLESTONE_SLAB : Blocks.MOSSY_COBBLESTONE_SLAB;
        return block.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.BOTTOM);
    }

    private static BlockState stone(int x, int z) {
        return hash(x, z) % 2 == 0 ? Blocks.MOSSY_COBBLESTONE.defaultBlockState() : Blocks.COBBLESTONE.defaultBlockState();
    }

    /** 路面上方：头顶几格里的草花树木清掉；碰上树干就顺着往上把整棵树干和贴着它的树叶清掉。 */
    private static void clearAbove(WorldGenLevel level, BlockPos at, int flags) {
        BlockPos.MutableBlockPos above = at.mutable();
        boolean trunk = false;
        for (int i = 1; i <= TRUNK; i++) {
            above.setY(at.getY() + i);
            BlockState state = level.getBlockState(above);
            boolean clear;
            if (i <= HEADROOM) {
                if (state.isAir()) {
                    continue;
                }
                clear = vegetation(state);
            } else {
                clear = trunk && (state.is(BlockTags.LOGS) || state.is(BlockTags.LEAVES));
            }
            if (!clear) {
                return;
            }
            trunk |= state.is(BlockTags.LOGS);
            level.setBlock(above, Blocks.AIR.defaultBlockState(), flags);
        }
    }

    /** 立路标：指路牌是地上一块云杉立牌，里程牌是一根两格高的剥皮橡木桩、桩上朝路钉一块橡木挂牌。 */
    private static void post(WorldGenLevel level, Waysides.Sign sign, int flags) {
        if (sign.kind() == Waysides.Kind.MILE) {
            mile(level, sign, flags);
            return;
        }
        int y = ground(level, sign.x(), sign.z());
        BlockPos below = new BlockPos(sign.x(), y, sign.z());
        if (!natural(level.getBlockState(below)) || !level.getBlockState(below.above()).canBeReplaced()) {
            return;
        }
        double yaw = Math.toDegrees(Math.atan2(sign.readerX() - sign.x(), sign.z() - sign.readerZ()));
        int rotation = Math.floorMod((int) Math.floor((yaw + 180) / 22.5 + 0.5), 16);
        BlockPos at = below.above();
        level.setBlock(at, Blocks.SPRUCE_SIGN.defaultBlockState().setValue(StandingSignBlock.ROTATION, rotation), flags);
        write(level, at, sign.lines(), false);
    }

    /** 桩到牌的水平方向；不是正好相邻一格就给 null。 */
    private static Direction side(int dx, int dz) {
        if (Math.abs(dx) + Math.abs(dz) != 1) {
            return null;
        }
        return dx > 0 ? Direction.EAST : dx < 0 ? Direction.WEST : dz > 0 ? Direction.SOUTH : Direction.NORTH;
    }

    /** 里程牌：桩立在天然地面上，两格高；挂牌在桩朝路那一面的上面一格。桩或牌的位置上有东西就不立。 */
    private static void mile(WorldGenLevel level, Waysides.Sign sign, int flags) {
        int y = ground(level, sign.postX(), sign.postZ());
        BlockPos base = new BlockPos(sign.postX(), y, sign.postZ());
        Direction facing = side(sign.x() - sign.postX(), sign.z() - sign.postZ());
        if (facing == null || !natural(level.getBlockState(base))) {
            return;
        }
        BlockPos post = base.above();
        BlockPos board = post.above().relative(facing);
        if (!level.getBlockState(post).canBeReplaced() || !level.getBlockState(post.above()).canBeReplaced()
                || !level.getBlockState(board).canBeReplaced()) {
            return;
        }
        BlockState log = Blocks.STRIPPED_OAK_LOG.defaultBlockState();
        level.setBlock(post, log, flags);
        level.setBlock(post.above(), log, flags);
        level.setBlock(board, Blocks.OAK_WALL_SIGN.defaultBlockState().setValue(WallSignBlock.FACING, facing), flags);
        write(level, board, sign.lines(), false);
    }

    /** 写告示牌正面；keepOriginal 时原来正面的字挪到背面。上蜡。 */
    static void write(WorldGenLevel level, BlockPos at, List<String> lines, boolean keepOriginal) {
        if (!(level.getBlockEntity(at) instanceof SignBlockEntity sign)) {
            return;
        }
        var original = sign.getFrontText();
        var front = original;
        var back = sign.getBackText();
        for (int i = 0; i < lines.size() && i < 4; i++) {
            front = front.setMessage(i, Component.literal(lines.get(i)));
            if (keepOriginal) {
                back = back.setMessage(i, original.getMessage(i, false));
            }
        }
        if (sign.getLevel() == null) {
            // 区块生成里方块实体还挂在半成品区块上、没有 level，setText/setWaxed 会去通知客户端而空指针；
            // 改走存档数据重载，效果相同，不发更新（区块还没给任何人看）。
            TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, level.registryAccess());
            sign.saveWithoutMetadata(out);
            out.store("front_text", SignText.DIRECT_CODEC, front);
            out.store("back_text", SignText.DIRECT_CODEC, back);
            out.putBoolean("is_waxed", true);
            sign.loadWithComponents(TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), out.buildResult()));
            sign.setChanged();
            return;
        }
        sign.setText(front, true /* front */);
        sign.setText(back, false /* front */);
        sign.setWaxed(true);
        sign.setChanged();
        if (level instanceof ServerLevel server) {
            BlockState state = server.getBlockState(at);
            server.sendBlockUpdated(at, state, state, Block.UPDATE_CLIENTS);
        }
    }

    /**
     * 路亭落在这一块里的部分，从第 fromLayer 层起落 {@link #LAYERS} 层；第 0 层先整地（地基下垫土、占地里的草木清掉）。
     * 落完最后一层、写好亭里告示牌返回 true。
     */
    private static boolean pavilion(WorldGenLevel level, Route route, Route.Pavilion pavilion, long chunk, int fromLayer,
                                    int flags) {
        var template = level.getLevel().getStructureManager().get(pavilion.template());
        if (template.isEmpty()) {
            return true;
        }
        BoundingBox box = Waysides.pavilionBox(pavilion);
        int cx = Raster.chunkX(chunk);
        int cz = Raster.chunkZ(chunk);
        int minX = Math.max(box.minX(), cx << 4);
        int maxX = Math.min(box.maxX(), (cx << 4) + 15);
        int minZ = Math.max(box.minZ(), cz << 4);
        int maxZ = Math.min(box.maxZ(), (cz << 4) + 15);
        if (minX > maxX || minZ > maxZ) {
            return true;
        }
        int floor = pavilion.origin().getY();
        if (fromLayer == 0) {
            for (int x = minX; x <= maxX; x++) {
                for (int z = minZ; z <= maxZ; z++) {
                    for (int y = ground(level, x, z) + 1; y < floor; y++) {
                        level.setBlock(new BlockPos(x, y, z), Blocks.DIRT.defaultBlockState(), flags);
                    }
                    for (int y = floor; y <= box.maxY(); y++) {
                        BlockPos at = new BlockPos(x, y, z);
                        BlockState state = level.getBlockState(at);
                        if (!state.isAir() && (vegetation(state) || natural(state))) {
                            level.setBlock(at, Blocks.AIR.defaultBlockState(), flags);
                        }
                    }
                }
            }
        }
        int toLayer = Math.min(box.maxY(), box.minY() + fromLayer + LAYERS - 1);
        BoundingBox slice = new BoundingBox(minX, box.minY() + fromLayer, minZ, maxX, toLayer, maxZ);
        StructurePlaceSettings settings = new StructurePlaceSettings().setRotation(pavilion.rotation()).setBoundingBox(slice)
                .setKnownShape(true).setIgnoreEntities(true);
        template.get().placeInWorld(level, pavilion.origin(), pavilion.origin(), settings, RandomSource.create(chunk), flags);
        if (toLayer < box.maxY()) {
            return false;
        }
        BlockPos sign = Waysides.pavilionSign(pavilion);
        if (slice.isInside(new BlockPos(sign.getX(), slice.minY(), sign.getZ()))) {
            write(level, sign, Waysides.pavilionLines(route, sign), true);
        }
        return true;
    }

    private static long key(int x, int z) {
        return ((long) x << 32) ^ (z & 0xffffffffL);
    }

    private static int hash(int x, int z) {
        int h = x * 0x45d9f3b ^ z * 0x119de1f3;
        h ^= h >>> 16;
        h *= 0x7feb352d;
        h ^= h >>> 15;
        return h & 0x7fffffff;
    }
}
