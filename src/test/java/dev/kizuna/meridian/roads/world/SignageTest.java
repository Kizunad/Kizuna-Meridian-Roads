package dev.kizuna.meridian.roads.world;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.Test;

/** 路牌的稿子：每块牌带齐占位符、最长的填法也放得下；地名不重复，附近几格不重名。 */
public final class SignageTest {
    /** 木牌一行放得下的汉字数。 */
    private static final int WIDTH = 10;
    private static final Map<String, String> LONGEST_FORK = Map.of("方位", "西北", "地名", "一二三", "步数", "约一千五百步");
    private static final Map<String, String> LONGEST_BOTH = Map.of("前方位", "西北", "前地名", "一二三", "前步数", "约一千五百步",
            "后方位", "东南", "后地名", "一二三", "后步数", "约一千五百步");

    @Test
    public void boardsCarryTheirPlaceholdersAndFit() {
        Signage signage = Signage.get();
        check(signage.fork, List.of("{地名}", "{步数}"), LONGEST_FORK);
        check(signage.mile, List.of("{前地名}", "{前步数}", "{后地名}", "{后步数}"), LONGEST_BOTH);
        check(signage.pavilion, List.of("{前地名}", "{前步数}", "{后地名}", "{后步数}"), LONGEST_BOTH);
    }

    private static void check(List<List<String>> boards, List<String> required, Map<String, String> longest) {
        assertTrue("至少六套", boards.size() >= 6);
        assertEquals("各套不重样", boards.size(), new HashSet<>(boards).size());
        for (int variant = 0; variant < boards.size(); variant++) {
            String joined = String.join("", boards.get(variant));
            for (String placeholder : required) {
                assertTrue(boards.get(variant) + " 缺 " + placeholder, joined.contains(placeholder));
            }
            for (String line : Signage.fill(boards, variant, longest)) {
                assertTrue("「" + line + "」放不下", line.codePointCount(0, line.length()) <= WIDTH);
                assertTrue("「" + line + "」有没填的占位符", !line.contains("{"));
            }
        }
    }

    @Test
    public void namesAreDistinctAndNeighboursDiffer() {
        Set<String> all = new HashSet<>();
        int total = 0;
        for (var entry : Signage.get().names.entrySet()) {
            Signage.Names names = entry.getValue();
            all.addAll(names.list());
            total += names.list().size();
            assertTrue(entry.getKey() + " 附近不重名的半径只有 " + names.radius(), names.radius() >= 1);
            if (entry.getKey() == Settlement.Kind.POST) {
                // 官道相邻的驿站最远约 2.6 格，隔一站最远约 5.2 格：6 格内不重名，一座驿站两头的牌就不会写同一个名字。
                assertTrue("驿站附近不重名的半径只有 " + names.radius(), names.radius() >= 6);
            }
            for (int x = -3; x <= 3; x++) {
                for (int z = -3; z <= 3; z++) {
                    for (int dx = -names.radius(); dx <= names.radius(); dx++) {
                        for (int dz = -names.radius(); dz <= names.radius(); dz++) {
                            if (dx != 0 || dz != 0) {
                                assertNotEquals(names.pick(x, z, 20261203L), names.pick(x + dx, z + dz, 20261203L));
                            }
                        }
                    }
                }
            }
        }
        assertEquals("地名有重复", total, all.size());
    }
}
