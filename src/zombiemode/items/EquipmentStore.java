package zombiemode.items;

import arc.struct.ObjectMap;
import arc.util.Nullable;
import mindustry.gen.Player;

/**
 * Purely in-memory, per-match item/loadout store keyed by player UUID.
 * Survives disconnect/reconnect within the same match, and is cleared completely
 * on {@code WorldLoadEvent} or server restart. No SQLite, accounts, or disk persistence.
 */
public final class EquipmentStore {
    private final ObjectMap<String, EquipmentData> byUuid = new ObjectMap<>();

    public EquipmentData getOrCreate(@Nullable Player player) {
        if (player == null || player.uuid() == null) {
            return new EquipmentData();
        }
        return getOrCreate(player.uuid());
    }

    public EquipmentData getOrCreate(String uuid) {
        EquipmentData existing = byUuid.get(uuid);
        if (existing != null) return existing;
        EquipmentData fresh = new EquipmentData();
        byUuid.put(uuid, fresh);
        return fresh;
    }

    public @Nullable EquipmentData get(@Nullable String uuid) {
        return uuid == null ? null : byUuid.get(uuid);
    }

    public void save(Player player, EquipmentData data) {
        if (player == null || player.uuid() == null || data == null) return;
        byUuid.put(player.uuid(), copyOf(data));
    }

    public void remove(@Nullable String uuid) {
        if (uuid != null) byUuid.remove(uuid);
    }

    public void clear() {
        byUuid.clear();
    }

    public static EquipmentData copyOf(EquipmentData src) {
        EquipmentData copy = new EquipmentData();
        copy.layoutVersion = src.layoutVersion;
        copy.equipCapacity = src.equipCapacity;
        copy.carryCapacity = src.carryCapacity;
        copy.minimumEquipSize = src.minimumEquipSize;
        copy.sizes.putAll(src.sizes);
        copy.equipped.addAll(src.equipped);
        copy.stash.putAll(src.stash);
        return copy;
    }
}
