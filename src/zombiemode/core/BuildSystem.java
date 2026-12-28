package zombiemode.core;

import arc.*;
import arc.graphics.*;
import arc.math.*;
import arc.struct.*;
import arc.util.*;

import mindustry.content.*;
import mindustry.entities.units.BuildPlan;
import mindustry.game.EventType.*;
import mindustry.game.Team;
import mindustry.gen.*;
import mindustry.net.Administration.ActionType;
import mindustry.net.NetConnection;
import mindustry.type.Item;
import mindustry.world.*;
import mindustry.world.blocks.ConstructBlock.ConstructBuild;
import mindustry.world.blocks.payloads.BuildPayload;
import mindustry.world.blocks.payloads.Payload;
import mindustry.world.blocks.storage.CoreBlock.CoreBuild;
import mindustry.world.modules.ItemModule;

import zombiemode.USurvV3Plugin;

import static mindustry.Vars.*;

public class BuildSystem{

    // ---- config ----
    /** build reach, in tiles, for nearby containers/vaults. */
    static final int reachTiles = 15;
    /** block used for the client-only fake core. */
    static final Block coreBlock = Blocks.coreShard;
    /** centre tile of the client-only core (map corner). */
    static final int coreX = 2, coreY = 2;
    /** half-size of the reserved no-build square around the fake core. */
    static final int reservedRad = 4;
    /** ticks between item pushes to the client core (corrects client prediction drain). */
    static final float itemSyncInterval = 30f;
    /** ticks between full re-sends of the client core itself (robustness). */
    static final float coreRefreshInterval = 300f;
    /** colour of the effect played on stores that items were taken from. */
    static final Color usedColor = Color.valueOf("8cf2ff");

    /** containers/vaults we treat as valid personal item sources. */
    static boolean isStore(Block b){
        return b == Blocks.container || b == Blocks.vault
            || b == Blocks.reinforcedContainer || b == Blocks.reinforcedVault
            || (b != null && "dp-copper-container".equals(b.name));
    }

    public static final class DestroyedCoreSite{
        public final int x, y;
        public DestroyedCoreSite(int x, int y){ this.x = x; this.y = y; }
    }

    private final Seq<DestroyedCoreSite> destroyedCoreSites = new Seq<>();
    private volatile zombiemode.items.TechTreeGate techTreeGate = zombiemode.items.TechTreeGate.UNLOCKED;

    static class PlayerState{
        float buildCounter;
        float itemTimer = Mathf.random(itemSyncInterval); //stagger pushes across players
        float refreshTimer;
        boolean corePlaced;
    }

    final ObjectMap<Player, PlayerState> states = new ObjectMap<>();
    final IntMap<Long> lastUsedFx = new IntMap<>();
    final ObjectSet<Building> seen = new ObjectSet<>();

    /** detached CoreBuild used purely as an inventory vessel for vanilla construct(). */
    CoreBuild proxy;

    public void start(){
        //re-place the client core after ChunkStreamer resends a fresh world (/sync)
        ChunkStreamer.worldResent = player -> {
            PlayerState st = states.get(player);
            if(st != null) st.corePlaced = false;
        };

        Events.on(WorldLoadEvent.class, e -> {
            states.clear();
            lastUsedFx.clear();
            destroyedCoreSites.clear();
            // Coreless mode: prevent vanilla Logic.checkGameOver from ending the match immediately.
            if(state != null && state.rules != null){
                state.rules.canGameOver = false;
            }
            //give the world a moment to finish initialising before editing it
            Timer.schedule(this::setupWorld, 1f);
        });

        Events.on(PlayerJoin.class, e -> states.put(e.player, new PlayerState()));
        Events.on(PlayerLeave.class, e -> states.remove(e.player));

        //nothing may ever be placed on the reserved corner server-side, or chunk
        //loading would overwrite the client-only cores
        netServer.admins.addActionFilter(action ->
            !(action.type == ActionType.placeBlock && action.tile != null
                && inReserved(action.tile.x, action.tile.y)));

        Events.run(Trigger.update, this::update);

        Log.info("[BuildSystem] started (reach=@ tiles, client core=@ at @,@)",
            reachTiles, coreBlock.name, coreX, coreY);
    }

    // ------------------------------------------------------------------ world setup

    void setupWorld(){
        if(!state.isGame()) return;

        //coreless mode: silently remove every server-side core. kill() would explode,
        //and any surviving server core would both re-enable the vanilla builder loop
        //(with the wrong, shared economy) and leak into chunk streaming.
        Seq<Tile> stale = new Seq<>();
        for(Building b : Groups.build){
            if(b instanceof CoreBuild) stale.add(b.tile);
        }
        stale.each(t -> {
            destroyedCoreSites.add(new DestroyedCoreSite(t.x, t.y));
            t.setNet(Blocks.air);
        });

        //reserve the corner so ChunkStreamer never sends anything that would
        //overwrite the client-only cores
        ChunkStreamer.clientOnlyTiles.clear();
        Tile centre = world.tile(coreX, coreY);
        if(centre != null){
            centre.getLinkedTilesAs(coreBlock, t -> ChunkStreamer.clientOnlyTiles.add(t.pos()));
        }

        //vanilla economy rules. with no server cores and finite resources, vanilla
        //BuilderComp disables itself ((core == null && !infinite) -> return), which
        //is exactly what lets the driver below take over. debug mode keeps freebuild.
        state.rules.infiniteResources = Core.settings.getBool(USurvV3Plugin.debugKey, false);
        state.rules.buildSpeedMultiplier = 1f;
        state.rules.canGameOver = false;
        Call.setRules(state.rules);
    }

    // ------------------------------------------------------------------ update

    void update(){
        if(!state.isGame() || state.isPaused() || world.tiles == null) return;

        for(Player player : Groups.player){
            if(player.con == null || !player.con.isConnected()) continue;

            PlayerState st = states.get(player);
            if(st == null) states.put(player, st = new PlayerState()); //map change keeps players

            //server-authoritative vanilla build driver
            Unit unit = player.unit();
            if(unit != null && !player.dead()){
                updateBuilder(player, st, unit);
            }

            //client-only core upkeep
            if(!st.corePlaced || (st.refreshTimer += Time.delta) >= coreRefreshInterval){
                st.refreshTimer = 0f;
                placeClientCore(player, st);
            }else if((st.itemTimer += Time.delta) >= itemSyncInterval){
                st.itemTimer = 0f;
                pushItems(player, gather(player));
            }
        }
    }

    // ------------------------------------------------------------------ build driver
    // mirrors BuilderComp.updateBuildLogic(), which is dead on the server in this mode

    void updateBuilder(Player player, PlayerState st, Unit unit){
        //debug freebuild: the vanilla loop is alive (infinite resources), don't double-build
        if(state.rules.infiniteResources) return;
        if(unit.type.buildSpeed <= 0f || !unit.canBuild() || !unit.updateBuilding) return;

        unit.validatePlans();
        if(unit.plans.isEmpty()) return;

        st.buildCounter += Time.delta;
        if(Float.isNaN(st.buildCounter) || Float.isInfinite(st.buildCounter)) st.buildCounter = 0f;
        st.buildCounter = Math.min(st.buildCounter, 10f);

        int count = 0;
        while(st.buildCounter >= 1f && count++ < 10 && unit.plans.size > 0){
            st.buildCounter -= 1f;
            step(player, unit);
        }
    }

    void step(Player player, Unit unit){
        BuildPlan plan = unit.buildPlan();
        if(plan == null) return;

        Tile tile = world.tile(plan.x, plan.y);
        if(tile == null){
            unit.plans.removeFirst();
            return;
        }

        //vanilla: wait until the unit is in build range
        if(!unit.within(tile.worldx(), tile.worldy(), unit.type.buildRange)) return;

        //keep the client-only core corner clear
        if(!plan.breaking && overlapsReserved(plan)){
            unit.plans.removeFirst();
            return;
        }

        Res res = gather(player);

        if(!(tile.build instanceof ConstructBuild)){
            if(!plan.initialized && !plan.breaking
                && Build.validPlaceIgnoreUnits(plan.block, unit.team, plan.x, plan.y, plan.rotation, true, true)){

                if(!Build.checkNoUnitOverlap(plan.block, plan.x, plan.y)){
                    //a unit is in the way; rotate the plan to the back, like vanilla
                    unit.plans.addLast(unit.plans.removeFirst());
                    return;
                }

                //vanilla gate (BuilderComp 'hasAll'): at least 1 of each required item
                boolean hasAll = !Structs.contains(plan.block.requirements,
                    s -> res.available.get(s.item, 0) < Math.min(Mathf.round(s.amount * state.rules.buildCostMultiplier), 1));

                if(hasAll){
                    Call.beginPlace(unit, plan.block, unit.team, plan.x, plan.y, plan.rotation,
                        plan.block.instantBuild ? plan.config : null);

                    if(plan.block.instantBuild){
                        //vanilla never charges these through construct(); charge directly
                        if(tile.block() == plan.block){
                            for(var s : plan.block.requirements){
                                res.take(s.item, Math.max(0, Mathf.round(s.amount * state.rules.buildCostMultiplier)));
                            }
                        }
                        unit.plans.removeFirst();
                        return;
                    }
                }else{
                    plan.stuck = true;
                    unit.plans.addLast(unit.plans.removeFirst());
                    return;
                }
            }else if(!plan.initialized && plan.breaking && Build.validBreak(unit.team, plan.x, plan.y)){
                Call.beginBreak(unit, unit.team, plan.x, plan.y);
            }else{
                unit.plans.removeFirst();
                return;
            }
        }else if((tile.team() != unit.team && tile.team() != Team.derelict)
            || (!plan.breaking && (((ConstructBuild)tile.build).current != plan.block || tile.build.tile != tile))){
            //someone else's construction, or a different block: drop the plan, like vanilla
            unit.plans.removeFirst();
            return;
        }

        if(!(tile.build instanceof ConstructBuild entity)) return;

        if(!plan.initialized){
            Events.fire(new BuildSelectEvent(tile, unit.team, unit, plan.breaking));
            plan.initialized = true;
        }

        float bs = 1f / entity.buildCost * unit.type.buildSpeed * unit.buildSpeedMultiplier * state.rules.buildSpeed(unit.team);

        //run the EXACT vanilla construction math against this player's pooled
        //inventory by lending it to a detached proxy core for the duration of the call
        CoreBuild core = proxy(unit.team, res);

        if(plan.breaking){
            entity.deconstruct(unit, core, bs);
        }else{
            entity.construct(unit, core, bs, plan.config);
        }

        //settle whatever construct()/deconstruct() did to the proxy against the
        //real sources: consumption is charged, refunds are returned
        settle(res, core);

        plan.stuck = Mathf.equal(plan.progress, entity.progress);
        plan.progress = entity.progress;
    }

    CoreBuild proxy(Team team, Res res){
        if(proxy == null){
            proxy = (CoreBuild)coreBlock.newBuilding();
            proxy.items = new ItemModule();
            proxy.storageCapacity = 1_000_000; //deconstruct() refund headroom
        }
        proxy.team = team;
        proxy.items.clear();
        for(ObjectIntMap.Entry<Item> e : res.available){
            proxy.items.set(e.key, e.value);
        }
        return proxy;
    }

    void settle(Res res, CoreBuild core){
        for(int i = 0; i < content.items().size; i++){
            Item item = content.items().get(i);
            int before = res.available.get(item, 0);
            int after = core.items.get(item);
            if(after < before){
                res.take(item, before - after);  //construction consumed items
            }else if(after > before){
                res.give(item, after - before);  //deconstruction refunded items
            }
        }
    }

    // ------------------------------------------------------------------ inventory

    /** Snapshot of every item source available to a player right now. */
    class Res{
        final Unit unit;
        final ObjectIntMap<Item> available = new ObjectIntMap<>();
        final Seq<Building> stores = new Seq<>();

        Res(Unit unit){ this.unit = unit; }

        /** Removes items from the real sources: unit stack first, then stores. */
        void take(Item item, int amount){
            if(amount <= 0) return;

            if(unit != null && unit.stack != null && unit.stack.item == item && unit.stack.amount > 0){
                int t = Math.min(amount, unit.stack.amount);
                unit.stack.amount -= t;
                amount -= t;
            }

            for(int i = 0; i < stores.size && amount > 0; i++){
                Building b = stores.get(i);
                if(b.items == null) continue;
                int t = Math.min(amount, b.items.get(item));
                if(t > 0){
                    b.items.remove(item, t);
                    amount -= t;
                    markUsed(b);
                    Call.setItem(b, item, b.items.get(item));
                }
            }
        }

        /** Returns refunded items to the real sources: stores first, then the unit. */
        void give(Item item, int amount){
            if(amount <= 0) return;

            for(int i = 0; i < stores.size && amount > 0; i++){
                Building b = stores.get(i);
                if(b.items == null) continue;
                int space = b.block.itemCapacity - b.items.get(item); // per-item, like vanilla
                if(space <= 0) continue;
                int t = Math.min(amount, space);
                b.items.add(item, t);
                amount -= t;
                markUsed(b);
                Call.setItem(b, item, b.items.get(item));
            }

            if(amount > 0 && unit != null && unit.stack != null
                && (unit.stack.amount == 0 || unit.stack.item == item)){
                int t = Math.min(amount, unit.itemCapacity() - unit.stack.amount);
                if(t > 0){
                    unit.stack.item = item;
                    unit.stack.amount += t;
                }
            }
        }
    }

    Res gather(Player player){
        Unit unit = player.unit();
        Res res = new Res(unit);
        if(unit == null || player.dead()) return res;

        //the unit's own carried stack
        if(unit.stack != null && unit.stack.amount > 0){
            add(res, unit.stack.item, unit.stack.amount);
        }

        //containers/vaults carried as payloads inside the unit
        if(unit instanceof Payloadc pay){
            for(Payload p : pay.payloads()){
                if(p instanceof BuildPayload bp && bp.build != null
                    && isStore(bp.build.block) && bp.build.items != null){
                    addStore(res, bp.build);
                }
            }
        }

        //containers/vaults within reach of the unit
        float range = reachTiles * tilesize;
        int tx = unit.tileX(), ty = unit.tileY();
        seen.clear();
        for(int dy = -reachTiles; dy <= reachTiles; dy++){
            for(int dx = -reachTiles; dx <= reachTiles; dx++){
                Tile t = world.tile(tx + dx, ty + dy);
                if(t == null || t.build == null) continue;
                Building b = t.build;
                if(b.team != unit.team || !isStore(b.block) || b.items == null) continue;
                if(!seen.add(b)) continue;            //multiblock dedupe
                if(unit.dst(b) > range) continue;     //true radial distance
                addStore(res, b);
            }
        }

        return res;
    }

    void addStore(Res res, Building b){
        res.stores.add(b);
        for(int i = 0; i < content.items().size; i++){
            Item it = content.items().get(i);
            int amt = b.items.get(it);
            if(amt > 0) add(res, it, amt);
        }
    }

    static void add(Res res, Item item, int amount){
        long sum = (long)res.available.get(item, 0) + amount;
        res.available.put(item, sum >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int)Math.max(0L, sum));
    }

    // ------------------------------------------------------------------ client core

    void placeClientCore(Player player, PlayerState st){
        Tile tile = world.tile(coreX, coreY);
        if(tile == null || player.con == null || !player.con.isConnected()) return;

        //client-only: a targeted SetTile creates the core on this client and
        //nowhere else. the server world stays air here.
        ChunkStreamer.sendSetTile(player.con, tile, coreBlock, player.team(), 0);
        st.corePlaced = true;

        pushItems(player, gather(player));
    }

    /**
     * Pushes this player's pooled inventory into their client-only core.
     * setTileItems resolves the building by POSITION on the client, so no
     * server-side building is needed. Counts are absolute, which also corrects
     * the drain the client's own build prediction applies to its fake core.
     */
    void pushItems(Player player, Res res){
        Tile tile = world.tile(coreX, coreY);
        if(tile == null || player.con == null || !player.con.isConnected()) return;

        int[] pos = {tile.pos()};
        for(int i = 0; i < content.items().size; i++){
            Item item = content.items().get(i);
            sendSetTileItems(player.con, item, res.available.get(item, 0), pos);
        }
    }

    static void sendSetTileItems(NetConnection con, Item item, int amount, int[] positions){
        if(con == null || !con.isConnected()) return;
        SetTileItemsCallPacket packet = new SetTileItemsCallPacket();
        packet.item = item;
        packet.amount = amount;
        packet.positions = positions;
        con.send(packet, true);
    }

    // ------------------------------------------------------------------ public resource API (for Item Shop / Crafting / World Items)

    public Seq<DestroyedCoreSite> getDestroyedCoreSites(){
        return destroyedCoreSites;
    }

    public zombiemode.items.TechTreeGate getTechTreeGate(){
        return techTreeGate;
    }

    public void setTechTreeGate(@Nullable zombiemode.items.TechTreeGate gate){
        this.techTreeGate = gate != null ? gate : zombiemode.items.TechTreeGate.UNLOCKED;
    }

    public void syncClientCoreNow(@Nullable Player player){
        if(player == null || player.con == null || !player.con.isConnected()) return;
        pushItems(player, gather(player));
    }

    public int getAvailableAmount(@Nullable Player player, @Nullable Item item){
        if(player == null || item == null) return 0;
        return gather(player).available.get(item, 0);
    }

    public ObjectIntMap<Item> getAvailableSnapshot(@Nullable Player player){
        ObjectIntMap<Item> out = new ObjectIntMap<>();
        if(player == null) return out;
        Res res = gather(player);
        for(ObjectIntMap.Entry<Item> e : res.available){
            if(e.value > 0) out.put(e.key, e.value);
        }
        return out;
    }

    public int takeItems(@Nullable Player player, @Nullable Item item, int maxAmount){
        if(player == null || item == null || maxAmount <= 0) return 0;
        Res res = gather(player);
        int avail = res.available.get(item, 0);
        int toTake = Math.min(avail, maxAmount);
        if(toTake <= 0) return 0;
        res.take(item, toTake);
        syncClientCoreNow(player);
        return toTake;
    }

    public int giveItems(@Nullable Player player, @Nullable Item item, int amount){
        if(player == null || item == null || amount <= 0) return 0;
        Res res = gather(player);
        int rem = amount;

        // Stores first (matches DPCA's BuildSystem.giveItems contract), then carried stack.
        for(int i = 0; i < res.stores.size && rem > 0; i++){
            Building b = res.stores.get(i);
            if(b.items == null) continue;
            int space = b.block.itemCapacity - b.items.get(item);
            if(space <= 0) continue;
            int t = Math.min(rem, space);
            b.items.add(item, t);
            rem -= t;
            markUsed(b);
            Call.setItem(b, item, b.items.get(item));
        }

        if(rem > 0 && res.unit != null && res.unit.stack != null
            && (res.unit.stack.amount == 0 || res.unit.stack.item == item)){
            int t = Math.min(rem, res.unit.itemCapacity() - res.unit.stack.amount);
            if(t > 0){
                res.unit.stack.item = item;
                res.unit.stack.amount += t;
                rem -= t;
            }
        }

        int deposited = amount - rem;
        if(deposited > 0) syncClientCoreNow(player);
        return deposited;
    }

    public @Nullable Building placeInfiniteItemsContainerNear(@Nullable Player player){
        if(player == null || world == null || world.tiles == null || Blocks.container == null){
            return null;
        }
        Unit unit = PlayerUnitSystem.ownedUnit(player);
        if(unit == null) unit = player.unit();

        int baseX, baseY;
        Team team;
        if(unit != null && !unit.dead()){
            baseX = unit.tileX();
            baseY = unit.tileY();
            team = unit.team;
        }else{
            baseX = mindustry.core.World.toTile(player.x);
            baseY = mindustry.core.World.toTile(player.y);
            if(baseX <= 0 && baseY <= 0){
                baseX = world.width() / 2;
                baseY = world.height() / 2;
            }
            team = player.team();
        }
        if(team == null || team == Team.derelict) team = Team.sharded;

        Tile chosen = findClear2x2Near(baseX, baseY, true);
        if(chosen == null) chosen = findClear2x2Near(baseX, baseY, false);
        if(chosen == null) return null;

        Call.setTile(chosen, Blocks.container, team, 0);
        Building build = chosen.build;
        if(build == null || build.items == null) return null;

        for(int i = 0; i < content.items().size; i++){
            Item item = content.items().get(i);
            if(item.isHidden()) continue;
            build.items.set(item, Integer.MAX_VALUE);
            Call.setItem(build, item, Integer.MAX_VALUE);
        }
        clampItemModuleTotal(build.items, Integer.MAX_VALUE);
        syncClientCoreNow(player);
        return build;
    }

    private @Nullable Tile findClear2x2Near(int cx, int cy, boolean checkFloor){
        for(int rad = 2; rad <= 10; rad++){
            for(int dy = -rad; dy <= rad; dy++){
                for(int dx = -rad; dx <= rad; dx++){
                    if(Math.max(Math.abs(dx), Math.abs(dy)) != rad) continue;
                    int x = cx + dx, y = cy + dy;
                    if(x < 1 || y < 1 || x >= world.width() - 1 || y >= world.height() - 1) continue;
                    if(inReserved(x, y)) continue;
                    Tile t = world.tile(x, y);
                    if(t == null) continue;
                    boolean ok = true;
                    for(int oy = 0; oy < 2 && ok; oy++){
                        for(int ox = 0; ox < 2 && ok; ox++){
                            Tile sub = world.tile(x + ox, y + oy);
                            if(sub == null || sub.block() != Blocks.air || sub.build != null || inReserved(sub.x, sub.y)) ok = false;
                            else if(checkFloor && sub.solid()) ok = false;
                        }
                    }
                    if(ok) return t;
                }
            }
        }
        return null;
    }

    private static void clampItemModuleTotal(ItemModule module, int total){
        try{
            java.lang.reflect.Field f = ItemModule.class.getDeclaredField("total");
            f.setAccessible(true);
            f.setInt(module, total);
        }catch(Throwable ignored){
        }
    }

    // ------------------------------------------------------------------ misc

    public static boolean inReserved(int x, int y){
        return x >= coreX - reservedRad && x <= coreX + reservedRad
            && y >= coreY - reservedRad && y <= coreY + reservedRad;
    }

    static boolean overlapsReserved(BuildPlan plan){
        int s = plan.block.size;
        int ox = plan.x - (s - 1) / 2, oy = plan.y - (s - 1) / 2;
        return ox <= coreX + reservedRad && ox + s - 1 >= coreX - reservedRad
            && oy <= coreY + reservedRad && oy + s - 1 >= coreY - reservedRad;
    }

    void markUsed(Building b){
        long now = Time.millis();
        Long last = lastUsedFx.get(b.id);
        if(last != null && now - last < 250) return; //don't spam
        lastUsedFx.put(b.id, now);
        Call.effect(Fx.mineBig, b.x, b.y, 0f, usedColor);
    }
}
