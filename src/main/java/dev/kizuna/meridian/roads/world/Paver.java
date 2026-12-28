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
 * 过窄水（水面不超过 {@link #STEPPING} 格）在中心线放踏石；更宽的水等桥；规划时没料到的水面整幅架石板，路不断。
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
    static final int[][] SIDES = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

    private Paver() { }

    /** 世界生成时：这一块里这条路的活一次做完。 */
    static void wholeChunk(WorldGenLevel level, Route route, long chunk) {
        Job job = new Job(route, chunk);
        while (!job.step(level, Block.UPDATE_CLIENTS, Integer.MAX_VALUE)) {
            // 一份接一份，直到做完。
        }
    }

    /** 一条路在一块区块里的活，可以分几份做。 */
    static final class Job implements Backfill.Work {
        /** 量地面、铺路面、立牌、落路亭四段。 */
        static final int STAGES = 4;
        final Route route;
        final long chunk;
        private List<Raster.Cell> cells;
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
        }

        /** 做至多 budget 格（量地面、铺路面），或立一块牌，或落一份路亭；做完返回 true。 */
        boolean step(WorldGenLevel level, int flags, int budget) {
            // 剧情占地和起点村钟旁：每份取最新的快照（补铺排队时还没登记的，开铺时登记了也要让开）。
            Roads roads = Roads.current();
            Keepout.Snapshot keep = roads == null ? Keepout.Snapshot.EMPTY : roads.keepout();
            if (cells == null) {
                // 让给桥的那几段不铺，等桥来接。开铺时才看：排着队的时候桥可能已经定了不放。
                cells = route.cells().getOrDefault(chunk, List.of()).stream()
                        .filter(cell -> !route.yielded(cell.along())).toList();
            }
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
                        ground = decked(level, route, cells, filled(cells, measured), measured, false);
                        next = 0;
                        stage = 1;
                    }
                }
                case 1 -> {
                    int end = Math.min(cells.size(), next + budget);
                    for (int i = next; i < end; i++) {
                        cell(level, route, cells.get(i), ground, flags, keep, structures, false);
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
                        if (!kept(route, keep, sign.x(), sign.z()) && !kept(route, keep, sign.postX(), sign.postZ())
                                && (roads == null || roads.index.at(chunk).stream().noneMatch(entry ->
                                entry.route().bridging(sign.x(), sign.z()) || entry.route().bridging(sign.postX(), sign.postZ())))) {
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

        @Override
        public String name() {
            return route.id + "@" + chunk;
        }

        @Override
        public Route route() {
            return route;
        }

        @Override
        public boolean loaded(ServerLevel level) {
            return level.getChunkSource().getChunkNow(Raster.chunkX(chunk), Raster.chunkZ(chunk)) != null;
        }

        @Override
        public boolean step(ServerLevel level) {
            return step(level, Backfill.FLAGS, SLICE);
        }

        @Override
        public boolean finished(RoadStats stats) {
            if (!route.paved.add(chunk)) {
                return false;
            }
            stats.backfilledChunks.incrementAndGet();
            return true;
        }

        /** 下一份做哪一段，0 到 {@link #STAGES} - 1（补铺按段估耗时）。 */
        @Override
        public int stage() {
            return Math.min(stage, STAGES - 1);
        }

        static String stageName(int stage) {
            return switch (stage) {
                case 0 -> "量地面";
                case 1 -> "铺路面";
                case 2 -> "立牌";
                case 3 -> "路亭";
                default -> BridgeJob.stageName(stage - STAGES);
            };
        }
    }

    /** 量好的各格原地面，垫平小坑以后的高度（铺之前量一遍，小坑和半砖都按它判）。 */
    static Map<Long, Integer> filled(List<Raster.Cell> cells, Map<Long, Integer> found) {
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

    /**
     * 规划时没料到的水（真地形和规划的差一两格，岸边整段都可能是水）整幅铺过去，在 heights 里记下铺在哪一层：
     * 一格深、挨着一样高的路面的垫实在水面那一层，别的架石板，高水面一格，底下的水不动。
     * @param scarce 规划里说有水的格子也这样铺（桥位上水太少、桥不放时）
     */
    static Map<Long, Integer> decked(WorldGenLevel level, Route route, List<Raster.Cell> cells, Map<Long, Integer> heights,
                                     Map<Long, Integer> measured, boolean scarce) {
        Map<Long, Integer> made = new HashMap<>(heights);
        Map<Long, Boolean> wet = new HashMap<>();
        boolean decked = false;
        for (Raster.Cell cell : cells) {
            wet.put(key(cell.x(), cell.z()), wet(level.getBlockState(new BlockPos(cell.x(), measured.get(key(cell.x(), cell.z())), cell.z()))));
        }
        for (Raster.Cell cell : cells) {
            long key = key(cell.x(), cell.z());
            if (!wet.get(key) || !unforeseen(route, cell, scarce)) {
                continue;
            }
            int surface = measured.get(key);
            boolean beside = false;
            for (int[] side : SIDES) {
                long other = key(cell.x() + side[0], cell.z() + side[1]);
                beside |= Boolean.FALSE.equals(wet.get(other)) && measured.get(other) <= surface;
            }
            made.put(key, beside && shallow(level, cell.x(), surface, cell.z()) ? surface : surface + 1);
            decked = true;
        }
        // 架高以后，夹在石板中间的矮格成了小坑，再垫一遍；没架过的不动。
        return decked ? filled(cells, made) : made;
    }

    /** 这一格的水要不要整幅铺过去；软地带里照旧只放踏石。 */
    private static boolean unforeseen(Route route, Raster.Cell cell, boolean scarce) {
        return (scarce || route.crossingWidth(cell.along()) == 0) && !route.soft(cell.x(), cell.z());
    }

    private static boolean wet(BlockState state) {
        return !state.getFluidState().isEmpty() || state.is(BlockTags.ICE);
    }

    private static boolean shallow(WorldGenLevel level, int x, int surface, int z) {
        return level.getBlockState(new BlockPos(x, surface - 1, z)).getFluidState().isEmpty();
    }

    /** 架在水面上的石板：平石、安山岩、苔石混着来，按坐标定；上半砖，板面和满格一样高。 */
    static BlockState plank(int x, int z) {
        int roll = hash(x, z) % 10;
        Block block = roll < 5 ? Blocks.STONE_SLAB : roll < 8 ? Blocks.ANDESITE_SLAB : Blocks.MOSSY_COBBLESTONE_SLAB;
        return block.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.TOP);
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

    static void cell(WorldGenLevel level, Route route, Raster.Cell cell, Map<Long, Integer> grounds, int flags,
                             Keepout.Snapshot keep, List<BoundingBox> structures, boolean scarce) {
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
        if (wet(state) && unforeseen(route, cell, scarce)) {
            BlockPos at = new BlockPos(x, y, z);
            level.setBlock(at, y > original ? plank(x, z) : stone(x, z), flags);
            clearAbove(level, at, flags);
            step(level, route, x, y, z, grounds, flags);
            return;
        }
        if (wet(state)) {
            // 过水：窄水在中心线放踏石，宽水留给桥。
            // 软地带里规划时没见到的水（湖、水坑）不知道多宽，只在一格深时当窄水。
            int width = route.crossingWidth(cell.along());
            boolean narrow = width == 0 ? shallow(level, x, original, z) : width <= STEPPING;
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
        if (!soft) {
            step(level, route, x, y, z, grounds, flags);
        }
    }

    /** 半砖：四邻里有路面高出一格的，这格上面补半砖。 */
    private static void step(WorldGenLevel level, Route route, int x, int y, int z, Map<Long, Integer> grounds, int flags) {
        BlockPos at = new BlockPos(x, y, z);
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
        if (chunk == Raster.chunk(x >> 4, z >> 4) || !present(level, nx >> 4, nz >> 4)
                || route.cells().getOrDefault(chunk, List.of()).stream().noneMatch(cell -> cell.x() == nx && cell.z() == nz)) {
            return null;
        }
        return ground(level, nx, nz);
    }

    /** 区块真的在内存里了。补铺时不能问 hasChunk：区块刚排上队、还没载完它就答在，接着去量高会当场把它载进来。 */
    private static boolean present(WorldGenLevel level, int x, int z) {
        return level instanceof ServerLevel server ? server.getChunkSource().getChunkNow(x, z) != null : level.hasChunk(x, z);
    }

    /** 原地面：从地表往下，穿过空气、草花、树叶树干和路上的半砖，第一格别的方块；有水的地方是水面那一格。 */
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

    /**
     * 草花、雪层、树苗、树叶、树干：路面上方清掉的东西，找地面时穿过去。
     * 水和水草不算：原版的「可替换」里有水，算进来路就会铺到河底，还把上面的水清掉（0.1.1 就是这样）。
     */
    static boolean vegetation(BlockState state) {
        if (!state.getFluidState().isEmpty() && !state.is(BlockTags.LEAVES)) {
            return false;
        }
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

    static boolean ownSlab(BlockState state) {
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
    static BlockState surface(WorldGenLevel level, RoadKind kind, BlockPos at, boolean soft) {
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

    static BlockState slab(int x, int z) {
        Block block = hash(x, z) % 10 < 7 ? Blocks.COBBLESTONE_SLAB : Blocks.MOSSY_COBBLESTONE_SLAB;
        return block.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.BOTTOM);
    }

    private static BlockState stone(int x, int z) {
        return hash(x, z) % 2 == 0 ? Blocks.MOSSY_COBBLESTONE.defaultBlockState() : Blocks.COBBLESTONE.defaultBlockState();
    }

    /** 路面上方：头顶几格里的草花树木清掉；碰上树干就顺着往上把整棵树干和贴着它的树叶清掉。 */
    static void clearAbove(WorldGenLevel level, BlockPos at, int flags) {
        clearAbove(level, at, flags, 1, TRUNK);
    }

    /**
     * 同上，分几回清：从上方第 from 格起，清掉 most 格就停。返回下回从第几格接着清，清完了是 0。
     * 过了 {@link #HEADROOM} 还要接着清的必定是树，所以只在那以上停，不用另记清没清到树干。
     */
    static int clearAbove(WorldGenLevel level, BlockPos at, int flags, int from, int most) {
        BlockPos.MutableBlockPos above = at.mutable();
        boolean trunk = from > HEADROOM;
        int cleared = 0;
        for (int i = from; i <= TRUNK; i++) {
            if (i > HEADROOM && cleared >= most) {
                return trunk ? i : 0;
            }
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
                return 0;
            }
            trunk |= state.is(BlockTags.LOGS);
            level.setBlock(above, Blocks.AIR.defaultBlockState(), flags);
            cleared++;
        }
        return 0;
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
                    int bed = ground(level, x, z);
                    while (bed > level.getMinY() && !level.getFluidState(new BlockPos(x, bed, z)).isEmpty()) {
                        bed--;
                    }
                    for (int y = bed + 1; y < floor; y++) {
                        level.setBlock(new BlockPos(x, y, z), Blocks.DIRT.defaultBlockState(), flags);
                    }
                    for (int y = floor; y <= box.maxY(); y++) {
                        BlockPos at = new BlockPos(x, y, z);
                        BlockState state = level.getBlockState(at);
                        if (!state.isAir() && (vegetation(state) || natural(state) || !state.getFluidState().isEmpty())) {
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

    static long key(int x, int z) {
        return ((long) x << 32) ^ (z & 0xffffffffL);
    }

    static int hash(int x, int z) {
        int h = x * 0x45d9f3b ^ z * 0x119de1f3;
        h ^= h >>> 16;
        h *= 0x7feb352d;
        h ^= h >>> 15;
        return h & 0x7fffffff;
    }
}
