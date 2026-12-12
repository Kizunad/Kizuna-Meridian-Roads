package dev.kizuna.meridian.roads.world;

import dev.kizuna.meridian.roads.plan.Raster;
import dev.kizuna.meridian.roads.plan.Rect;
import dev.kizuna.meridian.story.api.JianghuSites;
import dev.kizuna.meridian.story.api.StoryClaims;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;

/**
 * 铺路不碰的地方（12-13 发布阻塞：补铺把剑冢模板里的灰化土压成沙砾、官道压了村钟旁论剑观武台的地）。
 *
 * <p>三样，生成时和补铺都照这个查：
 * <ol>
 *   <li>剧情建筑的占地：{@link StoryClaims} 里已定址、施工中、已建成的每一处，外扩 {@link #CLAIM_MARGIN} 格，整格不铺、不立牌、不落路亭；</li>
 *   <li>起点村的钟：江湖布局起点周围 {@link #BELL_RADIUS} 格不铺（擂约的木擂搭在钟旁）；</li>
 *   <li>原版结构（村庄、Wild-Houses 的村和驿站都在结构系统里）各部件的包围盒：路面那一层落在盒里的格子不铺。</li>
 * </ol>
 * 前两样在主线程每刻抄一份快照（{@link #refresh}），世界生成线程只读快照；第三样按区块现查，只看已经在内存里的结构起点，
 * 不为此载入区块。
 *
 * <p>村子四周论剑观武台的候选地另有「软地带」（见 {@link Route#softZones}）：路照铺，但只用剧情不当成「有人盖过」的材料，
 * 不补半砖、不立牌、不落路亭，这样台以后照样能定在路上。
 */
final class Keepout {
    /** 剧情占地外扩几格。 */
    static final int CLAIM_MARGIN = 2;
    /** 起点村的钟周围几格不铺（剧情擂约的木擂离钟不超过 32 格）。 */
    static final int BELL_RADIUS = 32;
    /** 结构部件：路面上下多高算碰上（地下的矿井、要塞不算）。 */
    private static final int ABOVE = 5;
    private static final int BELOW = 2;

    /** 一份快照：剧情占地（已外扩）和起点村钟旁，都是水平矩形。 */
    record Snapshot(List<Rect> claims, List<Rect> bells) {
        static final Snapshot EMPTY = new Snapshot(List.of(), List.of());

        boolean blocks(int x, int z) {
            for (Rect rect : claims) {
                if (rect.contains(x, z)) {
                    return true;
                }
            }
            for (Rect rect : bells) {
                if (rect.contains(x, z)) {
                    return true;
                }
            }
            return false;
        }

        boolean blocks(Rect area) {
            return claims.stream().anyMatch(rect -> rect.intersects(area)) || bells.stream().anyMatch(rect -> rect.intersects(area));
        }
    }

    private Keepout() { }

    /** 主线程：抄剧情占地和起点村钟旁。 */
    static Snapshot refresh(ServerLevel level) {
        List<Rect> claims = new ArrayList<>();
        for (StoryClaims.Claim claim : StoryClaims.of(level)) {
            claims.add(Forecast.rect(claim.box()).inflate(CLAIM_MARGIN));
        }
        List<Rect> bells = new ArrayList<>();
        JianghuSites.of(level).ifPresent(layout -> layout.sites().stream()
                .filter(site -> site.key().equals(JianghuSites.START))
                .forEach(site -> bells.add(Rect.around(site.anchor().getX(), site.anchor().getZ(), BELL_RADIUS))));
        return new Snapshot(List.copyOf(claims), List.copyOf(bells));
    }

    /**
     * 这一块区块里原版结构各部件的包围盒（和这块相交的）。结构起点所在的区块不在内存里就跳过那一处，不载入。
     */
    static List<BoundingBox> structures(WorldGenLevel level, long chunk) {
        int cx = Raster.chunkX(chunk);
        int cz = Raster.chunkZ(chunk);
        ChunkAccess here = peek(level, cx, cz, ChunkStatus.STRUCTURE_REFERENCES);
        if (here == null) {
            return List.of();
        }
        int minX = cx << 4;
        int minZ = cz << 4;
        List<BoundingBox> boxes = new ArrayList<>();
        for (var reference : here.getAllReferences().entrySet()) {
            for (long start : reference.getValue()) {
                ChunkAccess owner = peek(level, ChunkPos.getX(start), ChunkPos.getZ(start), ChunkStatus.STRUCTURE_STARTS);
                if (owner == null) {
                    continue;
                }
                StructureStart found = owner.getStartForStructure(reference.getKey());
                if (found == null || !found.isValid()) {
                    continue;
                }
                for (StructurePiece piece : found.getPieces()) {
                    BoundingBox box = piece.getBoundingBox();
                    if (box.maxX() >= minX && box.minX() <= minX + 15 && box.maxZ() >= minZ && box.minZ() <= minZ + 15) {
                        boxes.add(box);
                    }
                }
            }
        }
        return boxes;
    }

    /**
     * 取一块区块，不载入、不等：补铺在主线程上只认已经整块载入的（getChunk 哪怕不强求，也可能在主线程上等磁盘）；
     * 世界生成时从生成区域里取（原版装饰阶段查结构起点也是这么取的）。
     */
    private static ChunkAccess peek(WorldGenLevel level, int x, int z, ChunkStatus status) {
        if (level instanceof ServerLevel server) {
            return server.getChunkSource().getChunkNow(x, z);
        }
        return level.getChunk(x, z, status, false);
    }

    /** 路面在 (x, ground, z) 时碰不碰结构部件。 */
    static boolean inStructure(List<BoundingBox> boxes, int x, int ground, int z) {
        for (BoundingBox box : boxes) {
            if (x >= box.minX() && x <= box.maxX() && z >= box.minZ() && z <= box.maxZ()
                    && box.maxY() >= ground - BELOW && box.minY() <= ground + ABOVE) {
                return true;
            }
        }
        return false;
    }
}
