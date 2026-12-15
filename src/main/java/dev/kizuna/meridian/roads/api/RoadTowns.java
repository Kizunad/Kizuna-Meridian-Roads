package dev.kizuna.meridian.roads.api;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.levelgen.structure.StructureSet;

/**
 * 别的仓的镇接进路网：登记镇的结构集，铺路推算时和驿站一起算（散布可以是格子、也可以是
 * {@code meridian_wild_houses:sites} 定点）。镇结构要实现 Wild-Houses 的 {@code SettlementSource}，
 * describe 出的聚落带 {@code gates}：官道、小路接到这些城门外，镇的整片占地不铺路、不立牌。
 * 只在模组初始化时登记。
 */
public final class RoadTowns {
    /** 包内可见：gametest 里同包的 RoadTownsForTest 要临时撤掉登记，对照没有镇时的推算。 */
    static final List<Town> TOWNS = new CopyOnWriteArrayList<>();

    private RoadTowns() { }

    /**
     * @param set  镇的结构集
     * @param kind describe 出的聚落种类（{@code WildSettlement.kind()}）
     * @param name 路牌上的镇名
     */
    public static void register(ResourceKey<StructureSet> set, Identifier kind, String name) {
        TOWNS.removeIf(town -> town.set().equals(set));
        TOWNS.add(new Town(set, kind, name));
    }

    public static List<Town> all() {
        return List.copyOf(TOWNS);
    }

    public record Town(ResourceKey<StructureSet> set, Identifier kind, String name) { }
}
