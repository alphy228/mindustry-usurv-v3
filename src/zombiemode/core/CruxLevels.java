package zombiemode.core;

import arc.math.*;
import arc.struct.*;
import mindustry.content.*;
import mindustry.type.*;

/**
 * Crux level definitions.
 *
 * Level 1:
 * Weighted default unit generation.
 *
 * Levels 2+:
 * Ordered upgrade rolls. Each entry is rolled independently.
 * The first successful roll is selected. If every roll fails,
 * the virtual unit remains unchanged.
 */
public class CruxLevels{

    public static class Entry{
        public final UnitType type;

        /**
         * Fractional probability:
         * 0.45f  = 45%
         * 0.10f  = 10%
         * 0.005f = 0.5%
         */
        public final float chance;

        public Entry(UnitType type, float chance){
            this.type = type;
            this.chance = chance;
        }
    }

    public static final IntMap<Seq<Entry>> levels = new IntMap<>();
    private static int maxLevel = 1;

    static{
        // Level 1: weighted default generation pool.
        define(1,
            e(UnitTypes.dagger,   0.50f),
            e(UnitTypes.crawler,  0.35f),
            e(UnitTypes.mace,     0.15f),
            e(UnitTypes.quasar,   0.002f),
            e(UnitTypes.spiroct,  0.002f),
            e(UnitTypes.fortress, 0.002f)
        );

        // Level 2: ordered upgrade rolls.
        define(2,
            e(UnitTypes.mace,   0.45f),
            e(UnitTypes.nova,   0.35f),
            e(UnitTypes.atrax,  0.10f),
            e(UnitTypes.merui,  0.10f),
            e(UnitTypes.cleroi, 0.01f)
        );

        define(3,
            e(UnitTypes.cleroi,   0.10f),
            e(UnitTypes.atrax,    0.35f),
            e(UnitTypes.renale,   0.25f),
            e(UnitTypes.quasar,   0.05f),
            e(UnitTypes.fortress, 0.05f),
            e(UnitTypes.precept,  0.005f)
        );

        define(4,
            e(UnitTypes.renale,  0.30f),
            e(UnitTypes.quasar,  0.40f),
            e(UnitTypes.scepter, 0.005f)
        );

        define(5,
            e(UnitTypes.anthicus, 0.01f),
            e(UnitTypes.obviate,  0.01f),
            e(UnitTypes.precept,  0.01f)
        );
    }

    private static Entry e(UnitType type, float chance){
        return new Entry(type, chance);
    }

    private static void define(int level, Entry... entries){
        levels.put(level, Seq.with(entries));
        maxLevel = Math.max(maxLevel, level);
    }

    public static int maxLevel(){
        return maxLevel;
    }

    /** Returns the entries for the requested level. */
    public static Seq<Entry> get(int level){
        int clamped = Mathf.clamp(level, 1, maxLevel);
        Seq<Entry> entries = levels.get(clamped);

        return entries != null ? entries : levels.get(1);
    }

    /**
     * Selects a Level 1 unit using weighted random selection.
     *
     * Level 1 entries are relative weights. They do not have to add up
     * to exactly 1.
     */
    public static UnitType pickDefault(){
        Seq<Entry> pool = get(1);

        float total = 0f;

        for(Entry entry : pool){
            if(entry.type != null && entry.chance > 0f){
                total += entry.chance;
            }
        }

        if(total <= 0f){
            return UnitTypes.dagger;
        }

        float roll = Mathf.random(total);
        float accumulated = 0f;

        for(Entry entry : pool){
            if(entry.type == null || entry.chance <= 0f) continue;

            accumulated += entry.chance;

            if(roll <= accumulated){
                return entry.type;
            }
        }

        return pool.peek().type;
    }

    /**
     * Rolls the requested upgrade level in entry order.
     *
     * Returns:
     * - The first UnitType whose chance succeeds.
     * - null if every entry fails.
     *
     * This means an upgrade is not guaranteed.
     */
    public static UnitType rollUpgrade(int level){
        if(level <= 1 || level > maxLevel){
            return null;
        }

        Seq<Entry> entries = levels.get(level);

        if(entries == null || entries.isEmpty()){
            return null;
        }

        for(Entry entry : entries){
            if(entry.type == null || entry.chance <= 0f) continue;

            if(Mathf.chance(Mathf.clamp(entry.chance, 0f, 1f))){
                return entry.type;
            }
        }

        return null;
    }

    /**
     * Creates a unit appropriate for the current level.
     *
     * It starts with Level 1 generation and then performs each upgrade
     * level in order. Failed upgrade rolls leave the current type unchanged.
     */
    public static UnitType spawnForLevel(int level){
        UnitType type = pickDefault();
        int targetLevel = Mathf.clamp(level, 1, maxLevel);

        for(int current = 2; current <= targetLevel; current++){
            UnitType upgraded = rollUpgrade(current);

            if(upgraded != null){
                type = upgraded;
            }
        }

        return type;
    }
}