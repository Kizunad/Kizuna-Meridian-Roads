package dev.kizuna.meridian.roads.world;

import dev.kizuna.meridian.roads.plan.Raster;
import dev.kizuna.meridian.roads.plan.Smoother;
import dev.kizuna.meridian.roads.plan.Stretches;
import dev.kizuna.meridian.roads.plan.Wording;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

/** 路边的东西放在哪：两头的路标、半道的路亭。只算位置和字，放方块在 {@link Paver}。 */
public final class Waysides {
    /** 路标立在离路头几格、路边往外几格。 */
    private static final int SIGN_ALONG = 4;
    private static final int SIGN_ASIDE = 1;
    /** 看路的走向取前面几个点。 */
    private static final int HEADING = 4;

    /** 用户搭的三种路亭（剧情仓里江湖布局也用这三种），模板转向前的尺寸和亭里告示牌的位置。 */
    public enum Kiosk {
        STONE("pavilion_stone_pavilion", new BlockPos(17, 12, 15), new BlockPos(3, 2, 10)),
        TEA("pavilion_tea_stall", new BlockPos(17, 9, 15), new BlockPos(3, 1, 9)),
        HORSE("pavilion_horse_waystation", new BlockPos(19, 9, 15), new BlockPos(10, 1, 9));

        final Identifier template;
        final BlockPos size;
        final BlockPos sign;

        Kiosk(String key, BlockPos size, BlockPos sign) {
            this.template = Identifier.parse("meridian_story:jianghu/" + key);
            this.size = size;
            this.sign = sign;
        }

        static Kiosk of(Identifier template) {
            return Stream.of(values()).filter(kiosk -> kiosk.template.equals(template)).findFirst().orElse(STONE);
        }
    }

    /** 官道里程牌每隔多少格一块；离路头、路亭太近的不立。 */
    static final int MILE_EVERY = 480;
    private static final int MILE_CLEAR_END = 200;
    private static final int MILE_CLEAR_PAVILION = 96;

    /** 牌的种类：岔口指路牌（云杉立牌，立在地上），官道里程牌（剥皮橡木桩上钉一块橡木挂牌）。 */
    public enum Kind { FORK, MILE }

    /**
     * 一块路标。
     * @param x       牌所在格；里程牌是钉在桩上那块挂牌所在格
     * @param postX   里程牌的木桩所在格（和牌同一块区块）；指路牌同 x
     * @param readerX 正面朝着谁：路中心那一格
     * @param lines   正面四行
     */
    public record Sign(Kind kind, int x, int z, int postX, int postZ, int readerX, int readerZ, List<String> lines) { }

    private Waysides() { }

    /** 路两头各一块指路牌（起点那块指向终点、终点那块指向起点）；官道上再隔一段立一块里程牌。 */
    static List<Sign> signs(Route route) {
        if (route.failed()) {
            return List.of();
        }
        List<int[]> points = route.points();
        if (points.size() < HEADING + 2) {
            return List.of();
        }
        double length = Smoother.length(points);
        int variant = route.id.hashCode();
        List<Sign> signs = new ArrayList<>();
        signs.add(fork(points, route, route.to, points.getLast(), length, variant));
        signs.add(fork(points.reversed(), route, route.from, points.getFirst(), length, variant + 1));
        if (route.kind == dev.kizuna.meridian.roads.plan.RoadKind.TRUNK) {
            signs.addAll(miles(route, points, length, variant));
        }
        if (!route.spans().isEmpty()) {
            // 原路让给桥的那几段不铺了，牌也不立。
            double[] along = Stretches.along(points);
            signs.removeIf(sign -> {
                int at = Stretches.closest(points, sign.readerX() + 0.5, sign.readerZ() + 0.5, 1, i -> true);
                return at >= 0 && route.yielded((float) along[at]);
            });
        }
        return signs;
    }

    private static Sign fork(List<int[]> points, Route route, String name, int[] far, double length, int variant) {
        int[] at = points.get(Math.min(SIGN_ALONG / 2, points.size() - 1));
        int[] ahead = points.get(Math.min(SIGN_ALONG / 2 + HEADING, points.size() - 1));
        int[] side = aside(at, ahead, route.kind.halfWidth() + SIGN_ASIDE);
        List<String> lines = Signage.fill(Signage.get().fork, variant, java.util.Map.of(
                "方位", Wording.bearing(side[0], side[1], far[0], far[1]), "地名", name, "步数", Wording.paces(length)));
        return new Sign(Kind.FORK, side[0], side[1], side[0], side[1], at[0], at[1], lines);
    }

    /** 沿官道每隔 MILE_EVERY 格一块里程牌，左右交替；桩和牌要落在同一块区块，落不进就往前挪几步。 */
    private static List<Sign> miles(Route route, List<int[]> points, double length, int variant) {
        List<Sign> signs = new ArrayList<>();
        int step = (int) Math.round(MILE_EVERY / Smoother.STEP);
        int count = 0;
        for (int i = step; i < points.size() - HEADING; i += step) {
            double along = i * Smoother.STEP;
            if (along < MILE_CLEAR_END || length - along < MILE_CLEAR_END || nearPavilion(route, points.get(i))) {
                continue;
            }
            int side = count % 2 == 0 ? 1 : -1;
            for (int shift = 0; shift < 8 && i + shift + HEADING < points.size(); shift++) {
                int[] at = points.get(i + shift);
                int[] ahead = points.get(i + shift + HEADING);
                int[] board = aside(at, ahead, side * (route.kind.halfWidth() + SIGN_ASIDE));
                int[] post = aside(at, ahead, side * (route.kind.halfWidth() + SIGN_ASIDE + 1));
                boolean adjacent = Math.abs(board[0] - post[0]) + Math.abs(board[1] - post[1]) == 1;
                if (!adjacent || Raster.chunk(board[0] >> 4, board[1] >> 4) != Raster.chunk(post[0] >> 4, post[1] >> 4)) {
                    continue;
                }
                double done = (i + shift) * Smoother.STEP;
                int[] first = points.getFirst();
                int[] last = points.getLast();
                List<String> lines = Signage.fill(Signage.get().mile, variant + count, java.util.Map.of(
                        "前方位", Wording.bearing(board[0], board[1], last[0], last[1]), "前地名", route.to,
                        "前步数", Wording.paces(length - done),
                        "后方位", Wording.bearing(board[0], board[1], first[0], first[1]), "后地名", route.from,
                        "后步数", Wording.paces(done)));
                signs.add(new Sign(Kind.MILE, board[0], board[1], post[0], post[1], at[0], at[1], lines));
                count++;
                break;
            }
        }
        return signs;
    }

    private static boolean nearPavilion(Route route, int[] point) {
        return route.pavilion.map(p -> Math.hypot(p.origin().getX() - point[0], p.origin().getZ() - point[1])
                < MILE_CLEAR_PAVILION).orElse(false);
    }

    /** 路中心 at（朝 ahead 走）往左（正）或往右（负）distance 格的那一格。 */
    private static int[] aside(int[] at, int[] ahead, double distance) {
        double dx = ahead[0] - at[0];
        double dz = ahead[1] - at[1];
        double norm = Math.max(1e-6, Math.hypot(dx, dz));
        return new int[] {(int) Math.floor(at[0] + 0.5 - dz / norm * distance),
                (int) Math.floor(at[1] + 0.5 + dx / norm * distance)};
    }

    static BoundingBox pavilionBox(Route.Pavilion pavilion) {
        BlockPos high = pavilion.size().offset(-1, -1, -1);
        BlockPos a = StructureTemplate.transform(BlockPos.ZERO, Mirror.NONE, pavilion.rotation(), BlockPos.ZERO);
        BlockPos b = StructureTemplate.transform(high, Mirror.NONE, pavilion.rotation(), BlockPos.ZERO);
        return BoundingBox.fromCorners(pavilion.origin().offset(a), pavilion.origin().offset(b));
    }

    static List<Long> pavilionChunks(Route.Pavilion pavilion) {
        BoundingBox box = pavilionBox(pavilion);
        List<Long> chunks = new ArrayList<>();
        for (int cx = box.minX() >> 4; cx <= box.maxX() >> 4; cx++) {
            for (int cz = box.minZ() >> 4; cz <= box.maxZ() >> 4; cz++) {
                chunks.add(Raster.chunk(cx, cz));
            }
        }
        return chunks;
    }

    /** 亭里告示牌在世界里的位置。 */
    static BlockPos pavilionSign(Route.Pavilion pavilion) {
        BlockPos local = Kiosk.of(pavilion.template()).sign;
        return pavilion.origin().offset(StructureTemplate.transform(local, Mirror.NONE, pavilion.rotation(), BlockPos.ZERO));
    }

    /** 亭里告示牌的字：两头各去哪、多远（沿路算），说法按路轮换。 */
    static List<String> pavilionLines(Route route, BlockPos sign) {
        List<int[]> points = route.points();
        int nearest = 0;
        for (int i = 1; i < points.size(); i++) {
            if (dist(points.get(i), sign) < dist(points.get(nearest), sign)) {
                nearest = i;
            }
        }
        double back = Smoother.length(points.subList(0, nearest + 1));
        double ahead = Smoother.length(points.subList(nearest, points.size()));
        int[] first = points.getFirst();
        int[] last = points.getLast();
        return Signage.fill(Signage.get().pavilion, route.id.hashCode(), java.util.Map.of(
                "前方位", Wording.bearing(sign.getX(), sign.getZ(), last[0], last[1]), "前地名", route.to,
                "前步数", Wording.paces(ahead),
                "后方位", Wording.bearing(sign.getX(), sign.getZ(), first[0], first[1]), "后地名", route.from,
                "后步数", Wording.paces(back)));
    }

    private static double dist(int[] point, BlockPos pos) {
        return Math.hypot(point[0] - pos.getX(), point[1] - pos.getZ());
    }

    static Rotation rotationAlong(double dx, double dz) {
        return Math.abs(dx) >= Math.abs(dz) ? Rotation.NONE : Rotation.CLOCKWISE_90;
    }
}
