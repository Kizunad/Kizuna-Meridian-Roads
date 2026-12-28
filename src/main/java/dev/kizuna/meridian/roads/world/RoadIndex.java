package dev.kizuna.meridian.roads.world;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 区块 → 落在这块里的路。主线程收下路线时加，世界生成线程在装饰阶段查；条目表写时复制，查的一方不加锁。
 */
public final class RoadIndex {
    /** 一条路和它存在哪份存档里（铺完一块要把那份存档记脏）。 */
    record Entry(Route route, RoadData owner) { }

    private final Map<Long, List<Entry>> byChunk = new ConcurrentHashMap<>();
    private final Map<String, Entry> byId = new ConcurrentHashMap<>();
    private final Set<String> loaded = ConcurrentHashMap.newKeySet();

    List<Entry> at(long chunk) {
        return byChunk.getOrDefault(chunk, List.of());
    }

    Entry byId(String id) {
        return byId.get(id);
    }

    java.util.Collection<Entry> all() {
        return byId.values();
    }

    /** 收进一条路；已经收过的编号跳过。返回是否新收。 */
    boolean add(Route route, RoadData owner) {
        Entry entry = new Entry(route, owner);
        if (byId.putIfAbsent(route.id, entry) != null) {
            return false;
        }
        if (!route.failed()) {
            for (long chunk : route.allChunks()) {
                byChunk.computeIfAbsent(chunk, unused -> new CopyOnWriteArrayList<>()).add(entry);
            }
        }
        return true;
    }

    /** 老存档的路后来才配上桥：引道占的区块也收进来。 */
    void extend(Entry entry) {
        for (long chunk : entry.route().allChunks()) {
            List<Entry> here = byChunk.computeIfAbsent(chunk, unused -> new CopyOnWriteArrayList<>());
            if (!here.contains(entry)) {
                here.add(entry);
            }
        }
    }

    /** 这份存档（一块区域或江湖那一份）已经整份收进来了。 */
    boolean markLoaded(String data) {
        return loaded.add(data);
    }

    int chunks() {
        return byChunk.size();
    }
}
