package dev.kizuna.meridian.roads.api;

import java.util.List;
import java.util.function.Supplier;

/** 测试用：临时撤掉全部镇登记（正式 JAR 里没有镇登记时的状态），跑完放回去。只在独占环境的用例里用。 */
public final class RoadTownsForTest {
    private RoadTownsForTest() { }

    public static <T> T withoutTowns(Supplier<T> body) {
        List<RoadTowns.Town> saved = List.copyOf(RoadTowns.TOWNS);
        RoadTowns.TOWNS.clear();
        try {
            return body.get();
        } finally {
            RoadTowns.TOWNS.addAll(saved);
        }
    }
}
