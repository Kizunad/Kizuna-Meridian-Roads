package dev.kizuna.meridian.roads.town;

import dev.kizuna.meridian.roads.world.Paver;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext;

/**
 * 镇的场地（整地块）：按 {@link TownTerrace.Ground} 逐格把镇里削平垫平到台面，镇外一圈接坡回原地面。屋块在它之后落。
 * <p>
 * 镇结构在 top_layer_modification 这一步落（原版树、花草已经长完），镇里地面以上的东西（树干、树冠、草花、雪层）一律削掉，
 * 一个区块只改自己。镇外一圈只在原地面超出坡的余量时才削或垫，没超出的（连上面的树）不动。
 * <p>
 * 包围盒：水平方向撑满镇加外圈（这样区块落块时才会调到它），竖直方向压在世界最底下往上一格（minY+1）：
 * 原版落结构时每个区块的可写范围（ChunkGenerator.getWritableArea）从 minY+1 起，压在 minY 就和它不相交、整地块根本不跑。
 * 铺路避让（结构部件包围盒，只看路面上下几格）看不见它，路照样能铺到城门外平台上。
 */
public final class TownGround extends StructurePiece {
    /** 地面往上最多削多高（够削掉树冠）。 */
    static final int CUT = 48;

    private final BlockPos origin;
    private final TownTerrace.Ground ground;

    /** minY：世界最低一格（包围盒压在它上面一格）。 */
    TownGround(BlockPos origin, TownTerrace.Ground ground, int minY) {
        super(TestTown.GROUND, 0, box(origin, ground.side(), minY + 1));
        this.origin = origin.atY(0);
        this.ground = ground;
    }

    TownGround(CompoundTag tag) {
        super(TestTown.GROUND, tag);
        this.origin = tag.read("Origin", BlockPos.CODEC).orElse(BlockPos.ZERO);
        int side = tag.getIntOr("Side", 0);
        int[] zoneData = tag.getIntArray("Zones").orElse(new int[0]);
        List<TownTerrace.Zone> zones = new ArrayList<>();
        for (int i = 0; i + 5 < zoneData.length + 1; i += 6) {
            zones.add(new TownTerrace.Zone(new TownLayout.Box(zoneData[i], zoneData[i + 1], zoneData[i + 2], zoneData[i + 3]),
                    zoneData[i + 4], zoneData[i + 5]));
        }
        int[] lotData = tag.getIntArray("Lots").orElse(new int[0]);
        List<TownLayout.Box> lots = new ArrayList<>();
        for (int i = 0; i + 3 < lotData.length; i += 4) {
            lots.add(new TownLayout.Box(lotData[i], lotData[i + 1], lotData[i + 2], lotData[i + 3]));
        }
        this.ground = new TownTerrace.Ground(side, zones, lots, tag.getIntArray("NorthSouth").orElse(new int[side]),
                tag.getIntArray("EastWest").orElse(new int[side]), tag.getIntArray("Levels").orElse(new int[0]),
                tag.getIntOr("Relief", 0), tag.getIntOr("Wet", 0), leads(tag.getIntArray("Leads").orElse(new int[0])));
    }

    /** 引道存成一串：每条先写格数，再写逐格的 x、z、高。 */
    private static List<int[]> leads(int[] data) {
        List<int[]> leads = new ArrayList<>();
        for (int i = 0; i < data.length; i += 1 + 3 * data[i]) {
            leads.add(java.util.Arrays.copyOfRange(data, i + 1, i + 1 + 3 * data[i]));
        }
        return leads;
    }

    private static BoundingBox box(BlockPos origin, int side, int floorY) {
        int ring = TownTerrace.RING;
        return new BoundingBox(origin.getX() - ring, floorY, origin.getZ() - ring, origin.getX() + side - 1 + ring, floorY,
                origin.getZ() + side - 1 + ring);
    }

    public BlockPos origin() {
        return origin;
    }

    public TownTerrace.Ground ground() {
        return ground;
    }

    @Override
    protected void addAdditionalSaveData(StructurePieceSerializationContext context, CompoundTag tag) {
        tag.store("Origin", BlockPos.CODEC, origin);
        tag.putInt("Side", ground.side());
        int[] zones = new int[ground.zones().size() * 6];
        int i = 0;
        for (TownTerrace.Zone zone : ground.zones()) {
            zones[i++] = zone.box().x0();
            zones[i++] = zone.box().z0();
            zones[i++] = zone.box().x1();
            zones[i++] = zone.box().z1();
            zones[i++] = zone.level();
            zones[i++] = zone.raw();
        }
        tag.putIntArray("Zones", zones);
        tag.putIntArray("Lots", ground.lots().stream()
                .flatMapToInt(lot -> java.util.stream.IntStream.of(lot.x0(), lot.z0(), lot.x1(), lot.z1())).toArray());
        tag.putIntArray("Leads", ground.leads().stream().flatMapToInt(lead -> java.util.stream.IntStream.concat(
                java.util.stream.IntStream.of(lead.length / 3), java.util.Arrays.stream(lead))).toArray());
        tag.putIntArray("NorthSouth", ground.northSouth());
        tag.putIntArray("EastWest", ground.eastWest());
        tag.putIntArray("Levels", ground.levels());
        tag.putInt("Relief", ground.relief());
        tag.putInt("Wet", ground.wet());
    }

    @Override
    public void postProcess(WorldGenLevel level, StructureManager structureManager, ChunkGenerator generator, RandomSource random,
                            BoundingBox chunkBB, ChunkPos chunkPos, BlockPos referencePos) {
        int side = ground.side();
        int ring = TownTerrace.RING;
        int fromX = Math.max(chunkBB.minX(), origin.getX() - ring);
        int toX = Math.min(chunkBB.maxX(), origin.getX() + side - 1 + ring);
        int fromZ = Math.max(chunkBB.minZ(), origin.getZ() - ring);
        int toZ = Math.min(chunkBB.maxZ(), origin.getZ() + side - 1 + ring);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int x = fromX; x <= toX; x++) {
            for (int z = fromZ; z <= toZ; z++) {
                int rx = x - origin.getX();
                int rz = z - origin.getZ();
                if (ground.outside(rx, rz) == 0) {
                    shape(level, pos, x, z, ground.at(rx, rz), true, ground.street(rx, rz), chunkBB);
                    continue;
                }
                int[] range = ground.range(rx, rz);
                boolean paved = ground.paved(rx, rz);
                int top = level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z) - 1;
                int natural = surface(level, pos, x, top, z);
                int target = Math.clamp(natural, range[0], range[1]);
                boolean liquid = !level.getBlockState(pos.set(x, natural, z)).getFluidState().isEmpty();
                if (target == natural && !paved || liquid && target < natural) {
                    // 原地面在坡的余量里（树也留着）；或者是比坡高的水面（镇外的水不抽干）。
                    continue;
                }
                shape(level, pos, x, z, target, false, paved, chunkBB);
            }
        }
    }

    /**
     * 削开的这一格四邻（本区块里的）有岩浆就换成石头：山里的岩浆洞被接坡、台坎切开会流到坡面和街上（12-17 种子 17 西门外）。
     */
    private static void seal(WorldGenLevel level, int x, int y, int z, BoundingBox area) {
        BlockPos.MutableBlockPos next = new BlockPos.MutableBlockPos();
        int[][] sides = {{1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}, {0, 1, 0}};
        for (int[] side : sides) {
            next.set(x + side[0], y + side[1], z + side[2]);
            if (area.isInside(next) && level.getFluidState(next).is(net.minecraft.tags.FluidTags.LAVA)) {
                level.setBlock(next, Blocks.STONE.defaultBlockState(), 2);
            }
        }
    }

    /** 一列从顶往下第一格地面（不算树、草花、雪层、空气；水面算）。 */
    static int surface(WorldGenLevel level, BlockPos.MutableBlockPos pos, int x, int top, int z) {
        int y = top;
        while (y > level.getMinY()) {
            BlockState state = level.getBlockState(pos.set(x, y, z));
            if (!loose(state) || !state.getFluidState().isEmpty()) {
                return y;
            }
            y--;
        }
        return y;
    }

    /** 地面以上可以削掉、垫地时可以盖掉的东西：空气、树干树叶、草花雪层这类。 */
    static boolean loose(BlockState state) {
        return state.isAir() || state.canBeReplaced() || state.is(BlockTags.LEAVES) || state.is(BlockTags.LOGS)
                || !state.getFluidState().isEmpty() || state.is(Blocks.BAMBOO) || state.getBlock() instanceof net.minecraft.world.level.block.VegetationBlock;
    }

    /**
     * 一列整成 target 高：上面的削掉（镇里连水一起削；镇外不碰水），下面的空当垫成和底下实地一样的土石，
     * 地面那一格铺草皮（沙地仍是沙、石头仍是石头），大街、城门外平台和引道铺官道那套路面（orch 12-18 ②，和接上来的官道一个样）。
     */
    private static void shape(WorldGenLevel level, BlockPos.MutableBlockPos pos, int x, int z, int target, boolean town,
                              boolean street, BoundingBox area) {
        int top = Math.max(level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z) - 1, target);
        top = Math.min(top, target + CUT);
        for (int y = top; y > target; y--) {
            BlockState state = level.getBlockState(pos.set(x, y, z));
            if (state.isAir() || !town && !state.getFluidState().isEmpty()) {
                continue;
            }
            level.setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
            seal(level, x, y, z, area);
        }
        int bottom = target;
        while (bottom > level.getMinY() && loose(level.getBlockState(pos.set(x, bottom, z)))) {
            bottom--;
        }
        BlockState below = level.getBlockState(pos.set(x, bottom, z));
        BlockState soil = soil(below);
        for (int y = bottom + 1; y < target; y++) {
            level.setBlock(pos.set(x, y, z), soil, 2);
        }
        BlockState ground = bottom == target ? below : soil;
        BlockState face = street ? Paver.trunkSurface(level, new BlockPos(x, target, z)) : face(ground);
        if (bottom < target || face != ground) {
            level.setBlock(pos.set(x, target, z), face, 2);
        }
    }

    /** 垫地用的土石：和底下实地一样（石头、沙、沙砾、陶瓦）；草皮、菌丝这类地皮和看不出来的一律泥土。 */
    static BlockState soil(BlockState below) {
        if (below.is(BlockTags.BASE_STONE_OVERWORLD) || below.is(BlockTags.SAND) || below.is(Blocks.GRAVEL)
                || below.is(BlockTags.TERRACOTTA) || below.is(Blocks.COARSE_DIRT)) {
            return below.getBlock().defaultBlockState();
        }
        return Blocks.DIRT.defaultBlockState();
    }

    /** 地面那一格：泥土类换成草皮，沙、石头、沙砾这类照旧。 */
    static BlockState face(BlockState ground) {
        boolean earthy = ground.is(Blocks.DIRT) || ground.is(Blocks.GRASS_BLOCK) || ground.is(Blocks.COARSE_DIRT)
                || ground.is(Blocks.PODZOL) || ground.is(Blocks.MYCELIUM) || ground.is(Blocks.ROOTED_DIRT) || ground.is(Blocks.MUD)
                || ground.is(Blocks.DIRT_PATH);
        return earthy ? Blocks.GRASS_BLOCK.defaultBlockState() : ground;
    }
}
