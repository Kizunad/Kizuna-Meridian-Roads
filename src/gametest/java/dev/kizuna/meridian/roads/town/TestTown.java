package dev.kizuna.meridian.roads.town;

import com.mojang.serialization.Codec;
import com.mojang.serialization.MapCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import dev.kizuna.meridian.story.api.JianghuSites;
import dev.kizuna.meridian.wildhouses.api.SettlementSource;
import dev.kizuna.meridian.wildhouses.api.WildHouse;
import dev.kizuna.meridian.wildhouses.api.WildSettlement;
import dev.kizuna.meridian.wildhouses.api.WildWorldgen;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.SplittableRandom;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Vec3i;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.StructureType;
import net.minecraft.world.level.levelgen.structure.pieces.PiecesContainer;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceType;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;

/**
 * 原型镇（只在 GameTest 里有）：每个世界固定一处，候选点由种子定、按顺序试，第一个地形合适、不压江湖布局的候选点上放；
 * 布局走 {@link TownLayout} 纯函数，每块地放一间占位空壳屋（只有地基轮廓和锚点标记，不算建筑），落地后登记成聚落、带城门。
 * 等镇仓建了，这一套搬过去，空壳换成 Gemini 4h 搭的真屋子。
 */
public final class TestTown extends Structure implements SettlementSource {
    public static final String MOD_ID = "meridian_roads_gametest";
    public static final Identifier KIND = Identifier.fromNamespaceAndPath(MOD_ID, "test_town");
    public static final ResourceKey<StructureSet> SET = ResourceKey.create(Registries.STRUCTURE_SET, KIND);
    public static final TownLayout.Size SIZE = TownLayout.Size.SMALL;
    /** 候选点所在的区域（2048 格一块）：离铺路 GameTest 自己规划的那片（20 号区域连两圈）远远的。 */
    public static final int SITE_REGION = 24;
    /** 候选点个数：3×3。 */
    static final int SITES = 3;
    /** 地形取样：每边几个点。 */
    static final int SAMPLES = 9;
    /** 取样点里落水的最多几个：过了算大半在水里，不放（占位空壳不怕坡和河沟，真镇的平地、垫地基再定）。 */
    static final int MAX_WET = SAMPLES * SAMPLES / 3;
    /** 挑地时一个落水点折几格高差。 */
    static final int WET_COST = 4;
    /** 模板入口在模板里的朝向（空壳都朝南）。 */
    static final Direction TEMPLATE_FACING = Direction.SOUTH;
    public static final MapCodec<TestTown> CODEC = RecordCodecBuilder.mapCodec(instance -> instance.group(
            settingsCodec(instance),
            Shell.CODEC.listOf(1, 64).fieldOf("houses").forGetter(town -> town.shells)
    ).apply(instance, TestTown::new));
    static StructureType<TestTown> TYPE;
    static StructurePieceType MARK;

    private final List<Shell> shells;

    public TestTown(StructureSettings settings, List<Shell> shells) {
        super(settings);
        this.shells = List.copyOf(shells);
    }

    /** 屋型表里的一行：名字、模板。入口和锚点都在模板里（数据结构方块），用途由屋名定。 */
    public record Shell(String id, Identifier template) {
        static final Codec<Shell> CODEC = RecordCodecBuilder.create(instance -> instance.group(
                Codec.STRING.fieldOf("id").forGetter(Shell::id),
                Identifier.CODEC.fieldOf("template").forGetter(Shell::template)
        ).apply(instance, Shell::new));
    }

    public List<Shell> shells() {
        return shells;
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

    /** 外扩最多几圈。正式的镇按离出生点的距离定上限（比如 6000 格），原型镇离出生点本来就远，按圈数。 */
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

    /** 以 chunk 正中为镇心的整片占地（x、z，世界坐标）。 */
    public static TownLayout.Box area(ChunkPos chunk) {
        int x0 = chunk.getMiddleBlockX() - SIZE.side / 2;
        int z0 = chunk.getMiddleBlockZ() - SIZE.side / 2;
        return new TownLayout.Box(x0, z0, x0 + SIZE.side - 1, z0 + SIZE.side - 1);
    }

    /** 这块占地压不压江湖布局的据点、路亭神龛。 */
    public static boolean clearOfStory(TownLayout.Box area, Optional<JianghuSites.Layout> layout) {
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
        TownLayout.Box area = area(here);
        BlockPos origin = new BlockPos(area.x0(), baseY, area.z0());
        BlockPos center = new BlockPos(here.getMiddleBlockX(), baseY, here.getMiddleBlockZ());
        long seed = layoutSeed(context.seed(), here);
        return Optional.of(new GenerationStub(center, builder -> assemble(context.structureTemplateManager(), shells, seed, origin)
                .forEach(builder::addPiece)));
    }

    static long layoutSeed(long worldSeed, ChunkPos chunk) {
        return worldSeed * 31 + chunk.pack();
    }

    /** 一个候选点的地：地面高度（取样点中位数）和罚分（高差加落水点数乘 {@link #WET_COST}）。 */
    record Site(int baseY, int score) { }

    /** 候选点上的地；压了江湖布局、落水点超过 {@link #MAX_WET} 的放不下。 */
    static Optional<Site> survey(GenerationContext context, ChunkPos chunk, Optional<JianghuSites.Layout> layout) {
        TownLayout.Box area = area(chunk);
        if (!clearOfStory(area, layout)) {
            return Optional.empty();
        }
        ChunkGenerator generator = context.chunkGenerator();
        int[] heights = new int[SAMPLES * SAMPLES];
        int wet = 0;
        int n = 0;
        for (int i = 0; i < SAMPLES; i++) {
            for (int j = 0; j < SAMPLES; j++) {
                int x = area.x0() + (area.x1() - area.x0()) * i / (SAMPLES - 1);
                int z = area.z0() + (area.z1() - area.z0()) * j / (SAMPLES - 1);
                int surface = generator.getFirstOccupiedHeight(x, z, Heightmap.Types.WORLD_SURFACE_WG, context.heightAccessor(),
                        context.randomState());
                int floor = generator.getFirstOccupiedHeight(x, z, Heightmap.Types.OCEAN_FLOOR_WG, context.heightAccessor(),
                        context.randomState());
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

    /** 整座镇的结构块：一块占地标记，加每块地一间空壳屋。只读模板尺寸，工作线程上可调。 */
    public static List<StructurePiece> assemble(StructureTemplateManager templates, List<Shell> shells, long seed, BlockPos origin) {
        List<TownLayout.House> houses = new ArrayList<>();
        for (Shell shell : shells) {
            Vec3i size = templates.getOrCreate(shell.template()).getSize();
            houses.add(new TownLayout.House(shell.id(), size.getX(), size.getZ()));
        }
        TownLayout.Plan plan = TownLayout.plan(seed, SIZE, houses);
        List<StructurePiece> pieces = new ArrayList<>();
        pieces.add(new TownMark(origin, SIZE.side));
        for (int i = 0; i < plan.lots().size(); i++) {
            TownLayout.Lot lot = plan.lots().get(i);
            Shell shell = shells.stream().filter(s -> s.id().equals(lot.house().id())).findFirst().orElseThrow();
            Rotation rotation = rotation(lot.turns());
            BlockPos at = origin.offset(corner(lot.box(), rotation), 0, cornerZ(lot.box(), rotation));
            pieces.add(WildWorldgen.housePiece(templates, shell.template(), shell.id() + "#" + i, at, rotation));
        }
        return pieces;
    }

    static Rotation rotation(int turns) {
        return switch (Math.floorMod(turns, 4)) {
            case 1 -> Rotation.CLOCKWISE_90;
            case 2 -> Rotation.CLOCKWISE_180;
            case 3 -> Rotation.COUNTERCLOCKWISE_90;
            default -> Rotation.NONE;
        };
    }

    /** 模板原点转向后落在地块的哪个角（模板绕原点转）。 */
    private static int corner(TownLayout.Box box, Rotation rotation) {
        return rotation == Rotation.CLOCKWISE_90 || rotation == Rotation.CLOCKWISE_180 ? box.x1() : box.x0();
    }

    private static int cornerZ(TownLayout.Box box, Rotation rotation) {
        return rotation == Rotation.CLOCKWISE_180 || rotation == Rotation.COUNTERCLOCKWISE_90 ? box.z1() : box.z0();
    }

    @Override
    public Optional<WildSettlement> describe(List<StructurePiece> pieces) {
        Optional<TownMark> mark = pieces.stream().filter(TownMark.class::isInstance).map(TownMark.class::cast).findFirst();
        if (mark.isEmpty()) {
            return Optional.empty();
        }
        BlockPos origin = mark.get().origin();
        int side = mark.get().side();
        List<WildHouse> houses = new ArrayList<>();
        for (StructurePiece piece : pieces) {
            Optional<String> id = WildWorldgen.houseOf(piece);
            if (id.isEmpty()) {
                continue;
            }
            List<WildHouse.Anchor> markers = WildWorldgen.markers(piece);
            BlockPos door = markers.stream().filter(anchor -> anchor.name().equals("door")).map(WildHouse.Anchor::pos)
                    .findFirst().orElse(piece.getBoundingBox().getCenter());
            List<WildHouse.Anchor> anchors = markers.stream().filter(anchor -> !anchor.name().equals("door")).toList();
            Direction facing = WildWorldgen.rotationOf(piece).rotate(TEMPLATE_FACING);
            houses.add(new WildHouse(id.get(), piece.getBoundingBox(), door, facing, false /* 空壳没有门 */, anchors));
        }
        int mid = side / 2;
        int y = origin.getY() + 1;
        List<BlockPos> gates = List.of(
                origin.offset(-TownLayout.GATE_OUT - 1, 1, mid), origin.offset(side + TownLayout.GATE_OUT, 1, mid),
                origin.offset(mid, 1, -TownLayout.GATE_OUT - 1), origin.offset(mid, 1, side + TownLayout.GATE_OUT));
        BlockPos center = new BlockPos(origin.getX() + mid, origin.getY(), origin.getZ() + mid);
        BoundingBox bounds = new BoundingBox(origin.getX(), origin.getY() - 4, origin.getZ(),
                origin.getX() + side - 1, y + 16, origin.getZ() + side - 1);
        return Optional.of(new WildSettlement(WildSettlement.idOf(KIND, center), KIND, center, bounds, houses, gates));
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
