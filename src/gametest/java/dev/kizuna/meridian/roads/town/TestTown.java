package dev.kizuna.meridian.roads.town;

import com.mojang.serialization.MapCodec;
import dev.kizuna.meridian.story.api.JianghuSites;
import dev.kizuna.meridian.wildhouses.api.SettlementSource;
import dev.kizuna.meridian.wildhouses.api.WildSettlement;
import dev.kizuna.meridian.wildhouses.api.WildWorldgen;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.SplittableRandom;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.StructureType;
import net.minecraft.world.level.levelgen.structure.pieces.PiecesContainer;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceType;

/**
 * 测试镇（只在 GameTest 里有）：一片空占地加四座城门，不落方块、没有屋，只为验路网怎么认镇、接城门、避让和报榜文。
 * 每个世界固定一处，候选点由种子定，挑地形最平、不压江湖布局的那个；正式的镇在城镇仓 {@code meridian_town}。
 */
public final class TestTown extends Structure implements SettlementSource {
    public static final String MOD_ID = "meridian_roads_gametest";
    public static final Identifier KIND = Identifier.fromNamespaceAndPath(MOD_ID, "test_town");
    public static final ResourceKey<StructureSet> SET = ResourceKey.create(Registries.STRUCTURE_SET, KIND);
    /** 占地边长（格），和正式的镇差不多大。 */
    public static final int SIDE = 192;
    /** 城门站人那一格离镇边几格。 */
    private static final int GATE_OUT = 2;
    /** 候选点所在的区域（2048 格一块）：离铺路 GameTest 自己规划的那片（20 号区域连两圈）远远的。 */
    public static final int SITE_REGION = 24;
    /** 候选点个数：3×3。 */
    static final int SITES = 3;
    /** 地形取样：每边几个点。 */
    static final int SAMPLES = 9;
    /** 取样点里落水的最多几个：过了算大半在水里，不放。 */
    static final int MAX_WET = SAMPLES * SAMPLES / 3;
    /** 挑地时一个落水点折几格高差。 */
    static final int WET_COST = 4;
    public static final MapCodec<TestTown> CODEC = simpleCodec(TestTown::new);
    static StructureType<TestTown> TYPE;
    static StructurePieceType MARK;

    /** 一片占地（世界坐标，两头都含）。 */
    public record Area(int x0, int z0, int x1, int z1) {
        public int cx() {
            return Math.floorDiv(x0 + x1 + 1, 2);
        }

        public int cz() {
            return Math.floorDiv(z0 + z1 + 1, 2);
        }
    }

    public TestTown(StructureSettings settings) {
        super(settings);
    }

    /** 定点候选：在 {@link #SITE_REGION} 号区域里排 3×3 个，各自按种子挪几个区块。只由种子定。 */
    public static List<ChunkPos> candidates(long seed) {
        SplittableRandom random = new SplittableRandom(seed ^ 0x746F776E73697465L);
        int base = SITE_REGION * 128;
        List<ChunkPos> out = new ArrayList<>();
        for (int i = 0; i < SITES; i++) {
            for (int j = 0; j < SITES; j++) {
                out.add(new ChunkPos(base + 24 + j * 40 + random.nextInt(9) - 4, base + 24 + i * 40 + random.nextInt(9) - 4));
            }
        }
        return List.copyOf(out);
    }

    /** 外扩最多几圈。正式的镇按离出生点的距离定上限（比如 6000 格），测试镇离出生点本来就远，按圈数。 */
    public static final int RINGS = 3;

    /**
     * 老存档里九个候选点全作废时第 ring 圈的外扩候选：绕九宫格中心一圈 8 个（四角四边），半径每圈多 40 区块，
     * 各自按种子挪几个区块。只由种子定。超过 {@link #RINGS} 圈为空。
     */
    public static List<ChunkPos> ring(long seed, int ring) {
        if (ring < 1 || ring > RINGS) {
            return List.of();
        }
        SplittableRandom random = new SplittableRandom(seed ^ 0x72696E67L ^ ring * 0x9E3779B97F4A7C15L);
        int center = SITE_REGION * 128 + 64;
        int radius = 64 + ring * 40;
        List<ChunkPos> out = new ArrayList<>();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx != 0 || dz != 0) {
                    out.add(new ChunkPos(center + dx * radius + random.nextInt(9) - 4, center + dz * radius + random.nextInt(9) - 4));
                }
            }
        }
        return List.copyOf(out);
    }

    /** 以 chunk 正中为镇心的整片占地。 */
    public static Area area(ChunkPos chunk) {
        int x0 = chunk.getMiddleBlockX() - SIDE / 2;
        int z0 = chunk.getMiddleBlockZ() - SIDE / 2;
        return new Area(x0, z0, x0 + SIDE - 1, z0 + SIDE - 1);
    }

    /** 这块占地压不压江湖布局的据点、路亭神龛。 */
    public static boolean clearOfStory(Area area, Optional<JianghuSites.Layout> layout) {
        if (layout.isEmpty()) {
            return true;
        }
        List<BoundingBox> taken = new ArrayList<>();
        layout.get().sites().forEach(site -> site.bounds().ifPresent(taken::add));
        layout.get().waysides().stream().filter(side -> !side.abandoned()).forEach(side -> taken.add(side.bounds()));
        return taken.stream().noneMatch(box -> box.minX() <= area.x1() && area.x0() <= box.maxX()
                && box.minZ() <= area.z1() && area.z0() <= box.maxZ());
    }

    @Override
    protected Optional<GenerationStub> findGenerationPoint(GenerationContext context) {
        // 老存档里占地已经生成过的候选点作废（Wild-Houses 的 SiteLedger），只在剩下的里挑。
        List<ChunkPos> candidates = WildWorldgen.openSites(KIND, context.seed());
        int index = candidates.indexOf(context.chunkPos());
        if (index < 0) {
            return Optional.empty();
        }
        // 每个世界只一座：所有候选点里挑地最好的那个（不压江湖布局、不大半落水的里头，高差加落水罚分最小，同分取靠前的），
        // 只有挑中的那个区块放。地形苛刻时也总有一座，除非九个候选点全压了布局或全在水里。
        Optional<JianghuSites.Layout> layout = JianghuSites.snapshot();
        Site best = null;
        Site mine = null;
        for (int i = 0; i < candidates.size(); i++) {
            Optional<Site> site = survey(context, candidates.get(i), layout);
            if (site.isEmpty()) {
                continue;
            }
            if (best == null || site.get().score() < best.score()) {
                best = site.get();
            }
            if (i == index) {
                mine = site.get();
            }
        }
        if (mine == null || best != mine) {
            return Optional.empty();
        }
        ChunkPos here = context.chunkPos();
        int baseY = mine.baseY();
        return Optional.of(new GenerationStub(new BlockPos(here.getMiddleBlockX(), baseY, here.getMiddleBlockZ()),
                builder -> builder.addPiece(mark(here, baseY))));
    }

    /** 整座镇就这一块占地标记。 */
    public static StructurePiece mark(ChunkPos chunk, int y) {
        Area area = area(chunk);
        return new TownMark(new BlockPos(area.x0(), y, area.z0()), SIDE);
    }

    /** 一个候选点的地：地面高度（取样点中位数）和罚分（高差加落水点数乘 {@link #WET_COST}）。 */
    record Site(int baseY, int score) { }

    /** 候选点上的地；压了江湖布局、落水点超过 {@link #MAX_WET} 的放不下。 */
    static Optional<Site> survey(GenerationContext context, ChunkPos chunk, Optional<JianghuSites.Layout> layout) {
        return survey(context.chunkGenerator(), context.heightAccessor(), context.randomState(), chunk, layout);
    }

    static Optional<Site> survey(ChunkGenerator generator, net.minecraft.world.level.LevelHeightAccessor accessor,
                                 net.minecraft.world.level.levelgen.RandomState random, ChunkPos chunk,
                                 Optional<JianghuSites.Layout> layout) {
        Area area = area(chunk);
        if (!clearOfStory(area, layout)) {
            return Optional.empty();
        }
        int[] heights = new int[SAMPLES * SAMPLES];
        int wet = 0;
        int n = 0;
        for (int i = 0; i < SAMPLES; i++) {
            for (int j = 0; j < SAMPLES; j++) {
                int x = area.x0() + (area.x1() - area.x0()) * i / (SAMPLES - 1);
                int z = area.z0() + (area.z1() - area.z0()) * j / (SAMPLES - 1);
                int surface = generator.getFirstOccupiedHeight(x, z, Heightmap.Types.WORLD_SURFACE_WG, accessor, random);
                int floor = generator.getFirstOccupiedHeight(x, z, Heightmap.Types.OCEAN_FLOOR_WG, accessor, random);
                if (surface > floor && ++wet > MAX_WET) {
                    return Optional.empty();
                }
                heights[n++] = floor;
            }
        }
        int[] sorted = Arrays.copyOf(heights, n);
        Arrays.sort(sorted);
        return Optional.of(new Site(sorted[n / 2], sorted[n - 1] - sorted[0] + WET_COST * wet));
    }

    @Override
    public Optional<WildSettlement> describe(List<StructurePiece> pieces) {
        return pieces.stream().filter(TownMark.class::isInstance).map(TownMark.class::cast).findFirst().map(mark -> {
            BlockPos origin = mark.origin();
            int side = mark.side();
            BlockPos center = origin.offset(side / 2, 0, side / 2);
            List<BlockPos> gates = List.of(origin.offset(-GATE_OUT - 1, 1, side / 2), origin.offset(side + GATE_OUT, 1, side / 2),
                    origin.offset(side / 2, 1, -GATE_OUT - 1), origin.offset(side / 2, 1, side + GATE_OUT));
            return new WildSettlement(WildSettlement.idOf(KIND, center), KIND, center, mark.getBoundingBox(), List.of(), gates);
        });
    }

    @Override
    public void afterPlace(WorldGenLevel level, StructureManager structureManager, ChunkGenerator generator, RandomSource random,
                           BoundingBox chunkBB, ChunkPos chunkPos, PiecesContainer pieces) {
        WildWorldgen.recordPlaced(level, this, pieces.pieces());
    }

    @Override
    public StructureType<?> type() {
        return TYPE;
    }
}
