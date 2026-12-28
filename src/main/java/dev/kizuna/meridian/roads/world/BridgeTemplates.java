package dev.kizuna.meridian.roads.world;

import dev.kizuna.meridian.roads.plan.BridgeStyle;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;

/**
 * 桥的模板拆成一格一格的表，后台线程读一次。补铺要在每刻两毫秒里一点点放；原版整份模板的放法每放一片都要把整座过一遍，一座大桥一万多格，太慢。
 */
final class BridgeTemplates {
    /** 模板里的一格，没转过。nbt 只有方块实体才有，别的为 null。 */
    record Cell(int x, int y, int z, BlockState state, CompoundTag nbt) { }

    private final Map<BridgeStyle, List<Cell>> cells = new EnumMap<>(BridgeStyle.class);

    /** 读全部样式；读不到的写错误日志，那种桥一直等着不放。 */
    static BridgeTemplates load(ServerLevel level) {
        BridgeTemplates loaded = new BridgeTemplates();
        BridgeStyle.templated().forEach(style -> {
            var template = level.getStructureManager().get(Identifier.parse(style.template));
            if (template.isEmpty()) {
                Roads.LOGGER.error("铺路：桥的模板 {} 读不到，这种桥不会放", style.template);
                return;
            }
            List<Cell> cells = read(level, template.get().save(new CompoundTag()));
            loaded.cells.put(style, style == BridgeStyle.ROPE || style == BridgeStyle.ROPE_LONG ? eased(cells) : cells);
        });
        return loaded;
    }

    private static List<Cell> read(ServerLevel level, CompoundTag tag) {
        var blocks = level.registryAccess().lookupOrThrow(Registries.BLOCK);
        List<BlockState> palette = new ArrayList<>();
        ListTag states = tag.getListOrEmpty("palette");
        for (int i = 0; i < states.size(); i++) {
            palette.add(NbtUtils.readBlockState(blocks, states.getCompoundOrEmpty(i)));
        }
        List<Cell> cells = new ArrayList<>();
        ListTag entries = tag.getListOrEmpty("blocks");
        for (int i = 0; i < entries.size(); i++) {
            CompoundTag entry = entries.getCompoundOrEmpty(i);
            BlockState state = palette.get(entry.getIntOr("state", 0));
            // 模板里的水不放：河里本来就有水，旱地上不凭空造水。
            if (state.is(Blocks.WATER) || state.is(Blocks.STRUCTURE_VOID)) {
                continue;
            }
            ListTag at = entry.getListOrEmpty("pos");
            cells.add(new Cell(at.getIntOr(0, 0), at.getIntOr(1, 0), at.getIntOr(2, 0), state, entry.getCompound("nbt").orElse(null)));
        }
        // 从下往上放；挂着的灯、牌子排在同一层的墙后面。
        cells.sort(Comparator.comparingInt(Cell::y).thenComparing(cell -> !cell.state().isSolid())
                .thenComparingInt(Cell::x).thenComparingInt(Cell::z));
        return List.copyOf(cells);
    }

    /** 索桥桥头两级石阶上面是一整格木板，要跳才上得去：石阶正上一级的木板换成同向的木台阶，走着就能上桥。 */
    private static List<Cell> eased(List<Cell> cells) {
        Map<BlockPos, BlockState> stairs = new HashMap<>();
        for (Cell cell : cells) {
            if (cell.state().getBlock() instanceof StairBlock) {
                Direction up = cell.state().getValue(StairBlock.FACING);
                stairs.put(new BlockPos(cell.x(), cell.y() + 1, cell.z()).relative(up),
                        Blocks.SPRUCE_STAIRS.defaultBlockState().setValue(StairBlock.FACING, up));
            }
        }
        return cells.stream().map(cell -> {
            BlockState step = stairs.get(new BlockPos(cell.x(), cell.y(), cell.z()));
            return step != null && cell.state().is(Blocks.SPRUCE_PLANKS) ? new Cell(cell.x(), cell.y(), cell.z(), step, null) : cell;
        }).toList();
    }

    Optional<List<Cell>> of(BridgeStyle style) {
        return style == BridgeStyle.SLAB ? Optional.of(List.of()) : Optional.ofNullable(cells.get(style));
    }
}
