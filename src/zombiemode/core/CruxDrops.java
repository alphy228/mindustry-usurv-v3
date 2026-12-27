package zombiemode.core;

import arc.Events;
import arc.math.Mathf;
import arc.struct.*;
import arc.util.Time;
import arc.util.Log;

import mindustry.graphics.Layer;
import mindustry.logic.LMarkerControl;
import mindustry.Vars;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.game.EventType.*;
import mindustry.game.Team;
import mindustry.game.MapObjectives.*;
import mindustry.gen.Building;
import mindustry.gen.Call;
import mindustry.gen.Groups;
import mindustry.gen.Unit;
import mindustry.type.Item;
import mindustry.type.UnitType;
import mindustry.world.Block;
import mindustry.world.Build;
import mindustry.world.Tile;
import mindustry.world.blocks.distribution.StackConveyor;

public final class CruxDrops{

    /** Change this before init() if the internal block name is different. */
    public static String dropBlockName = "dp-crux-drop-block";

    /**
     * Tier 1 and tier 2 drops cannot be farther than this many tiles
     * from the unit's death tile.
     */
    public static int lowTierMaxDistance = 2;

    /**
     * How often all buildings are rescanned as a fallback.
     * 30 ticks is approximately half a second at normal speed.
     */
    public static float fullRescanInterval = 30f;

    public static float dropMultiplier = 4f;

    private static boolean badDropBlockLogged;

    private static final Seq<Drop> drops = new Seq<Drop>();

    private static final Seq<Tile> tmpRing = new Seq<>();

    /**
     * Explicit overrides for modded or otherwise unrecognized units.
     */
    private static final ObjectMap<UnitType, TierClass> customUnitTiers =
        new ObjectMap<UnitType, TierClass>();

    private static final ObjectMap<String, TierClass> vanillaUnitTiers =
        new ObjectMap<String, TierClass>();

    /**
     * Positions of known dp-crux-drop-block instances.
     */
    private static final IntSet activeDropSet = new IntSet();
    private static final IntSeq activeDropPositions = new IntSeq();

    private static StackConveyor dropBlock;
    private static boolean initialized;
    private static float rescanTimer;

    static final IntIntMap dropMarkers = new IntIntMap();
    static final IntMap<Item> dropMarkerItems = new IntMap<>();

    private CruxDrops(){
    }

    public static void init(){
        if(initialized) return;

        setupVanillaTiers();

        /*
        * If drops were not added before init(), use the editable
        * configuration below.
        */
        if(drops.isEmpty()){
            configureDrops();
        }

        /*
        * First possible resolve point after content initialization.
        * This may already be too late/early depending on how your mod loads,
        * so all gameplay logic also lazy-resolves with ensureDropBlock().
        */
        Events.on(ContentInitEvent.class, event -> {
            ensureDropBlock();
        });

        Events.on(WorldLoadEvent.class, e -> {
            for(int id : dropMarkers.values().toArray().toArray()) Call.removeMarker(id);
            dropMarkers.clear();
            dropMarkerItems.clear();
        });

        Events.on(UnitDestroyEvent.class, CruxDrops::onUnitDestroyed);

        Events.on(TileChangeEvent.class, event -> {
            if(!ensureDropBlock()) return;

            if(event.tile != null && event.tile.block() == dropBlock){
                track(event.tile.pos());

                /*
                * This runs on each client when setNet() is received,
                * restarting the block-specific deposit cooldown.
                */
                triggerDepositCooldown();
            }
        });

        Events.on(WorldLoadEvent.class, event -> {
            activeDropSet.clear();
            activeDropPositions.clear();
            rescanTimer = 0f;

            /*
            * Your block/content may only be resolvable once a map is loaded.
            */
            ensureDropBlock();

            /*
            * Wait until loaded buildings have been added to Groups.build.
            */
            Time.run(2f, () -> {
                if(ensureDropBlock()){
                    rescanDropBlocks();
                }
            });
        });

        Events.on(ResetEvent.class, event -> {
            activeDropSet.clear();
            activeDropPositions.clear();
            rescanTimer = 0f;
        });

        Events.run(Trigger.update, CruxDrops::updateDropBlocks);

        /*
        * Try once, but do not throw if it is still not present.
        */
        ensureDropBlock();

        initialized = true;
    }

    private static boolean ensureDropBlock(){
        if(dropBlock != null) return true;

        Block resolved = resolveDropBlock();

        if(resolved == null){
            return false;
        }

        if(!(resolved instanceof StackConveyor)){
            if(!badDropBlockLogged){
                badDropBlockLogged = true;

                Log.err(
                    "[CruxDrops] @ must extend StackConveyor, but is @",
                    resolved.name,
                    resolved.getClass().getName()
                );
            }

            return false;
        }

        dropBlock = (StackConveyor)resolved;

        /*
        * Enforce the dedicated drop block's infinite capacity.
        *
        * The actual practical limit is Integer.MAX_VALUE because
        * Mindustry item modules use integer amounts.
        */
        dropBlock.itemCapacity = Integer.MAX_VALUE;

        Log.info("[CruxDrops] Resolved drop block: @", dropBlock.name);

        return true;
    }

    /**
     * -----------------------------------------------------------------
     * DROP CONFIGURATION
     * -----------------------------------------------------------------
     *
     * Each addDrop() entry is one possible item. On a unit death, at
     * most ONE entry is selected:
     *
     *  - Every entry's effective chance for the dead unit's tier is
     *    baseChance * chanceMultiplier(tier), capped at 100%.
     *  - If the sum of all effective chances is <= 1, each entry keeps
     *    its literal probability and the remainder means "no drop".
     *  - If the sum is > 1, one entry is always chosen, weighted by
     *    the chances.
     *
     * The dropped amount is:
     *
     *     baseAmount * amountMultiplier(tier),
     *     then fluctuated by +/- fluctuation(tier).
     *
     * A fluctuation of 0.25 means the final amount is uniformly rolled
     * in the range [75%, 125%] of the computed amount. Use
     * TierValues.same(0f) for exact, deterministic amounts.
     *
     * TierValues order:
     *
     *  1. Serpulo tier 1
     *  2. Serpulo tier 2
     *  3. Serpulo tier 3
     *  4. Erekir tier 1
     *  5. Erekir tier 2
     *  6. Erekir tier 3
     *  7. Shared tier 4
     *  8. Shared tier 5
     */
    private static void configureDrops(){

        /*
        * Shared chance profiles.
        */

        final float commonChance = 0.35f;

        /*
        * Common / low-tier materials become less likely as unit tier rises.
        * These are still allowed on high tiers if they are part of the
        * T4/T5 build-cost pool.
        */
        final TierValues commonDecay = new TierValues(
            1.00f, 0.90f, 0.80f,   // Serpulo T1-T3
            0.95f, 0.85f, 0.75f,   // Erekir  T1-T3
            0.60f, 0.50f           // shared  T4, T5
        );

        /*
        * Same lower-tier commonness, but completely banned from
        * Erekir T3 / T4 / T5.
        *
        * Use this for things that are NOT part of the T4/T5
        * reconstructor/build-cost pool.
        */
        final TierValues commonDecayNoHighTier = new TierValues(
            1.00f, 0.90f, 0.80f,
            0.95f, 0.85f, 0.00f,
            0.00f, 0.00f
        );

        final TierValues commonFluctuation = new TierValues(
            0.20f, 0.20f, 0.25f,
            0.20f, 0.20f, 0.25f,
            0.30f, 0.35f
        );

        /*
        * Tech materials become more relevant on stronger units.
        */
        final TierValues techRise = new TierValues(
            0.45f, 0.70f, 1.00f,
            0.55f, 0.80f, 1.10f,
            1.35f, 1.60f
        );

        final TierValues techFluctuation = new TierValues(
            0.15f, 0.15f, 0.20f,
            0.15f, 0.15f, 0.20f,
            0.25f, 0.30f
        );

        final TierValues rareRise = new TierValues(
            0.00f, 0.15f, 0.60f,
            0.00f, 0.30f, 0.90f,
            1.50f, 2.10f
        );

        final TierValues endgameRise = new TierValues(
            0.00f, 0.00f, 0.20f,
            0.00f, 0.00f, 0.70f,
            1.80f, 2.80f
        );

        /*
        * ---------------------------------------------------------
        * Common Serpulo materials.
        * Erekir units can also drop these.
        * ---------------------------------------------------------
        */

        addDrop(
            Items.copper,
            10,
            commonChance,
            new TierValues(
                1f, 3f, 8f,
                2f, 4f, 6f,
                12f, 20f
            ),
            commonDecay,
            commonFluctuation
        );

        addDrop(
            Items.lead,
            8,
            commonChance,
            new TierValues(
                1f, 3f, 8f,
                2f, 4f, 6f,
                12f, 20f
            ),
            commonDecay,
            commonFluctuation
        );

        /*
        * Graphite should be as common as copper/lead.
        */
        addDrop(
            Items.graphite,
            6,
            commonChance,
            new TierValues(
                1f, 2f, 5f,
                2f, 4f, 6f,
                10f, 18f
            ),
            commonDecay,
            techFluctuation
        );

        /*
        * Sand / scrap / coal are common at low tiers, but are excluded
        * from Erekir T3 and shared T4/T5 because they are not part of the
        * intended high-tier drop pool.
        */
        addDrop(
            Items.sand,
            8,
            commonChance,
            new TierValues(
                1f, 2f, 4f,
                2f, 4f, 0f,
                0f, 0f
            ),
            commonDecayNoHighTier,
            commonFluctuation
        );

        addDrop(
            Items.scrap,
            8,
            commonChance,
            new TierValues(
                1f, 2f, 4f,
                2f, 4f, 0f,
                0f, 0f
            ),
            commonDecayNoHighTier,
            commonFluctuation
        );

        addDrop(
            Items.coal,
            8,
            commonChance,
            new TierValues(
                1f, 2f, 4f,
                2f, 4f, 0f,
                0f, 0f
            ),
            commonDecayNoHighTier,
            commonFluctuation
        );

        /*
        * Titanium should share the same chance behavior as copper/lead.
        * It just has smaller amounts and no Serpulo T1 amount.
        */
        addDrop(
            Items.titanium,
            5,
            commonChance,
            new TierValues(
                1f, 1f, 3f,
                1f, 2f, 4f,
                8f, 14f
            ),
            commonDecay,
            techFluctuation
        );

        /*
        * ---------------------------------------------------------
        * Higher-tech Serpulo materials.
        * These stay valid for Erekir T3 / T4 / T5 because they fit
        * the intended high-tier drop pool.
        * ---------------------------------------------------------
        */

        addDrop(
            Items.silicon,
            6,
            0.18f,
            new TierValues(
                1f, 2f, 5f,
                2f, 4f, 7f,
                12f, 22f
            ),
            techRise,
            techFluctuation
        );

        addDrop(
            Items.metaglass,
            4,
            0.12f,
            new TierValues(
                1f, 2f, 4f,
                1f, 3f, 5f,
                8f, 14f
            ),
            techRise,
            techFluctuation
        );

        addDrop(
            Items.thorium,
            4,
            0.06f,
            new TierValues(
                0f, 0f, 1f,
                0f, 1f, 2f,
                6f, 12f
            ),
            rareRise,
            new TierValues(
                0f, 0f, 0.10f,
                0f, 0.10f, 0.15f,
                0.20f, 0.25f
            )
        );

        addDrop(
            Items.plastanium,
            3,
            0.05f,
            new TierValues(
                0f, 0f, 1f,
                0f, 1f, 2f,
                5f, 10f
            ),
            rareRise,
            new TierValues(
                0f, 0f, 0.10f,
                0f, 0.10f, 0.15f,
                0.15f, 0.20f
            )
        );

        addDrop(
            Items.phaseFabric,
            2,
            0.025f,
            new TierValues(
                0f, 0f, 0f,
                0f, 0f, 1f,
                3f, 7f
            ),
            endgameRise,
            new TierValues(
                0f, 0f, 0f,
                0f, 0f, 0.10f,
                0.10f, 0.15f
            )
        );

        addDrop(
            Items.surgeAlloy,
            2,
            0.02f,
            new TierValues(
                0f, 0f, 0f,
                0f, 0f, 1f,
                3f, 6f
            ),
            endgameRise,
            new TierValues(
                0f, 0f, 0f,
                0f, 0f, 0.10f,
                0.10f, 0.15f
            )
        );
    }

    /**
     * Registers an item drop without amount fluctuation.
     */
    public static Drop addDrop(
        Item item,
        int baseAmount,
        float baseChance,
        TierValues amountMultipliers,
        TierValues chanceMultipliers
    ){
        return addDrop(
            item,
            baseAmount,
            baseChance,
            amountMultipliers,
            chanceMultipliers,
            TierValues.same(0f)
        );
    }

    /**
     * Registers an item drop.
     *
     * @param amountFluctuation per-tier +/- fraction applied to the
     *        final amount. 0.25 means the amount is rolled uniformly
     *        between 75% and 125% of the computed amount. Values are
     *        clamped to [0, 1].
     */
    public static Drop addDrop(
        Item item,
        int baseAmount,
        float baseChance,
        TierValues amountMultipliers,
        TierValues chanceMultipliers,
        TierValues amountFluctuation
    ){
        Drop drop = new Drop(
            item,
            baseAmount,
            baseChance,
            amountMultipliers,
            chanceMultipliers,
            amountFluctuation
        );

        drops.add(drop);
        return drop;
    }

    /**
     * Removes every configured item drop.
     */
    public static void clearDrops(){
        drops.clear();
    }

    /**
     * Assigns a tier to a custom/modded unit.
     *
     * This override is checked before the vanilla name mappings.
     */
    public static void setTier(UnitType unit, TierClass tier){
        if(unit == null) return;

        if(tier == null){
            customUnitTiers.remove(unit);
        }else{
            customUnitTiers.put(unit, tier);
        }
    }

    private static void onUnitDestroyed(UnitDestroyEvent event){
        if(!ensureDropBlock()) return;

        Unit unit = event.unit;

        if(unit == null || unit.type == null || unit.team != Team.crux){
            return;
        }

        TierClass tier = getTier(unit.type);

        /*
         * Unknown/special units do not drop anything until assigned
         * through setTier().
         */
        if(tier == null) return;

        Drop chosen = selectDrop(tier);
        if(chosen == null) return;

        /*
         * The fluctuated, final amount for this specific drop.
         */
        int amount = chosen.rollAmountFor(tier);
        if(amount <= 0) return;

        final float deathX = unit.x;
        final float deathY = unit.y;
        final TierClass deathTier = tier;
        final Item item = chosen.item;
        final int finalAmount = amount;

        /*
         * Wait one tick so the destroyed unit has been removed before
         * checking the death tile.
         */
        Time.run(1f, () -> createDrop(
            deathX,
            deathY,
            deathTier,
            item,
            finalAmount
        ));
    }

    /**
     * Selects no more than one item because StackConveyor is intended
     * to contain one item type.
     *
     * If the total effective chance is <= 1:
     *     each entry receives its literal probability and the unused
     *     probability produces no drop.
     *
     * If the total effective chance is > 1:
     *     one entry is always selected using the chances as weights.
     */
    private static Drop selectDrop(TierClass tier){
        float total = 0f;

        for(Drop drop : drops){
            if(
                drop == null
                    || drop.item == null
                    || drop.baseAmountFor(tier) <= 0
            ){
                continue;
            }

            total += drop.chanceFor(tier);
        }

        if(total <= 0f) return null;

        float selectionRange = Math.max(1f, total);
        float roll = Mathf.random() * selectionRange;

        /*
         * The remaining probability below 100% means no drop.
         */
        if(roll >= total) return null;

        for(Drop drop : drops){
            if(
                drop == null
                    || drop.item == null
                    || drop.baseAmountFor(tier) <= 0
            ){
                continue;
            }

            roll -= drop.chanceFor(tier);

            if(roll < 0f){
                return drop;
            }
        }

        return null;
    }

    private static void createDrop(
        float deathX,
        float deathY,
        TierClass tier,
        Item item,
        int amount
    ){
        Tile target = findDropTile(deathX, deathY, tier);
        if(target == null) return;

        /*
         * setNet synchronizes the new block to clients.
         */
        target.setNet(dropBlock, Team.derelict, 0);

        Building building = target.build;

        if(
            building == null
                || building.block != dropBlock
                || building.items == null
        ){
            if(target.block() == dropBlock){
                target.removeNet();
            }

            return;
        }

        /*
         * The block is new and dedicated to one drop, so guarantee
         * that it contains only this item.
         */
        building.items.clear();
        building.items.set(item, amount);

        initializeStackState(building, item);
        track(target.pos());

        /*
         * Restart the host client's deposit cooldown at the point the
         * block is filled. Remote clients also get this through the
         * TileChangeEvent listener.
         */
        triggerDepositCooldown();

        /*
         * Send the item amount after the block-placement packet has
         * had one tick to arrive. The server already has the amount.
         */
        if(Vars.net.server()){
            final int position = target.pos();

            Time.run(1f, () -> {
                Building current = Vars.world.build(position);

                if(
                    current == null
                        || current.block != dropBlock
                        || current.items == null
                ){
                    return;
                }

                int currentAmount = current.items.get(item);

                if(currentAmount > 0){
                    Call.setItem(current, item, currentAmount);   // keep — sets + syncs the item module
                    setDropMarker(current, item, currentAmount);   // draw the icon via marker
                }else{
                    setDropMarker(current, item, 0);               // clear the marker when empty
                }
            });
        }
    }

    /**
     * Searches the unit's death tile first.
     *
     * T1/T2:
     *     Search only up to lowTierMaxDistance using Euclidean tile
     *     distance.
     *
     * T3/T4/T5:
     *     Keep searching outward until the entire map has been checked.
     */
    private static Tile findDropTile(
        float deathX,
        float deathY,
        TierClass tier
    ){
        Tile origin = Vars.world.tileWorld(deathX, deathY);
        if(origin == null) return null;

        int originX = origin.x;
        int originY = origin.y;

        int distanceToEdge = Math.max(
            Math.max(originX, Vars.world.width() - 1 - originX),
            Math.max(originY, Vars.world.height() - 1 - originY)
        );

        boolean highTier = tier.tier >= 3;

        int maxRadius = highTier
            ? distanceToEdge
            : Math.max(0, lowTierMaxDistance);

        int lowTierDistanceSquared =
            lowTierMaxDistance * lowTierMaxDistance;

        Seq<Tile> ring = tmpRing;

        for(int radius = 0; radius <= maxRadius; radius++){
            ring.clear();

            for(int dx = -radius; dx <= radius; dx++){
                for(int dy = -radius; dy <= radius; dy++){
                    /*
                     * Only include the outer edge of this square ring.
                     */
                    if(
                        radius != 0
                            && Math.max(Math.abs(dx), Math.abs(dy)) != radius
                    ){
                        continue;
                    }

                    /*
                     * Enforce the literal two-tile Euclidean limit for
                     * tier 1 and tier 2 units.
                     */
                    if(
                        !highTier
                            && dx * dx + dy * dy > lowTierDistanceSquared
                    ){
                        continue;
                    }

                    Tile candidate = Vars.world.tile(
                        originX + dx,
                        originY + dy
                    );

                    if(candidate != null){
                        ring.add(candidate);
                    }
                }
            }

            /*
             * Avoid always favoring the same direction while still
             * searching the nearest ring first.
             */
            ring.shuffle();

            for(Tile candidate : ring){
                if(canPlaceWithoutDestroying(candidate.x, candidate.y)){
                    return candidate;
                }
            }
        }

        return null;
    }


    private static boolean canPlaceWithoutDestroying(int x, int y){
        Tile tile = Vars.world.tile(x, y);

        return tile != null && tile.block() == Blocks.air;
    }

    /**
     * StackConveyor needs lastItem and link initialized in addition to
     * the ItemModule amount.
     */
    private static void initializeStackState(
        Building building,
        Item preferredItem
    ){
        if(!(building instanceof StackConveyor.StackConveyorBuild)){
            return;
        }

        StackConveyor.StackConveyorBuild stack =
            (StackConveyor.StackConveyorBuild)building;

        Item item = preferredItem;

        if(
            item == null
                || building.items == null
                || !building.items.has(item)
        ){
            item = building.items == null
                ? null
                : building.items.first();
        }

        if(item == null){
            stack.lastItem = null;
            stack.link = -1;
            return;
        }

        stack.lastItem = item;

        if(stack.link == -1){
            stack.link = building.tile.pos();
        }
    }

    /**
     * Initializes missing client-side StackConveyor state and removes
     * empty drop blocks on the authoritative server.
     */
    private static void updateDropBlocks(){
        if(dropBlock == null) return;

        for(int i = activeDropPositions.size - 1; i >= 0; i--){
            int position = activeDropPositions.get(i);
            Building building = Vars.world.build(position);

            if(building == null || building.block != dropBlock){
                if(!Vars.net.client()){
                    clearDropMarker(position);
                }

                activeDropSet.remove(position);
                activeDropPositions.removeIndex(i);
                continue;
            }

            initializeStackState(building, null);

            if(!Vars.net.client()){
                Item markerItem =
                    building.items == null ? null : building.items.first();

                int markerAmount =
                    markerItem == null ? 0 : building.items.get(markerItem);

                /*
                * Creates missing markers and clears them as soon as the
                * final item is removed.
                */
                setDropMarker(building, markerItem, markerAmount);

                if(markerAmount <= 0){
                    building.tile.removeNet();
                    activeDropSet.remove(position);
                    activeDropPositions.removeIndex(i);
                }
            }
        }
    }

    /**
     * Finds drop blocks that were loaded from a save or created by
     * something other than this class.
     */
    private static void rescanDropBlocks(){
        if(dropBlock == null) return;

        for(Building building : Groups.build){
            if(building != null && building.block == dropBlock){
                track(building.tile.pos());
                initializeStackState(building, null);
            }
        }
    }

    private static void track(int position){
        if(!activeDropSet.contains(position)){
            activeDropSet.add(position);
            activeDropPositions.add(position);
        }
    }

    /**
     * Restarts the player's global item-deposit timer. With the block's
     * depositCooldown set to 999999, this starts that 999999-second
     * block-specific lock from the moment the drop block is filled.
     */
    private static void triggerDepositCooldown(){
        if(
            Vars.headless
                || Vars.control == null
                || Vars.control.input == null
                || Vars.state == null
                || Vars.state.rules == null
        ){
            return;
        }

        Vars.control.input.itemDepositCooldown =
            Vars.state.rules.itemDepositCooldown;
    }

    private static TierClass getTier(UnitType type){
        TierClass custom = customUnitTiers.get(type);

        if(custom != null){
            return custom;
        }

        return vanillaUnitTiers.get(type.name);
    }

    private static void setupVanillaTiers(){
        vanillaUnitTiers.clear();

        /*
         * Serpulo tier 1.
         */
        mapTier(
            TierClass.SERPULO_T1,
            "dagger",
            "crawler",
            "flare",
            "nova",
            "mono",
            "alpha"
        );

        /*
         * Serpulo tier 2.
         */
        mapTier(
            TierClass.SERPULO_T2,
            "mace",
            "atrax",
            "horizon",
            "pulsar",
            "poly",
            "minke",
            "oxynoe",
            "beta",            
            "risso",
            "retusa"
        );

        /*
         * Serpulo tier 3.
         */
        mapTier(
            TierClass.SERPULO_T3,
            "fortress",
            "spiroct",
            "zenith",
            "quasar",
            "mega",
            "bryde",
            "cyerce",
            "gamma"
        );

        /*
         * Erekir tier 1.
         *
         * Evoke is included as the Erekir core unit.
         */
        mapTier(
            TierClass.EREKIR_T1,
            "stell",
            "merui",
            "elude",
            "evoke"
        );

        /*
         * Erekir tier 2.
         */
        mapTier(
            TierClass.EREKIR_T2,
            "locus",
            "cleroi",
            "avert",
            "incite"
        );

        /*
         * Erekir tier 3.
         */
        mapTier(
            TierClass.EREKIR_T3,
            "precept",
            "anthicus",
            "obviate",
            "emanate"
        );

        /*
         * Shared tier 4.
         */
        mapTier(
            TierClass.TIER_4,

            // Serpulo
            "scepter",
            "arkyid",
            "antumbra",
            "vela",
            "quad",
            "sei",
            "aegires",

            // Erekir
            "vanquish",
            "tecta",
            "quell"
        );

        /*
         * Shared tier 5.
         */
        mapTier(
            TierClass.TIER_5,

            // Serpulo
            "reign",
            "toxopid",
            "eclipse",
            "corvus",
            "oct",
            "omura",
            "navanax",

            // Erekir
            "conquer",
            "collaris",
            "disrupt"
        );
    }

    private static void mapTier(TierClass tier, String... names){
        for(String name : names){
            vanillaUnitTiers.put(name, tier);
        }
    }

    /**
     * Finds either the exact block name or a mod-prefixed version such
     * as "my-mod-dp-crux-drop-block".
     */
    private static Block resolveDropBlock(){
        Block suffixMatch = null;

        for(Block block : Vars.content.blocks()){
            if(block.name.equals(dropBlockName)){
                return block;
            }

            if(block.name.endsWith("-" + dropBlockName)){
                suffixMatch = block;
            }
        }

        return suffixMatch;
    }

    public enum TierClass{
        SERPULO_T1(1),
        SERPULO_T2(2),
        SERPULO_T3(3),

        EREKIR_T1(1),
        EREKIR_T2(2),
        EREKIR_T3(3),

        TIER_4(4),
        TIER_5(5);

        public final int tier;

        TierClass(int tier){
            this.tier = tier;
        }
    }

    /**
     * Eight multipliers:
     *
     * Serpulo T1/T2/T3,
     * Erekir T1/T2/T3,
     * shared T4/T5.
     */
    public static final class TierValues{
        public final float serpuloT1;
        public final float serpuloT2;
        public final float serpuloT3;

        public final float erekirT1;
        public final float erekirT2;
        public final float erekirT3;

        public final float tier4;
        public final float tier5;

        public TierValues(
            float serpuloT1,
            float serpuloT2,
            float serpuloT3,
            float erekirT1,
            float erekirT2,
            float erekirT3,
            float tier4,
            float tier5
        ){
            this.serpuloT1 = serpuloT1;
            this.serpuloT2 = serpuloT2;
            this.serpuloT3 = serpuloT3;

            this.erekirT1 = erekirT1;
            this.erekirT2 = erekirT2;
            this.erekirT3 = erekirT3;

            this.tier4 = tier4;
            this.tier5 = tier5;
        }

        public static TierValues same(float value){
            return new TierValues(
                value, value, value,
                value, value, value,
                value, value
            );
        }

        public float get(TierClass tier){
            switch(tier){
                case SERPULO_T1:
                    return serpuloT1;

                case SERPULO_T2:
                    return serpuloT2;

                case SERPULO_T3:
                    return serpuloT3;

                case EREKIR_T1:
                    return erekirT1;

                case EREKIR_T2:
                    return erekirT2;

                case EREKIR_T3:
                    return erekirT3;

                case TIER_4:
                    return tier4;

                case TIER_5:
                    return tier5;

                default:
                    return 0f;
            }
        }
    }

    public static final class Drop{
        public final Item item;

        public int baseAmount;
        public float baseChance;

        public TierValues amountMultipliers;
        public TierValues chanceMultipliers;

        /**
         * Per-tier +/- fraction applied to the computed amount.
         *
         * 0f    = exact amounts.
         * 0.25f = final amount rolled uniformly in [75%, 125%].
         *
         * Values are clamped to [0, 1] when rolling.
         */
        public TierValues amountFluctuation;

        public Drop(
            Item item,
            int baseAmount,
            float baseChance,
            TierValues amountMultipliers,
            TierValues chanceMultipliers
        ){
            this(
                item,
                baseAmount,
                baseChance,
                amountMultipliers,
                chanceMultipliers,
                TierValues.same(0f)
            );
        }

        public Drop(
            Item item,
            int baseAmount,
            float baseChance,
            TierValues amountMultipliers,
            TierValues chanceMultipliers,
            TierValues amountFluctuation
        ){
            this.item = item;
            this.baseAmount = baseAmount;
            this.baseChance = baseChance;

            this.amountMultipliers = amountMultipliers == null
                ? TierValues.same(1f)
                : amountMultipliers;

            this.chanceMultipliers = chanceMultipliers == null
                ? TierValues.same(1f)
                : chanceMultipliers;

            this.amountFluctuation = amountFluctuation == null
                ? TierValues.same(0f)
                : amountFluctuation;
        }

        /**
         * Deterministic amount before fluctuation. Used to decide
         * whether the drop is possible at all for a tier.
         */
        public int baseAmountFor(TierClass tier){
            float globalMultiplier = Math.max(0f, dropMultiplier);

            double scaled =
                baseAmount
                    * (double)amountMultipliers.get(tier)
                    * (double)globalMultiplier;

            long rounded = Math.round(scaled);

            if(rounded <= 0L){
                return 0;
            }

            return (int)Math.min(Integer.MAX_VALUE, rounded);
        }

        /**
         * Final, randomized amount including per-tier fluctuation.
         *
         * A nonzero base amount never fluctuates below 1 so a
         * successful drop roll always yields something.
         */
        public int rollAmountFor(TierClass tier){
            int base = baseAmountFor(tier);

            if(base <= 0){
                return 0;
            }

            float fluctuation = Mathf.clamp(
                amountFluctuation.get(tier),
                0f,
                1f
            );

            if(fluctuation <= 0f){
                return base;
            }

            /*
             * Uniform roll in [1 - f, 1 + f].
             */
            float factor = 1f + Mathf.random(-fluctuation, fluctuation);

            long rolled = Math.round(base * (double)factor);

            if(rolled < 1L){
                rolled = 1L;
            }

            return (int)Math.min(Integer.MAX_VALUE, rolled);
        }

        public float chanceFor(TierClass tier){
            float chance =
                baseChance * chanceMultipliers.get(tier);

            /*
             * Each entry's literal chance is capped at 100%.
             * Multiple entries may still have a combined total above 1.
             */
            return Math.max(0f, Math.min(1f, chance));
        }
    }

    static int dropMarkerId(int pos){
        return 0x0BD0_0000 ^ pos;
    }

    static void setDropMarker(Building current, Item item, int amount){
        int pos = current.tile.pos();
        int id = dropMarkerId(pos);

        if(item == null || amount <= 0){
            clearDropMarker(pos);
            return;
        }

        Item shown = dropMarkerItems.get(pos);

        if(!dropMarkers.containsKey(pos) || shown != item){
            if(dropMarkers.containsKey(pos)){
                Call.removeMarker(id);
            }

            TextureMarker marker = new TextureMarker(
                "item-" + item.name,
                current.x,
                current.y,
                6f,
                6f
            );

            marker.minimap = false;
            marker.control(
                LMarkerControl.drawLayer,
                Layer.blockOver,
                Double.NaN,
                Double.NaN
            );

            Call.createMarker(id, marker);

            dropMarkers.put(pos, id);
            dropMarkerItems.put(pos, item);
        }
    }

    private static void clearDropMarker(int pos){
        if(!dropMarkers.containsKey(pos)) return;

        Call.removeMarker(dropMarkerId(pos));
        dropMarkers.remove(pos);
        dropMarkerItems.remove(pos);
    }
}