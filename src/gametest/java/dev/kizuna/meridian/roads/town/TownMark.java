package dev.kizuna.meridian.roads.town;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext;

/**
 * 镇的整片占地：不落任何方块，只记镇西北角、镇心地面高度和边长，登记聚落时据此算城门；它的范围就是整座镇，
 * 结构的范围由它撑满（路网、别的结构按结构范围避让）。
 */
public final class TownMark extends StructurePiece {
    private final BlockPos origin;
    private final int side;

    /** origin 的 y 是镇心十字口的地面高；包围盒从最低一级台面下 4 格到最高一级上 12 格。 */
    TownMark(BlockPos origin, int side, int lowest, int highest) {
        super(TestTown.MARK, 0, new BoundingBox(origin.getX(), lowest - 4, origin.getZ(),
                origin.getX() + side - 1, highest + 12, origin.getZ() + side - 1));
        this.origin = origin;
        this.side = side;
    }

    TownMark(CompoundTag tag) {
        super(TestTown.MARK, tag);
        this.origin = tag.read("Origin", BlockPos.CODEC).orElse(BlockPos.ZERO);
        this.side = tag.getIntOr("Side", 0);
    }

    BlockPos origin() {
        return origin;
    }

    int side() {
        return side;
    }

    @Override
    protected void addAdditionalSaveData(StructurePieceSerializationContext context, CompoundTag tag) {
        tag.store("Origin", BlockPos.CODEC, origin);
        tag.putInt("Side", side);
    }

    @Override
    public void postProcess(WorldGenLevel level, StructureManager structureManager, ChunkGenerator generator, RandomSource random,
                            BoundingBox chunkBB, ChunkPos chunkPos, BlockPos referencePos) {
        // 不落方块。
    }
}
