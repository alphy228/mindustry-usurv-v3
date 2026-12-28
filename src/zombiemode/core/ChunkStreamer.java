package zombiemode.core;

import arc.math.*;
import arc.math.geom.*;
import arc.func.Cons;
import arc.*;
import arc.struct.*;
import arc.util.*;
import arc.util.io.*;
import java.io.DataOutputStream;
import java.io.IOException;
import mindustry.content.Blocks;
import mindustry.content.Items;
import mindustry.game.EventType.*;
import mindustry.game.Team;
import mindustry.gen.*;
import mindustry.net.NetConnection;
import mindustry.type.Item;
import mindustry.world.*;
import mindustry.world.blocks.power.PowerNode;

import static mindustry.Vars.*;

public class ChunkStreamer{

    /** System property set by TeamPatcher once NetworkIO.writeWorld() has been rewritten. */
    static final String MAP_PATCHED_PROP = "zombiemode.mappatcher.patched";

    static ChunkStreamer instance;

    static final int chunk = 12;
    static final int view = 130;
    static final int loadRad = view / 2;
    static final int unloadRad = loadRad + chunk;

    static final float scanInterval = 3f;
    static final int buildsPerTick = 100; // Reduced from 69420 to prevent network bandwidth spikes

    /** Target batch payload size (matches NetServer.maxSnapshotSize). */
    static final int maxSnapshotBatchBytes = 800;
    /** Hard cap per BlockSnapshotCallPacket (safely below ArcNet's 16384-byte client read buffer). */
    static final int maxSnapshotPacketBytes = 15000;

    static final int panicSteps = 8;
    static final int urgentSteps = 4;
    static final int normalSteps = 2;
    static final int calmSteps = 1;
    static final float panicDist = 24f;
    static final float urgentDist = 56f;
    static final float normalDist = 90f;

    static final float velLookahead = 30f;

    /** Must match the floor written by WorldDataPatcher.writeHiddenMap(). */
    static Block hiddenFloor = Blocks.snow;

    /** Tile positions that exist only on clients (e.g. BuildSystem's per-player fake cores).
     * The streamer must never send anything that would overwrite them. */
    public static final IntSet clientOnlyTiles = new IntSet();

    static boolean isWorldProcessor(Tile t){
        return t != null && t.block() == Blocks.worldProcessor;
    }

    static boolean isWorldProcessor(Building b){
        return b != null && b.block == Blocks.worldProcessor;
    }

    /** Called after a player receives a fresh (censored) world via /sync, so other systems
     * can re-send their client-only state (e.g. BuildSystem re-placing the fake core). */
    public static @Nullable Cons<Player> worldResent;

    /** Additional listeners invoked after a player receives a fresh (censored) world. */
    private static final Seq<Cons<Player>> worldResentListeners = new Seq<>();

    public static void addWorldResentListener(Cons<Player> listener){
        if(listener != null && !worldResentListeners.contains(listener, true)){
            worldResentListeners.add(listener);
        }
    }

    private static void notifyWorldResent(Player player){
        if(worldResent != null) worldResent.get(player);
        for(int i = 0; i < worldResentListeners.size; i++){
            worldResentListeners.get(i).get(player);
        }
    }

    /** FT carrier unit id -> exact owning client connection.
     * Using NetConnection instead of UUID prevents two live test clients with the same UUID
     * from both being treated as the owner and getting unconditional visibility. */
    public static final IntMap<NetConnection> fastTravelOwners = new IntMap<>();

    // Reusable set of node tile positions whose configs must be re-sent after a chunk load.
    static final IntSet tmpNodeResend = new IntSet();

    static boolean isPowerNode(Building b){
        //covers power node, large power node, surge tower
        return b.block instanceof PowerNode && b.block.configurable;
    }

    static class Job{
        final int id;
        final boolean load;
        int phase;

        Seq<Building> builds;
        int buildIndex;

        Job(int id, boolean load){ this.id = id; this.load = load; }
    }

    static class ViewState{
        final IntSet loaded = new IntSet();
        final IntSet pendingLoad = new IntSet();
        final IntSet pendingHide = new IntSet();
        final Queue<Job> jobs = new Queue<>();
        final IntSet everLoaded = new IntSet();

        int steps = normalSteps;
        int lastCx = -1, lastCy = -1;
    }

    static Block[] chunkFloors;
    static Block[] chunkBlocks;

    /** True once the agent has confirmed NetworkIO.writeWorld() is patched. */
    boolean gateActive;

    final ObjectMap<Player, ViewState> states = new ObjectMap<>();

    // Reusable collections to prevent garbage allocation on chunk load/unload
    static final ObjectMap<Block, IntSeq> tmpFloors = new ObjectMap<>();
    static final ObjectMap<Block, IntSeq> tmpOverlays = new ObjectMap<>();
    static final LongMap<IntSeq> tmpTerrain = new LongMap<>();
    static final Seq<IntSeq> seqPool = new Seq<>();
    static int seqPoolIndex = 0;
    static final IntSeq tmpErase = new IntSeq();
    static final IntSeq tmpAll = new IntSeq(chunk * chunk);
    static final LongSeq tmpKeys = new LongSeq();

    // Reusable buffers for encoding reliable BlockSnapshotCallPackets
    static final ReusableByteOutStream tmpEntryStream = new ReusableByteOutStream(256);
    static final DataOutputStream tmpEntryOut = new DataOutputStream(tmpEntryStream);
    static final Writes tmpEntryWrites = new Writes(tmpEntryOut);
    static final ReusableByteOutStream tmpBatchStream = new ReusableByteOutStream(maxSnapshotBatchBytes + 128);
    static short tmpBatchCount = 0;

    /** Reusable list of currently alive fast travel carrier units. */
    final Seq<Unit> tmpFastTravelUnits = new Seq<>(false);

    public void start(){
        instance = this;

        // Force NetworkIO to load so its transformer runs and sets MAP_PATCHED_PROP.
        try{
            Class.forName("mindustry.net.NetworkIO", false, net.getClass().getClassLoader());
        }catch(Throwable t){
            Log.err("[ChunkStreamer] failed to load NetworkIO for patch verification", t);
        }

        gateActive = Boolean.parseBoolean(System.getProperty(MAP_PATCHED_PROP, "false"));

        if(!gateActive){
            Log.err("[ChunkStreamer] world-map patch is not active; joining players may receive the real map.");
        }

        installSyncGate();

        Events.on(WorldLoadEvent.class, e -> {
            states.clear();
            fastTravelOwners.clear();
            rebuildChunkMasks();
        });

        Events.on(PlayerLeave.class, e -> states.remove(e.player));

        Events.on(PlayerJoin.class, e -> {
            if(gateActive){
                states.put(e.player, new ViewState());
            }else{
                markAllLoaded(e.player);
            }
        });

        Events.on(TileChangeEvent.class, e -> {
            if(states.isEmpty()) return;
            Tile tile = e.tile;
            Core.app.post(() -> concealTileFromHiddenPlayers(tile));
        });

        Events.on(PlayEvent.class, e -> {
            if(!net.server()) return;

            //WorldReloader.begin() calls logic.reset() which runs Groups.clear(),
            //so at this point Groups.player is empty. WorldReloader.end() re-adds
            //players synchronously after PlayEvent, inside the same reload runnable,
            //and by the time this posted task runs on the next frame Groups.player
            //is repopulated and the censored world data has already been sent.
            Core.app.post(() -> {
                for(Player p : Groups.player){
                    if(p.con == null || !p.con.isConnected()) continue;

                    if(gateActive){
                        states.put(p, new ViewState());
                    }else{
                        markAllLoaded(p);
                    }

                    //client-only state (fake cores etc.) was wiped by the world resend
                    notifyWorldResent(p);
                }
            });
        });

        Events.run(Trigger.update, this::update);

        // World may already be loaded when this plugin initializes.
        if(world.tiles != null){
            rebuildChunkMasks();
        }

        for(Player player : Groups.player){
            if(gateActive){
                states.put(player, new ViewState());
            }else{
                markAllLoaded(player);
            }
        }

        Log.info("[ChunkStreamer] started: @x@ view, @x@ chunks, gate=@", view, view, chunk, chunk, gateActive);
    }


    void markAllLoaded(Player player){
        ViewState st = new ViewState();

        if(world.tiles != null){
            for(int i = 0; i < chunksX() * chunksY(); i++){
                st.loaded.add(i);
            }
        }

        states.put(player, st);
    }

    /** True if the given block is the fast-travel station block. */
    static boolean isFastTravelStation(Block block){
        return block != null
            && (
                block.name.equals(FastTravelSystem.STATION_BLOCK_NAME)
                    || block.name.endsWith("ft-station")
            );
    }

    /** True if the given unit is a fast-travel carrier. */
    static boolean isFastTravelUnit(Unit unit){
        return unit != null
            && unit.type != null
            && (
                unit.type.name.equals(FastTravelSystem.UNIT_TYPE_NAME)
                    || unit.type.name.endsWith("fast-travel")
            );
    }

    /**
     * Call immediately after a fast-travel carrier is spawned (unit.add()),
     * and again whenever ownership transfers (carrier reuse).
     * Removes it from the global sync group so it never enters a world
     * snapshot; visibility is then handled per-player via localEntities in
     * updateFastTravelUnitVisibility(). The exact NetConnection guarantees
     * only that client sees their own carrier, even while boarding.
     */
    public static void manageFastTravelUnit(Unit unit, Player owner){
        if(unit == null) return;

        // Keep the real server entity in Groups.unit, but prevent global syncing.
        Groups.sync.remove(unit);

        if(owner == null || owner.con == null || !owner.con.isConnected()){
            fastTravelOwners.remove(unit.id);
        }else{
            fastTravelOwners.put(unit.id, owner.con);
        }
    }

    static void sendSetItem(NetConnection con, Building build, Item item, int amount){
        if(con == null || !con.isConnected() || build == null || build.items == null) return;

        SetItemCallPacket packet = new SetItemCallPacket();
        packet.build = build;
        packet.item = item;
        packet.amount = amount;
        con.send(packet, true);
    }

    public static void resendBuilding(Building b){
        if(instance == null || b == null || b.tile == null || world.tiles == null) return;
        if(clientOnlyTiles.contains(b.tile.pos()) || isWorldProcessor(b)) return;

        int id = chunkId(b.tile.x / chunk, b.tile.y / chunk);
        boolean ftStation = isFastTravelStation(b.block);
        byte[] snapshot = ftStation ? null : encodeBlockSnapshot(b);

        for(ObjectMap.Entry<Player, ViewState> e : instance.states){
            Player p = e.key;
            if(p.con == null || !p.con.isConnected() || !e.value.loaded.contains(id)) continue;

            sendSetTile(p.con, b.tile, b.block, ftStation ? p.team() : b.team, b.rotation);

            if(ftStation){
                Object config = b.config();
                if(b.block.configurable && config != null) sendTileConfig(p.con, null, b, config);

                if(b.items != null){
                    sendSetItem(
                        p.con,
                        b,
                        Items.coal,
                        Math.min(FastTravelSystem.COAL_COST, b.items.get(Items.coal))
                    );
                }
            }else{
                if(snapshot != null){
                    sendBlockSnapshot(p.con, (short)1, snapshot);
                }
                if(snapshot == null || isPowerNode(b)){
                    Object config = b.config();
                    if(b.block.configurable && config != null) sendTileConfig(p.con, null, b, config);
                }
            }
        }
    }

    /**
     * Re-sends every FT station currently loaded for this player using their
     * new team color. Call this right after a player's team changes - normal
     * resendBuilding() only fires on building state changes, not on a
     * viewer's own team changing, so an already-streamed station would
     * otherwise keep showing the viewer's old team until the chunk reloads.
     */
    public static void resendFastTravelStationsForPlayer(Player player){
        if(instance == null || player == null || player.con == null || !player.con.isConnected()) return;
        if(world.tiles == null) return;

        ViewState st = instance.states.get(player);

        for(Building b : Groups.build){
            if(!isFastTravelStation(b.block)) continue;
            if(b.tile == null || clientOnlyTiles.contains(b.tile.pos())) continue;

            //only touch chunks this player actually has loaded
            if(st != null){
                int id = chunkId(b.tile.x / chunk, b.tile.y / chunk);
                if(!st.loaded.contains(id)) continue;
            }

            sendSetTile(player.con, b.tile, b.block, player.team(), b.rotation);

            Object config = b.config();
            if(b.block.configurable && config != null) sendTileConfig(player.con, null, b, config);

            if(b.items != null){
                sendSetItem(
                    player.con,
                    b,
                    Items.coal,
                    Math.min(FastTravelSystem.COAL_COST, b.items.get(Items.coal))
                );
            }
        }
    }


    void concealTileFromHiddenPlayers(Tile tile){
        if(tile == null || world.tiles == null) return;
        if(clientOnlyTiles.contains(tile.pos()) || isWorldProcessor(tile)) return;

        int id = chunkId(tile.x / chunk, tile.y / chunk);

        for(ObjectMap.Entry<Player, ViewState> entry : states){
            Player player = entry.key;
            ViewState state = entry.value;

            if(player.con != null && player.con.isConnected()
                && !state.loaded.contains(id) && !state.pendingLoad.contains(id)){
                sendSetTile(player.con, tile, Blocks.air, Team.derelict, 0);
            }
        }
    }

    float scanTimer;
    final IntSeq missingBuffer = new IntSeq();

    void update(){
        if(world.tiles == null) return;

        // Safety net: register players that exist without a state
        // (e.g. re-added by WorldReloader with no PlayerJoin event, or any
        // other path that skips both PlayerJoin and our PlayEvent handler).
        for(Player player : Groups.player){
            if(player.con == null || !player.con.isConnected()) continue;
            if(states.containsKey(player)) continue;

            if(gateActive){
                states.put(player, new ViewState());
            }else{
                markAllLoaded(player);
            }
        }

        if(states.isEmpty()) return;

        if((scanTimer += Time.delta) >= scanInterval){
            scanTimer = 0f;

            updateFastTravelUnitVisibility();

            for(Player player : Groups.player){
                ViewState st = states.get(player);
                if(st == null || player.con == null || !player.con.isConnected()) continue;

                //effective position: the player's unit, or - when their unit is
                //stored inside a payload block - the block/carrier holding it
                Vec2 pos = PlayerUnitSystem.effectivePosition(player, Tmp.v1);
                if(pos == null) continue;

                int ptx = Mathf.clamp((int)(pos.x / tilesize), 0, world.width() - 1);
                int pty = Mathf.clamp((int)(pos.y / tilesize), 0, world.height() - 1);

                int pcx = ptx / chunk, pcy = pty / chunk;
                if(pcx == st.lastCx && pcy == st.lastCy) continue;
                st.lastCx = pcx;
                st.lastCy = pcy;

                scan(player, st, ptx, pty);
            }
        }

        for(Player player : Groups.player){
            ViewState st = states.get(player);
            if(st == null || st.jobs.isEmpty()) continue;

            if(player.con == null || !player.con.isConnected()){
                st.jobs.clear();
                st.pendingLoad.clear();
                st.pendingHide.clear();
                continue;
            }

            int steps = st.steps;
            while(steps-- > 0 && !st.jobs.isEmpty()){
                Job job = st.jobs.first();
                boolean done = job.load ? stepLoad(player, job) : stepHide(player, job);
                if(done){
                    st.jobs.removeFirst();
                    if(job.load){
                        st.pendingLoad.remove(job.id);
                        st.loaded.add(job.id);
                        st.everLoaded.add(job.id);
                    }else{
                        st.pendingHide.remove(job.id);
                    }
                }
            }

            if(st.jobs.isEmpty()) st.steps = calmSteps;
        }
    }

    // ------------------------------------------------------------------------
    // Fast travel carrier concealment
    // ------------------------------------------------------------------------

    /**
     * FT carriers are excluded from global snapshots (Groups.sync) and instead
     * synced per-player through con.localEntities, but only while within view
     * range of that player. Out-of-range players receive a hidden-snapshot
     * packet so their client deletes the carrier, exactly like fogged enemy
     * units.
     *
     * Special cases:
     * - The carrier's owner always sees it, regardless of distance or
     *   position state. This prevents the pickup flicker: during the grab
     *   window the caller has no unit, so their effective position is null
     *   until the payload mapping is established.
     * - For non-owners with a null effective position (their own payload
     *   transition), visibility state is left untouched instead of hidden.
     *   This preserves prior visibility for the owner pickup flicker fix; it
     *   does NOT grant unconditional visibility to teammates.
     */
    void updateFastTravelUnitVisibility(){
        tmpFastTravelUnits.clear();

        // Collect carriers and make absolutely sure they aren't globally synced.
        for(Unit unit : Groups.unit){
            if(!isFastTravelUnit(unit)) continue;

            Groups.sync.remove(unit);
            tmpFastTravelUnits.add(unit);
        }

        float showRange = loadRad * tilesize;
        float hideRange = unloadRad * tilesize;

        for(ObjectMap.Entry<Player, ViewState> entry : states){
            Player player = entry.key;

            if(player.con == null || !player.con.isConnected()) continue;

            Seq<Syncc> local = player.con.localEntities;
            IntSeq hidden = null;

            Vec2 position = PlayerUnitSystem.effectivePosition(player, Tmp.v2);

            /*
             * Remove deleted/despawned FT units left inside this connection's
             * player-local entity list.
             */
            for(int i = local.size - 1; i >= 0; i--){
                Syncc entity = local.get(i);

                if(entity instanceof Unit unit && isFastTravelUnit(unit)){
                    if(!unit.isValid() || !tmpFastTravelUnits.contains(unit, true)){
                        local.remove(i);
                        fastTravelOwners.remove(unit.id);

                        if(hidden == null) hidden = new IntSeq();
                        if(!hidden.contains(unit.id)){
                            hidden.add(unit.id);
                        }
                    }
                }
            }

        for(Unit unit : tmpFastTravelUnits){
            boolean currentlyVisible = local.contains(unit, true);
            boolean visible;

            if(position == null){
                // off map / mid-payload transition — show all carriers
                visible = true;
            }else{
                float baseTiles = 30f;
                float unitRangeTiles = unit.type != null ? unit.type.range / tilesize : 0f;
                float rangeTiles = Math.max(baseTiles, unitRangeTiles * 1.3f);
                float range = rangeTiles * tilesize;
                float dx = unit.x - position.x;
                float dy = unit.y - position.y;
                visible = dx * dx + dy * dy <= range * range;
            }

            if(visible){
                if(!currentlyVisible) local.add(unit);
            }else{
                if(currentlyVisible) local.remove(unit, true);
                if(hidden == null) hidden = new IntSeq();
                if(!hidden.contains(unit.id)) hidden.add(unit.id);
            }
        }

            if(hidden != null && !hidden.isEmpty()){
                HiddenSnapshotCallPacket packet = new HiddenSnapshotCallPacket();
                packet.ids = hidden;
                player.con.send(packet, false);
            }
        }
    }

    void scan(Player player, ViewState st, int tx, int ty){
        //payload-held players have no unit, so there is no velocity to look ahead with
        float vx = 0f, vy = 0f;
        if(player.unit() != null && !player.dead()){
            vx = player.unit().vel.x / tilesize;
            vy = player.unit().vel.y / tilesize;
        }
        int sx = Mathf.clamp(tx + (int)(vx * velLookahead), 0, world.width() - 1);
        int sy = Mathf.clamp(ty + (int)(vy * velLookahead), 0, world.height() - 1);

        for(IntSet.IntSetIterator it = st.loaded.iterator(); it.hasNext;){
            int id = it.next();
            if(!chunkOverlaps(id, tx, ty, unloadRad) && !st.pendingHide.contains(id)){
                it.remove();
                st.pendingHide.add(id);
                st.jobs.addFirst(new Job(id, false));
            }
        }

        int c0x = Math.max((sx - loadRad) / chunk, 0);
        int c1x = Math.min((sx + loadRad) / chunk, chunksX() - 1);
        int c0y = Math.max((sy - loadRad) / chunk, 0);
        int c1y = Math.min((sy + loadRad) / chunk, chunksY() - 1);

        IntSeq missing = missingBuffer;
        missing.clear();

        for(int cy = c0y; cy <= c1y; cy++){
            for(int cx = c0x; cx <= c1x; cx++){
                int id = chunkId(cx, cy);
                if(!st.loaded.contains(id) && !st.pendingLoad.contains(id)
                    && !st.pendingHide.contains(id)){
                    missing.add(id);
                }
            }
        }

        if(missing.size > 0){
            tmpKeys.clear();
            for(int i = 0; i < missing.size; i++){
                int id = missing.get(i);
                float cxm = (id % chunksX()) * chunk + chunk / 2f;
                float cym = (id / chunksX()) * chunk + chunk / 2f;
                long d = (long)Mathf.dst2(sx, sy, cxm, cym);
                tmpKeys.add((d << 20) | id);
            }
            java.util.Arrays.sort(tmpKeys.items, 0, tmpKeys.size);

            for(int i = 0; i < tmpKeys.size; i++){
                long key = tmpKeys.get(i);
                int id = (int)(key & 0xFFFFF);
                st.pendingLoad.add(id);
                st.jobs.addLast(new Job(id, true));
            }
        }

        float nearest = Float.MAX_VALUE;
        for(Job job : st.jobs){
            if(!job.load) continue;
            float cxm = (job.id % chunksX()) * chunk + chunk / 2f;
            float cym = (job.id / chunksX()) * chunk + chunk / 2f;
            float d = Mathf.dst2(tx, ty, cxm, cym);
            if(d < nearest) nearest = d;
        }

        if(nearest <= panicDist * panicDist){
            st.steps = panicSteps;
        }else if(nearest <= urgentDist * urgentDist){
            st.steps = urgentSteps;
        }else if(nearest <= normalDist * normalDist){
            st.steps = normalSteps;
        }else{
            st.steps = calmSteps;
        }
    }

    static IntSeq getSeq(ObjectMap<Block, IntSeq> map, Block key){
        IntSeq seq = map.get(key);
        if(seq == null){
            if(seqPoolIndex >= seqPool.size) seqPool.add(new IntSeq());
            seq = seqPool.get(seqPoolIndex++);
            seq.clear();
            map.put(key, seq);
        }
        return seq;
    }

    static IntSeq getSeq(LongMap<IntSeq> map, long key){
        IntSeq seq = map.get(key);
        if(seq == null){
            if(seqPoolIndex >= seqPool.size) seqPool.add(new IntSeq());
            seq = seqPool.get(seqPoolIndex++);
            seq.clear();
            map.put(key, seq);
        }
        return seq;
    }

    boolean stepLoad(Player player, Job job){
        ViewState st = states.get(player);
        boolean firstTime = st == null || !st.everLoaded.contains(job.id);
        Block presumedFloor = firstTime ? hiddenFloor : chunkFloors[job.id];
        Block presumedBlock = firstTime ? Blocks.air : chunkBlocks[job.id];

        NetConnection con = player.con;
        int cx = job.id % chunksX(), cy = job.id / chunksX();
        int x0 = cx * chunk, y0 = cy * chunk;
        int x1 = Math.min(x0 + chunk, world.width());
        int y1 = Math.min(y0 + chunk, world.height());

        if(job.phase == 0){
            tmpFloors.clear();
            tmpOverlays.clear();
            seqPoolIndex = 0;

            for(int y = y0; y < y1; y++){
                for(int x = x0; x < x1; x++){
                    Tile t = world.tile(x, y);
                    if(t == null || isWorldProcessor(t)) continue;

                    if(t.floor() != presumedFloor){
                        getSeq(tmpFloors, t.floor()).add(t.pos());
                    }
                    if(t.overlay() != Blocks.air){
                        getSeq(tmpOverlays, t.overlay()).add(t.pos());
                    }
                }
            }

            for(ObjectMap.Entry<Block, IntSeq> e : tmpFloors){
                sendSetTileFloors(con, e.key, e.value.toArray());
            }
            for(ObjectMap.Entry<Block, IntSeq> e : tmpOverlays){
                sendSetTileOverlays(con, e.key, e.value.toArray());
            }

            job.phase = 1;
            return false;
        }

        if(job.phase == 1){
            tmpTerrain.clear();
            seqPoolIndex = 0;

            for(int y = y0; y < y1; y++){
                for(int x = x0; x < x1; x++){
                    Tile t = world.tile(x, y);
                    if(t == null || t.build != null || isWorldProcessor(t) || clientOnlyTiles.contains(t.pos())) continue;
                    if(t.block() == presumedBlock) continue;

                    long key = ((long)t.block().id & 0xffffffffL) | ((long)t.team().id << 32);
                    getSeq(tmpTerrain, key).add(t.pos());
                }
            }

            for(LongMap.Entry<IntSeq> e : tmpTerrain){
                sendSetTileBlocks(con, content.block((int)(e.key & 0xffffffffL)),
                    Team.get((int)(e.key >>> 32)), e.value.toArray());
            }

            job.phase = 2;
            return false;
        }

        if(job.builds == null){
            job.builds = new Seq<>();
            int thisChunk = job.id;

            for(int y = y0; y < y1; y++){
                for(int x = x0; x < x1; x++){
                    Tile t = world.tile(x, y);
                    if(t == null || t.build == null) continue;
                    Tile center = t.build.tile;
                    if(center != null && center.x == x && center.y == y
                        && chunkId(center.x / chunk, center.y / chunk) == thisChunk){
                        job.builds.add(t.build);
                    }
                }
            }
        }

        tmpBatchStream.reset();
        tmpBatchCount = 0;

        int sent = 0;
        while(sent < buildsPerTick && job.buildIndex < job.builds.size){
            Building b = job.builds.get(job.buildIndex++);
            if(b == null || b.tile == null || b.tile.build != b) continue;
            if(clientOnlyTiles.contains(b.tile.pos()) || isWorldProcessor(b)) continue;

            boolean ftStation = isFastTravelStation(b.block);

            sendSetTile(con, b.tile, b.block, ftStation ? player.team() : b.team, b.rotation);

            if(ftStation){
                Object config = b.config();
                if(b.block.configurable && config != null){
                    sendTileConfig(con, null, b, config);
                }

                if(b.items != null){
                    sendSetItem(
                        con,
                        b,
                        Items.coal,
                        Math.min(FastTravelSystem.COAL_COST, b.items.get(Items.coal))
                    );
                }
            }else if(!appendBlockSnapshot(con, b)){
                Object config = b.config();
                if(b.block.configurable && config != null){
                    sendTileConfig(con, null, b, config);
                }
            }
            sent++;
        }
        flushBlockSnapshots(con);
        if(job.buildIndex < job.builds.size) return false;

        resendPowerNodeConfigs(player, st, job, con);
        return true;
    }

    boolean stepHide(Player player, Job job){
        NetConnection con = player.con;
        int cx = job.id % chunksX(), cy = job.id / chunksX();
        int x0 = cx * chunk, y0 = cy * chunk;
        int x1 = Math.min(x0 + chunk, world.width());
        int y1 = Math.min(y0 + chunk, world.height());

        Block hideBlock = chunkBlocks[job.id];
        Block hideFloor = chunkFloors[job.id];

        if(job.phase == 0){
            tmpErase.clear();
            int thisChunk = job.id;

            for(int y = y0; y < y1; y++){
                for(int x = x0; x < x1; x++){
                    Tile t = world.tile(x, y);
                    if(t == null || clientOnlyTiles.contains(t.pos()) || isWorldProcessor(t)) continue;

                    if(t.build != null && t.build.tile != null){
                        Tile center = t.build.tile;
                        if(center.x == x && center.y == y
                            && chunkId(center.x / chunk, center.y / chunk) == thisChunk){
                            tmpErase.add(center.pos());
                        }else if(hideBlock != Blocks.air){
                            tmpErase.add(t.pos());
                        }
                    }else if(t.block() != hideBlock){
                        tmpErase.add(t.pos());
                    }
                }
            }

            if(tmpErase.size > 0){
                sendSetTileBlocks(con, hideBlock, Team.derelict, tmpErase.toArray());
            }

            job.phase = 1;
            return false;
        }

        tmpAll.clear();
        for(int y = y0; y < y1; y++){
            for(int x = x0; x < x1; x++){
                Tile t = world.tile(x, y);
                if(t != null && !clientOnlyTiles.contains(t.pos()) && !isWorldProcessor(t)){
                    if(t.floor() != hideFloor){
                        tmpAll.add(t.pos());
                    }
                }
            }
        }

        if(tmpAll.size > 0){
            sendSetTileFloors(con, hideFloor, tmpAll.toArray());
        }
        return true;
    }

    /**
     * Power node links are applied client-side via a Point2[] config, which
     * silently drops any link whose target building doesn't exist on the
     * client yet. After all builds of a freshly loaded chunk are sent,
     * re-send configs for:
     *  - nodes inside this chunk (their targets within the chunk now all exist), and
     *  - nodes in already-loaded chunks that link into this chunk (their earlier
     *    config couldn't connect because these buildings were missing).
     * Nodes in still-unloaded/pending chunks are fixed when their own chunk loads.
     */
    void resendPowerNodeConfigs(Player player, ViewState st, Job job, NetConnection con){
        if(job.builds == null || con == null || !con.isConnected()) return;

        tmpNodeResend.clear();
        int thisChunk = job.id;

        for(Building b : job.builds){
            if(b == null || b.tile == null || b.tile.build != b || b.power == null) continue;
            if(clientOnlyTiles.contains(b.tile.pos())) continue;

            //nodes inside this chunk: re-apply so intra-chunk links to buildings
            //sent later in the same job actually connect
            if(isPowerNode(b) && b.power.links.size > 0){
                tmpNodeResend.add(b.tile.pos());
            }

            //external nodes linking to this building: their config was applied
            //before this building existed client-side, so the link was dropped
            for(int i = 0; i < b.power.links.size; i++){
                Building other = world.build(b.power.links.get(i));
                if(other == null || other.tile == null || !isPowerNode(other)) continue;
                if(clientOnlyTiles.contains(other.tile.pos())) continue;

                int otherChunk = chunkId(other.tile.x / chunk, other.tile.y / chunk);
                if(otherChunk == thisChunk) continue;              //handled by the pass above
                if(st == null || !st.loaded.contains(otherChunk)) continue; //fixed when that chunk loads

                tmpNodeResend.add(other.tile.pos());
            }
        }

        for(IntSet.IntSetIterator it = tmpNodeResend.iterator(); it.hasNext;){
            Building node = world.build(it.next());
            if(node == null) continue;

            Object config = node.config();
            if(config != null) sendTileConfig(con, null, node, config);
        }
    }

    public static void sendSetTile(NetConnection con, Tile tile, Block block, Team team, int rotation){
        if(con == null || !con.isConnected()) return;
        SetTileCallPacket packet = new SetTileCallPacket();
        packet.tile = tile;
        packet.block = block;
        packet.team = team;
        packet.rotation = rotation;
        con.send(packet, true);
    }

    static void sendSetTileBlocks(NetConnection con, Block block, Team team, int[] positions){
        if(con == null || !con.isConnected() || positions == null || positions.length == 0) return;
        SetTileBlocksCallPacket packet = new SetTileBlocksCallPacket();
        packet.block = block;
        packet.team = team;
        packet.positions = positions;
        con.send(packet, true);
    }

    static void sendSetTileFloors(NetConnection con, Block block, int[] positions){
        if(con == null || !con.isConnected() || positions == null || positions.length == 0) return;
        SetTileFloorsCallPacket packet = new SetTileFloorsCallPacket();
        packet.block = block;
        packet.positions = positions;
        con.send(packet, true);
    }

    static void sendSetTileOverlays(NetConnection con, Block block, int[] positions){
        if(con == null || !con.isConnected() || positions == null || positions.length == 0) return;
        SetTileOverlaysCallPacket packet = new SetTileOverlaysCallPacket();
        packet.block = block;
        packet.positions = positions;
        con.send(packet, true);
    }

    public static void sendTileConfig(NetConnection con, Player player, Building build, Object value){
        if(con == null || !con.isConnected() || build == null) return;
        TileConfigCallPacket packet = new TileConfigCallPacket();
        packet.player = player;
        packet.build = build;
        packet.value = value;
        con.send(packet, true);
    }

    static boolean writeSnapshotEntry(Building build){
        if(build == null || build.tile == null || build.block == null) return false;
        tmpEntryStream.reset();
        try{
            tmpEntryOut.writeInt(build.pos());
            tmpEntryOut.writeShort(build.block.id);
            build.writeSync(tmpEntryWrites);
            tmpEntryOut.flush();
        }catch(Throwable t){
            tmpEntryStream.reset();
            Log.warn("[ChunkStreamer] failed to serialize @ at @,@: @",
                build.block.name, build.tile.x, build.tile.y, t.getMessage());
            return false;
        }
        if(tmpEntryStream.size() > maxSnapshotPacketBytes){
            Log.warn("[ChunkStreamer] snapshot for @ at @,@ exceeded @ bytes (@); falling back to config.",
                build.block.name, build.tile.x, build.tile.y, maxSnapshotPacketBytes, tmpEntryStream.size());
            tmpEntryStream.reset();
            return false;
        }
        return true;
    }

    static byte[] encodeBlockSnapshot(Building build){
        return writeSnapshotEntry(build) ? tmpEntryStream.toByteArray() : null;
    }

    static boolean appendBlockSnapshot(NetConnection con, Building build){
        if(con == null || !con.isConnected()) return false;
        if(!writeSnapshotEntry(build)) return false;

        int entrySize = tmpEntryStream.size();
        if(tmpBatchCount > 0 && (tmpBatchStream.size() + entrySize > maxSnapshotBatchBytes || tmpBatchCount >= Short.MAX_VALUE)){
            flushBlockSnapshots(con);
        }

        try{
            tmpEntryStream.writeTo(tmpBatchStream);
            tmpBatchCount++;
            return true;
        }catch(IOException e){
            Log.warn("[ChunkStreamer] failed to buffer snapshot for @ at @,@: @",
                build.block.name, build.tile.x, build.tile.y, e.getMessage());
            return false;
        }
    }

    static void flushBlockSnapshots(NetConnection con){
        if(tmpBatchCount == 0) return;
        byte[] data = tmpBatchStream.toByteArray();
        short count = tmpBatchCount;
        tmpBatchStream.reset();
        tmpBatchCount = 0;
        sendBlockSnapshot(con, count, data);
    }

    static void sendBlockSnapshot(NetConnection con, short amount, byte[] data){
        if(con == null || !con.isConnected() || amount <= 0 || data == null || data.length == 0) return;
        BlockSnapshotCallPacket packet = new BlockSnapshotCallPacket();
        packet.amount = amount;
        packet.data = data;
        con.send(packet, true);
    }

    public static void sendSyncVariable(NetConnection con, Building build, int variableId, Object value){
        if(con == null || !con.isConnected() || build == null) return;
        SyncVariableCallPacket packet = new SyncVariableCallPacket();
        packet.building = build;
        packet.variable = variableId;
        packet.value = value;
        con.send(packet, true);
    }

    static int chunksX(){
        return (world.width() + chunk - 1) / chunk;
    }

    static int chunksY(){
        return (world.height() + chunk - 1) / chunk;
    }

    static int chunkId(int cx, int cy){
        return cx + cy * chunksX();
    }

    static boolean chunkOverlaps(int id, int tx, int ty, int rad){
        int cx = id % chunksX();
        int cy = id / chunksX();
        return cx * chunk <= tx + rad &&
            (cx + 1) * chunk > tx - rad &&
            cy * chunk <= ty + rad &&
            (cy + 1) * chunk > ty - rad;
    }

    void installSyncGate(){
        try{
            netServer.clientCommands.removeCommand("sync");

            netServer.clientCommands.<Player>register("sync", "Re-synchronize world state.", (args, player) -> {
                if(Time.timeSinceMillis(player.getInfo().lastSyncTime) < 1000 * 5){
                    player.sendMessage("[scarlet]You may only /sync every 5 seconds.");
                    return;
                }

                player.getInfo().lastSyncTime = Time.millis();

                Call.worldDataBegin(player.con);

                // NetworkIO.writeWorld is patched by the agent, so this stream
                // already contains the blank snow/air map instead of the real one.
                netServer.sendWorldData(player);

                if(gateActive){
                    states.put(player, new ViewState());
                }else{
                    markAllLoaded(player);
                }

                //client-only state (e.g. the fake core) was wiped by the resend
                notifyWorldResent(player);
            });

            Log.info("[ChunkStreamer] sync command overridden.");
        }catch(Throwable t){
            Log.err("[ChunkStreamer] failed to override /sync", t);
        }
    }

    /**
     * Per-chunk majority floor/block used when re-hiding a chunk that the
     * player has already seen at least once. First-time reveals still start
     * from hiddenFloor (snow) + air, which is what the censored world
     * snapshot delivered.
     */
    void rebuildChunkMasks(){
        if(world.tiles == null){
            chunkFloors = null;
            chunkBlocks = null;
            return;
        }

        int w = world.width(), h = world.height();
        int cx = chunksX(), cy = chunksY();
        chunkFloors = new Block[cx * cy];
        chunkBlocks = new Block[cx * cy];

        for(int c_y = 0; c_y < cy; c_y++){
            for(int c_x = 0; c_x < cx; c_x++){
                int x0 = c_x * chunk, y0 = c_y * chunk;
                int x1 = Math.min(x0 + chunk, w);
                int y1 = Math.min(y0 + chunk, h);

                ObjectMap<Block, Integer> floorCounts = new ObjectMap<>();
                ObjectMap<Block, Integer> blockCounts = new ObjectMap<>();

                for(int y = y0; y < y1; y++){
                    for(int x = x0; x < x1; x++){
                        Tile worldTile = world.tile(x, y);
                        if(worldTile == null) continue;

                        if(worldTile.floor() != null){
                            floorCounts.put(worldTile.floor(),
                                floorCounts.get(worldTile.floor(), 0) + 1);
                        }
                        if(worldTile.block() != null){
                            blockCounts.put(worldTile.block(),
                                blockCounts.get(worldTile.block(), 0) + 1);
                        }
                    }
                }

                Block cFloor = Blocks.snow;
                int maxF = -1;
                for(ObjectMap.Entry<Block, Integer> entry : floorCounts.entries()){
                    if(entry.value > maxF){
                        maxF = entry.value;
                        cFloor = entry.key;
                    }
                }
                chunkFloors[chunkId(c_x, c_y)] = cFloor;

                Block cBlock = Blocks.air;
                // Count Blocks.air manually as the initial value instead of treating -1 as air,
                // so real air wins if it's the actual majority.
                int maxB = blockCounts.get(Blocks.air, 0);
                for(ObjectMap.Entry<Block, Integer> entry : blockCounts.entries()){
                    if(entry.value > maxB){
                        maxB = entry.value;
                        cBlock = entry.key;
                    }
                }
                chunkBlocks[chunkId(c_x, c_y)] = cBlock;
            }
        }

        // Global default is fixed: it must match what WorldDataPatcher writes.
        hiddenFloor = Blocks.snow;
    }
}