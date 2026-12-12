package dev.kizuna.meridian.roads.plan;

import java.util.List;

/** 路标上要填的两样事实：八方方位、大约多少步（一格一步、取整到百）。牌上整句的说法在 Signage 里，由 Gemini 4 起草。 */
public final class Wording {
    private static final List<String> SECTORS = List.of("北", "东北", "东", "东南", "南", "西南", "西", "西北");
    private static final List<String> DIGITS = List.of("", "一", "二", "三", "四", "五", "六", "七", "八", "九");

    private Wording() { }

    /** 从 (fromX, fromZ) 看 (toX, toZ) 在哪一方；北是 -z。 */
    public static String bearing(int fromX, int fromZ, int toX, int toZ) {
        double angle = Math.toDegrees(Math.atan2(toX - fromX, fromZ - toZ));
        return SECTORS.get(Math.floorMod((int) Math.round(angle / 45), 8));
    }

    /** 「约一千二百步」；不到百步说「不足百步」。 */
    public static String paces(double blocks) {
        int hundreds = (int) Math.round(blocks / 100);
        if (hundreds <= 0) {
            return "不足百步";
        }
        int thousands = hundreds / 10;
        int rest = hundreds % 10;
        StringBuilder text = new StringBuilder("约");
        if (thousands > 0) {
            text.append(thousands == 2 ? "两" : DIGITS.get(Math.min(thousands, 9))).append("千");
        }
        if (rest > 0) {
            text.append(DIGITS.get(rest)).append("百");
        }
        return text.append("步").toString();
    }
}
