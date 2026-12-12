package dev.kizuna.meridian.roads.world;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 路牌上的字和地名：Gemini 4 起草的稿子放在 {@code data/meridian_roads/roads/signage.json}，这里只负责挑和填。
 * <ul>
 *   <li>三种牌各有几套说法（岔口指路牌、官道里程牌、路亭告示），按位置轮着用，挨着的两块不一样；</li>
 *   <li>地名按聚落所在的结构格子挑：格子坐标乘两个系数取模，系数选得让附近几格里不重名。</li>
 * </ul>
 */
public final class Signage {
    private static final String RESOURCE = "/data/meridian_roads/roads/signage.json";
    private static final Signage INSTANCE = load();

    final List<List<String>> fork;
    final List<List<String>> mile;
    final List<List<String>> pavilion;
    final Map<Settlement.Kind, Names> names;

    /** 一类地名：名单，和让 radius 格内（切比雪夫距离）不重名的两个系数。 */
    record Names(List<String> list, int a, int b, int radius) {
        String pick(int cellX, int cellZ, long seed) {
            int offset = (int) Math.floorMod(seed ^ (seed >>> 29), list.size());
            return list.get(Math.floorMod(a * cellX + b * cellZ + offset, list.size()));
        }

        static Names of(List<String> list) {
            int n = list.size();
            for (int radius = n; radius >= 0; radius--) {
                for (int a = 1; a < n; a++) {
                    for (int b = 1; b < n; b++) {
                        if (distinct(a, b, n, radius)) {
                            return new Names(list, a, b, radius);
                        }
                    }
                }
            }
            return new Names(list, 1, 1, 0);
        }

        private static boolean distinct(int a, int b, int n, int radius) {
            for (int i = -radius; i <= radius; i++) {
                for (int j = -radius; j <= radius; j++) {
                    if ((i != 0 || j != 0) && Math.floorMod(a * i + b * j, n) == 0) {
                        return false;
                    }
                }
            }
            return true;
        }
    }

    private Signage(List<List<String>> fork, List<List<String>> mile, List<List<String>> pavilion,
                    Map<Settlement.Kind, Names> names) {
        this.fork = fork;
        this.mile = mile;
        this.pavilion = pavilion;
        this.names = names;
    }

    static Signage get() {
        return INSTANCE;
    }

    private static Signage load() {
        try (var stream = Signage.class.getResourceAsStream(RESOURCE)) {
            if (stream == null) {
                throw new IllegalStateException("缺 " + RESOURCE);
            }
            JsonObject root = JsonParser.parseReader(new InputStreamReader(stream, StandardCharsets.UTF_8)).getAsJsonObject();
            return new Signage(boards(root, "fork"), boards(root, "mile"), boards(root, "pavilion"), Map.of(
                    Settlement.Kind.VILLAGE, Names.of(strings(root, "village")),
                    Settlement.Kind.HAMLET, Names.of(strings(root, "hamlet")),
                    Settlement.Kind.POST, Names.of(strings(root, "post"))));
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    private static List<List<String>> boards(JsonObject root, String key) {
        List<List<String>> boards = new ArrayList<>();
        root.getAsJsonArray(key).forEach(board -> {
            List<String> lines = new ArrayList<>();
            board.getAsJsonArray().forEach(line -> lines.add(line.getAsString()));
            while (lines.size() < 4) {
                lines.add("");
            }
            boards.add(List.copyOf(lines.subList(0, 4)));
        });
        return List.copyOf(boards);
    }

    private static List<String> strings(JsonObject root, String key) {
        List<String> list = new ArrayList<>();
        root.getAsJsonArray(key).forEach(name -> list.add(name.getAsString()));
        return List.copyOf(list);
    }

    /** 聚落的名字：照结构格子挑。 */
    static String name(Settlement.Kind kind, int cellX, int cellZ, long seed) {
        return INSTANCE.names.get(kind).pick(cellX, cellZ, seed);
    }

    /** 填一块牌：从 boards 里按 variant 挑一套，替换占位符。 */
    static List<String> fill(List<List<String>> boards, int variant, Map<String, String> values) {
        List<String> board = boards.get(Math.floorMod(variant, boards.size()));
        List<String> lines = new ArrayList<>(4);
        for (String line : board) {
            String text = line;
            for (var entry : values.entrySet()) {
                text = text.replace("{" + entry.getKey() + "}", entry.getValue());
            }
            lines.add(text);
        }
        return lines;
    }
}
