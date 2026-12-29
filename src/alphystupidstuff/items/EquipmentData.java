package zombiemode.items;

import arc.struct.ObjectIntMap;
import arc.struct.Seq;

/**
 * In-memory player equipment &amp; carry state matching DPCA's slot layout:
 * indices {@code 0..29} are equipped slots and {@code 30..89} are carried slots.
 * Holes are preserved as empty strings so slot positions stay stable.
 * Never persisted to disk or a database.
 */
public final class EquipmentData {
    public int layoutVersion = 2;
    public int equipCapacity = 4;
    public int carryCapacity = 6;
    public int minimumEquipSize = 1;
    public final ObjectIntMap<String> sizes = new ObjectIntMap<>();
    public final Seq<String> equipped = new Seq<>();
    /** Overflow / unequipped owned item counts per item ID. */
    public final ObjectIntMap<String> stash = new ObjectIntMap<>();
}
