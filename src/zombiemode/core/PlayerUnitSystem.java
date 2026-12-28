package zombiemode.core;

import arc.*;
import arc.func.*;
import arc.math.*;
import arc.math.geom.*;
import arc.struct.*;
import arc.util.*;
import arc.graphics.*;
import mindustry.content.*;
import mindustry.entities.*;
import mindustry.game.*;
import mindustry.game.EventType.*;
import mindustry.gen.*;
import mindustry.type.*;
import mindustry.ui.*;
import mindustry.world.*;
import mindustry.world.blocks.payloads.*;
import mindustry.world.blocks.units.*;

import static mindustry.Vars.*;

/**
 * Owns the player &lt;-&gt; unit lifecycle:
 *
 * - first join: a series of menus (placeholder welcome steps, future tutorial routing)
 *   ending in a team choice (Sharded / solo) and then a unit selector (nova / mace / mono)
 * - spawning: random point within {@link #spawnRadius()} tiles of the map center,
 *   re-rolled until at least {@link #minCruxDistanceTiles} tiles from the closest crux
 *   unit; after {@link #spawnTries} tries the best candidate found is used.
 *   Sharded joiners instead spawn near an existing sharded player (see
 *   {@link #findShardedSpawnTile}), falling back to the center logic when there
 *   is no other sharded player or no usable tile.
 * - a 0.5s camera-snap cutscene onto the freshly spawned unit
 * - ownership: exactly one unit per player (keyed by uuid), persists across rejoins;
 *   the player is forced back into their unit if they leave it
 * - death: /respawn unlocks after {@link #respawnUnlockSeconds} seconds and is then
 *   offered repeatedly via private message; rejoining simply shows the menu flow again
 * - reconstructors: the upgraded output unit becomes the new owned unit
 * - other payload blocks: /exit is offered via private message every
 *   {@link #exitReminderSeconds} seconds while the unit is stored inside
 *
 * ChunkStreamer and Crux use {@link #effectivePosition} so a player whose unit is
 * stored inside a payload block still has a world position (the holding block).
 *
 * Crux-team players (and anyone StormSystem grants free control to) are exempt
 * from the UUID-based ownership lifecycle entirely; they use normal Mindustry
 * unit possession semantics.
 */
public class PlayerUnitSystem{

    // == tuning (distances in tiles, durations in seconds) ==

    /**
     * Spawn disc radius, expressed for the reference map size
     * ({@link #referenceMapTiles}). The value actually used is
     * {@link #spawnRadius()}, which rescales this to the loaded map so the disc
     * covers the same fraction of the map (and stays in bounds) on any size.
     */
    public int spawnRadiusTiles = 800;
    /** Map edge length the tile-based spawn tuning above was balanced against. */
    public static final float referenceMapTiles = 2000f;
    public int minCruxDistanceTiles = 60;
    public int spawnTries = 200;
    public float respawnUnlockSeconds = 20f;
    public float respawnOfferSeconds = 20f;
    public float exitReminderSeconds = 20f;
    public float cameraSnapSeconds = 0.5f;

    // == sharded-spawn tuning ==

    public int shardedSpawnRadiusTiles = 10;
    public int shardedScoreRadiusTiles = 40;
    public int minNonShardedPlayerDistanceTiles = 10;

    /** Unit choices offered in the selector. Order maps to the menu option index. */
    public final Seq<UnitType> choices = Seq.with(
        UnitTypes.nova,
        UnitTypes.mace,
        UnitTypes.mono
    );

    /** Consecutive scans an off-world unit must be untraceable for before it counts as lost. */
    static final int lostScanThreshold = 4;

    /** Cadence of the holder scan / control enforcement, in ticks. */
    static final float scanIntervalTicks = 30f;

    static @Nullable PlayerUnitSystem instance;

    final Crux crux;
    final TeamSystem teams;

    /** uuid -> owned unit. In-memory: rejoins within a session restore the unit. */
    final ObjectMap<String, Unit> owned = new ObjectMap<>();

    /** uuid -> payload holder (Building, or Payloadc carrier unit) of the owned unit. */
    final ObjectMap<String, Posc> holders = new ObjectMap<>();

    /** Owned units currently stored in a Fast Travel carrier. */
    final ObjectSet<String> fastTravelPayloads = new ObjectSet<>();

    final ObjectSet<String> fastTravelBoarding = new ObjectSet<>();

    /**
     * Players who already have an active initial join-menu flow.
     *
     * This prevents WorldLoadEvent and PlayerJoin delayed callbacks from both
     * opening the welcome menu after a paused game resumes.
     */
    final ObjectSet<String> activeJoinMenus = new ObjectSet<>();

    /** uuid -> painted unit type internal name (in-memory only, cleared on WorldLoadEvent). */
    final ObjectMap<String, String> paintedUnitTypes = new ObjectMap<>();

    /** uuid -> last seen Player object (in-memory only, keeps item rigs running for offline units). */
    final ObjectMap<String, Player> trackedPlayers = new ObjectMap<>();

    /** uuid -> millis at which /respawn unlocks (set on unit death). */
    final ObjectMap<String, Long> respawnAt = new ObjectMap<>();

    /** uuid -> last time the /respawn offer was messaged, in millis. */
    final ObjectMap<String, Long> lastRespawnOffer = new ObjectMap<>();

    /** uuid -> last time the /exit offer was messaged, in millis. */
    final ObjectMap<String, Long> lastExitOffer = new ObjectMap<>();

    /** uuid -> consecutive scans where the off-world unit had no holder. */
    final ObjectMap<String, Integer> lostScans = new ObjectMap<>();

    final Seq<String> lostBuffer = new Seq<>();
    final Interval timer = new Interval(1);

    int menuWelcome;
    int menuTutorial;
    int menuTeamChoice;
    int menuUnitSelect;

    public PlayerUnitSystem(Crux crux, TeamSystem teams){
        this.crux = crux;
        this.teams = teams;
    }

    public void start(){
        instance = this;
        registerMenus();

        Events.on(WorldLoadEvent.class, e -> {
            owned.clear();
            holders.clear();
            fastTravelPayloads.clear();
            paintedUnitTypes.clear();
            trackedPlayers.clear();
            respawnAt.clear();
            lastRespawnOffer.clear();
            lastExitOffer.clear();
            lostScans.clear();
            fastTravelBoarding.clear();
            activeJoinMenus.clear();
        });

        Events.on(PlayerConnectionConfirmed.class, e -> {
            if(e.player == null || e.player.con == null) return;

            String uuid = e.player.uuid();
            trackedPlayers.put(uuid, e.player);

            boolean firstConnection = !e.player.con.hasConnected;

            Core.app.post(() ->
                handleJoin(playerByUuid(uuid), firstConnection)
            );
        });

        Events.on(PlayerLeave.class, e -> {
            if(e.player == null) return;

            activeJoinMenus.remove(e.player.uuid());
            fastTravelBoarding.remove(e.player.uuid());
        });

        Events.on(UnitDestroyEvent.class, e -> {
            String uuid = ownerOf(e.unit);
            if(uuid == null) return;

            handleOwnedUnitLost(uuid);
        });

        Events.on(UnitControlEvent.class, e -> {
            if(e.player == null || ownershipExempt(e.player)) return;

            Unit ownedUnit = owned.get(e.player.uuid());

            if(e.unit != null && e.unit != ownedUnit){
                e.player.clearUnit();

                if(
                    ownedUnit != null
                        && !ownedUnit.dead()
                        && ownedUnit.isValid()
                ){
                    e.player.unit(ownedUnit);
                }
            }
        });

        /*
         * Reconstructor finished an upgrade: the stored player unit object was
         * discarded and replaced by the freshly created output unit, so transfer
         * ownership to it.
         */
        Events.on(UnitCreateEvent.class, e -> {
            if(
                !(e.spawner instanceof Reconstructor.ReconstructorBuild build)
            ){
                return;
            }

            for(ObjectMap.Entry<String, Posc> entry : holders){
                if(entry.value != build) continue;

                String uuid = entry.key;
                Unit old = owned.get(uuid);

                if(old != null && !old.isValid() && !old.dead()){
                    owned.put(uuid, e.unit);
                    holders.put(uuid, build);
                    lostScans.remove(uuid);

                    Player player = playerByUuid(uuid);

                    if(player != null){
                        player.sendMessage(
                            "[accent]You upgraded to [white]"
                                + e.unit.type.name
                                + "[accent]!"
                        );
                    }
                }

                break;
            }
        });

        // A payload block dumped a unit out: put the owner back in control immediately.
        Events.on(UnitUnloadEvent.class, e -> {
            String uuid = ownerOf(e.unit);
            if(uuid == null) return;

            fastTravelPayloads.remove(uuid);
            holders.remove(uuid);
            lastExitOffer.remove(uuid);

            Player player = playerByUuid(uuid);
            if(player == null) return;

            /*
             * Defer one frame so PayloadBlock can finish moving the unit to the
             * dump edge and so the reconstructor's solid-block overlap is resolved
             * before the unit starts updating under player control.
             */
            Time.run(1f, () -> {
                if(
                    player.con != null
                        && player.con.isConnected()
                        && e.unit.isValid()
                        && !e.unit.dead()
                ){
                    player.unit(e.unit);
                    snapCamera(player, e.unit);
                }
            });
        });

        Events.run(Trigger.update, () -> {
            if(!state.isGame() || state.isPaused()) return;

            enforceControl();

            if(timer.get(0, scanIntervalTicks)){
                scanHolders();
                offerExitCommand();
                offerRespawnCommand();
            }
        });
    }

    public void registerCommands(CommandHandler handler){
        handler.<Player>register(
            "respawn",
            "Opens unit picker (unlocks 20 seconds after death). Cannot respawn close to the end of the game.",
            (args, player) -> {
                if(!StormSystem.respawnAllowed()){
                    player.sendMessage("[scarlet]Cannot respawn");
                    return;
                }

                Unit unit = owned.get(player.uuid());

                if(
                    unit != null
                        && !unit.dead()
                        && (
                            unit.isValid()
                                || holders.containsKey(player.uuid())
                        )
                ){
                    player.sendMessage("[scarlet]not dead yet!");
                    return;
                }

                Long at = respawnAt.get(player.uuid());

                if(at == null){
                    player.sendMessage(
                        "[scarlet]Nothing to respawn from."
                    );
                    return;
                }

                if(Time.millis() < at){
                    int left = (int)Math.ceil(
                        (at - Time.millis()) / 1000.0
                    );

                    player.sendMessage(
                        "[scarlet]/respawn unlocks in "
                            + left
                            + " second"
                            + (left == 1 ? "" : "s")
                            + "."
                    );
                    return;
                }

                respawnAt.remove(player.uuid());
                lastRespawnOffer.remove(player.uuid());
                showUnitSelect(player);
            }
        );

        handler.<Player>register(
            "exit",
            "Get out of a payload block.",
            (args, player) -> exit(player)
        );
    }

    // == menu flow ==

    void registerMenus(){
        menuWelcome = Menus.registerMenu((player, option) -> {
            if(!valid(player)){
                if(player != null){
                    activeJoinMenus.remove(player.uuid());
                }
                return;
            }

            if(option == 1){
                showTutorial(player);
            }else if(option == 0){
                showTeamChoice(player);
            }else{
                /*
                 * The player is already inside the guarded menu flow, so reopen
                 * the actual welcome menu rather than trying to start another flow.
                 */
                reopen(player, this::openWelcome);
            }
        });

        menuTutorial = Menus.registerMenu((player, option) -> {
            if(!valid(player)){
                if(player != null){
                    activeJoinMenus.remove(player.uuid());
                }
                return;
            }

            showTeamChoice(player);
        });

        menuTeamChoice = Menus.registerMenu((player, option) -> {
            if(!valid(player)){
                if(player != null){
                    activeJoinMenus.remove(player.uuid());
                }
                return;
            }

            if(option == 0){
                teams.joinSharded(player);
                showUnitSelect(player);
            }else if(option == 1){
                //keep the solo team TeamSystem already assigned on join
                showUnitSelect(player);
            }else{
                reopen(player, this::showTeamChoice);
            }
        });

        menuUnitSelect = Menus.registerMenu((player, option) -> {
            if(!valid(player)){
                if(player != null){
                    activeJoinMenus.remove(player.uuid());
                }
                return;
            }

            if(option >= 0 && option < choices.size){
                spawnFor(player, choices.get(option));
            }else{
                reopen(player, this::showUnitSelect);
            }
        });
    }

    void beginUnitSelectMenu(@Nullable Player player){
        if(!valid(player) || ownershipExempt(player) || !needsUnit(player)) return;

        String uuid = player.uuid();

        // Don't interrupt a pending death respawn timeout
        if(respawnAt.containsKey(uuid)) return;

        // Guard against duplicate menus from unpausing
        if(!activeJoinMenus.add(uuid)) return;

        showUnitSelect(player);
    }

    /**
     * Starts the initial join-menu flow if another delayed callback has not
     * already started it.
     */
    void beginJoinMenu(@Nullable Player player){
        if(!valid(player) || ownershipExempt(player) || !needsUnit(player)) return;

        String uuid = player.uuid();

        /*
         * A pending death respawn must use /respawn rather than a stale
         * WorldLoadEvent or PlayerJoin callback reopening the welcome menu.
         *
         * handleJoin() removes respawnAt for a genuine rejoin, preserving the
         * existing behavior where rejoining starts the menu flow again.
         */
        if(respawnAt.containsKey(uuid)) return;

        if(!activeJoinMenus.add(uuid)) return;

        openWelcome(player);
    }

    public static @Nullable Unit ownedUnit(Player player){
        return instance == null || player == null
            ? null
            : instance.owned.get(player.uuid());
    }

    /**
     * Public guarded entry point for the initial menu flow.
     */
    public void showWelcome(Player player){
        beginJoinMenu(player);
    }

    /**
     * Opens the actual welcome menu without trying to create another menu flow.
     */
    void openWelcome(Player player){
        if(!valid(player) || !needsUnit(player)) return;

        Call.menu(
            player.con,
            menuWelcome,
            "[accent]Welcome!",
            "Welcome to []"
                + mindustry.net.Administration.Config.serverName.string(),
            new String[][]{
                {"[lime]Continue"},
                {"[gray]Tutorial (coming soon)"}
            }
        );
    }

    void showTutorial(Player player){
        Call.menu(
            player.con,
            menuTutorial,
            "[accent]Tutorial",
            "[]",
            new String[][]{
                {"[lime]Got it"}
            }
        );
    }

    void showTeamChoice(Player player){
        Call.menu(
            player.con,
            menuTeamChoice,
            "[accent]Choose how to play",
            "",
            new String[][]{
                {"[accent]Join Sharded (recommended)"},
                {"[gray]Stay on your own"}
            }
        );
    }

    public void showUnitSelect(Player player){
        Call.menu(
            player.con,
            menuUnitSelect,
            "[accent]Pick a starting unit",
            "Pick the unit tree you will play as:",
            new String[][]{
                {
                    "[white]" + choices.get(0).name,
                    "[white]" + choices.get(1).name
                },
                {
                    "[white]" + choices.get(2).name
                }
            }
        );
    }

    void reopen(Player player, Cons<Player> menu){
        Time.run(30f, () -> {
            if(valid(player) && needsUnit(player)){
                menu.get(player);
            }
        });
    }

    // == join / spawn / death ==

    void handleJoin(
        @Nullable Player player,
        boolean firstConnection
    ){
        if(
            !valid(player)
                || state.gameOver
                || world.isGenerating()
        ){
            return;
        }

        if(ownershipExempt(player)){
            activeJoinMenus.remove(player.uuid());
            return;
        }

        String uuid = player.uuid();
        Unit unit = owned.get(uuid);

        if(unit != null && !unit.dead() && unit.isValid()){
            activeJoinMenus.remove(uuid);

            player.unit(unit);
            snapCamera(player, unit);
            player.sendMessage("[accent]Welcome back![]");
            return;
        }

        if(
            unit != null
                && !unit.dead()
                && holders.containsKey(uuid)
        ){
            activeJoinMenus.remove(uuid);

            player.sendMessage(
                "[accent]Welcome back![] You are inside a payload block."
                    + " Use [white]/exit[] to leave it."
            );
            return;
        }

        owned.remove(uuid);
        holders.remove(uuid);
        fastTravelPayloads.remove(uuid);
        fastTravelBoarding.remove(uuid);
        respawnAt.remove(uuid);
        lastRespawnOffer.remove(uuid);
        lastExitOffer.remove(uuid);
        lostScans.remove(uuid);

        if(firstConnection){
            beginJoinMenu(player);
        }else{
            beginUnitSelectMenu(player);
        }
    }

    public void spawnFor(Player player, UnitType type){
        if(!valid(player)) return;

        String uuid = player.uuid();
        Unit existing = owned.get(uuid);

        if(
            existing != null
                && !existing.dead()
                && (
                    existing.isValid()
                        || holders.containsKey(uuid)
                )
        ){
            activeJoinMenus.remove(uuid);

            player.sendMessage(
                "[scarlet]You already have a unit!"
            );

            if(existing.isValid()){
                player.unit(existing);
            }

            return;
        }

        Tile tile = player.team() == Team.sharded
            ? findShardedSpawnTile(type, player)
            : null;

        //first sharded player, or every sharded candidate failed: existing logic
        if(tile == null){
            tile = findSpawnTile(type);
        }

        if(tile == null){
            player.sendMessage(
                "[scarlet]No valid spawn point found![]"
                    + " Use [white]/respawn[] to try again."
            );

            /*
             * Keep activeJoinMenus set so any other delayed initial-menu
             * callback cannot open another welcome menu.
             */
            respawnAt.put(uuid, Time.millis());
            return;
        }

        Unit unit = type.spawn(
            player.team(),
            tile.worldx(),
            tile.worldy()
        );

        Units.notifyUnitSpawn(unit);

        owned.put(uuid, unit);
        if(player != null) trackedPlayers.put(uuid, player);
        fastTravelPayloads.remove(uuid);
        fastTravelBoarding.remove(uuid);
        respawnAt.remove(uuid);
        lastRespawnOffer.remove(uuid);
        lostScans.remove(uuid);
        activeJoinMenus.remove(uuid);

        player.unit(unit);
        snapCamera(player, unit);

        player.sendMessage(
            "[accent]You spawned as [white]"
                + type.name
                + "[accent]. Good luck"
        );
    }

    /**
     * {@link #spawnRadiusTiles} rescaled to the loaded map.
     *
     * The radius is a fraction of the map edge, not an absolute tile count: at the
     * 2000x2000 reference this returns 800 (a disc covering the middle 80% of the
     * map), at 1200x1200 it returns 480. Without this, ~29% of rolls on a 1200 map
     * fell outside the world and were clamped onto the border, piling spawns up on
     * the map edges.
     *
     * Uses the shorter edge so the disc stays inside non-square maps, and is capped
     * just under half that edge so a roll can never be clamped.
     */
    public float spawnRadius(){
        int shortEdge = Math.min(world.width(), world.height());
        if(shortEdge <= 0) return spawnRadiusTiles;

        float scaled = spawnRadiusTiles * (shortEdge / referenceMapTiles);

        return Mathf.clamp(scaled, 0f, Math.max(0f, shortEdge / 2f - 1f));
    }

    /**
     * Random point within {@link #spawnRadius()} of the map center, re-rolled until
     * the distance to the closest crux unit is at least minCruxDistanceTiles.
     */
    @Nullable Tile findSpawnTile(UnitType type){
        int centerX = world.width() / 2;
        int centerY = world.height() / 2;
        float minCruxWorld = minCruxDistanceTiles * tilesize;
        float spawnRadiusScaled = spawnRadius();

        Tile best = null;
        float bestDst = -1f;

        for(int i = 0; i < spawnTries; i++){
            float angle = Mathf.random(360f);
            float radius =
                spawnRadiusScaled * Mathf.sqrt(Mathf.random());

            int tx = Mathf.clamp(
                centerX + (int)Angles.trnsx(angle, radius),
                0,
                world.width() - 1
            );

            int ty = Mathf.clamp(
                centerY + (int)Angles.trnsy(angle, radius),
                0,
                world.height() - 1
            );

            Tile tile = world.tile(tx, ty);

            if(tile == null || tile.solid()) continue;

            if(
                !type.flying
                    && tile.floor() != null
                    && tile.floor().isLiquid
            ){
                continue;
            }

            if(
                StormSystem.inStorm(
                    tile.worldx(),
                    tile.worldy()
                )
            ){
                continue;
            }

            float dst = distanceToNearestCrux(
                tile.worldx(),
                tile.worldy()
            );

            if(dst > bestDst){
                bestDst = dst;
                best = tile;
            }

            if(dst >= minCruxWorld){
                return tile;
            }
        }

        return best;
    }

    /**
     * Spawn near the sharded player with the best score:
     * (sum of sharded unit hp) - (sum of non-sharded unit hp) within 40 tiles.
     * Falls back best -> second best -> ... Null if no other sharded player
     * is online (first sharded player) or nobody had a usable tile.
     */
    @Nullable Tile findShardedSpawnTile(UnitType type, Player joining){
        Seq<Player> candidates = new Seq<>();

        for(Player p : Groups.player){
            if(p == joining || p.con == null || !p.con.isConnected()) continue;
            if(p.team() != Team.sharded) continue;
            if(effectivePosition(p, Tmp.v1) == null) continue;
            candidates.add(p);
        }

        if(candidates.isEmpty()) return null;

        //score once, then sort best-first
        ObjectFloatMap<Player> scores = new ObjectFloatMap<>();
        for(Player p : candidates){
            Vec2 pos = effectivePosition(p, Tmp.v1);
            scores.put(p, pos == null ? -Float.MAX_VALUE : shardedScore(pos.x, pos.y));
        }
        candidates.sort((a, b) -> Float.compare(scores.get(b, 0f), scores.get(a, 0f)));

        for(Player p : candidates){
            Vec2 pos = effectivePosition(p, Tmp.v1);
            if(pos == null) continue;

            Tile tile = findTileNearSharded(pos.x, pos.y, type);
            if(tile != null) return tile;
        }

        return null;
    }

    float shardedScore(float x, float y){
        float radius = shardedScoreRadiusTiles * tilesize;
        float sum = 0f;

        for(Unit u : Groups.unit){
            if(u == null || !u.isValid()) continue;
            if(!Mathf.within(x, y, u.x, u.y, radius)) continue;

            sum += u.team == Team.sharded ? u.health : -u.health;
        }

        return sum;
    }

    /** Checks EVERY tile within the 10-tile radius; picks a random valid one. */
    @Nullable Tile findTileNearSharded(float wx, float wy, UnitType type){
        int cx = (int)(wx / tilesize), cy = (int)(wy / tilesize);
        int r = shardedSpawnRadiusTiles;
        Seq<Tile> valid = new Seq<>();

        for(int dx = -r; dx <= r; dx++){
            for(int dy = -r; dy <= r; dy++){
                if(dx * dx + dy * dy > r * r) continue;

                Tile tile = world.tile(cx + dx, cy + dy);
                if(tile == null || tile.solid()) continue;

                if(!type.flying && tile.floor() != null && tile.floor().isLiquid) continue;

                if(StormSystem.inStorm(tile.worldx(), tile.worldy())) continue;

                if(nearNonShardedPlayer(tile.worldx(), tile.worldy())) continue;

                valid.add(tile);
            }
        }

        return valid.isEmpty() ? null : valid.random();
    }

    boolean nearNonShardedPlayer(float x, float y){
        float minDst = minNonShardedPlayerDistanceTiles * tilesize;

        for(Player p : Groups.player){
            if(p.con == null || !p.con.isConnected()) continue;
            if(p.team() == Team.sharded) continue;

            //covers units stored in payload blocks too
            Vec2 pos = effectivePosition(p, Tmp.v2);
            if(pos != null && pos.within(x, y, minDst)) return true;
        }

        return false;
    }

    float distanceToNearestCrux(float x, float y){
        float best = Float.MAX_VALUE;

        for(Unit unit : Groups.unit){
            if(
                unit == null
                    || unit.team != Team.crux
                    || !unit.isValid()
            ){
                continue;
            }

            best = Math.min(
                best,
                Mathf.dst(x, y, unit.x, unit.y)
            );
        }

        for(Crux.VirtualUnit virtual : crux.hiddenUnits){
            best = Math.min(
                best,
                Mathf.dst(x, y, virtual.x, virtual.y)
            );
        }

        return best;
    }

    void handleOwnedUnitLost(String uuid){
        owned.remove(uuid);
        holders.remove(uuid);
        fastTravelPayloads.remove(uuid);
        fastTravelBoarding.remove(uuid);
        lostScans.remove(uuid);
        lastExitOffer.remove(uuid);
        lastRespawnOffer.remove(uuid);
        activeJoinMenus.remove(uuid);

        respawnAt.put(
            uuid,
            Time.millis()
                + (long)(respawnUnlockSeconds * 1000)
        );

        Player player = playerByUuid(uuid);

        if(player != null){
            player.sendMessage(
                "[scarlet]You died![] [accent]/respawn[] unlocks in "
                    + (int)respawnUnlockSeconds
                    + " seconds."
            );

            player.clearUnit();
        }
    }

    // == periodic upkeep ==

    /** Track which payload block / carrier currently holds each off-world owned unit. */
    void scanHolders(){
        lostBuffer.clear();

        for(ObjectMap.Entry<String, Unit> entry : owned){
            String uuid = entry.key;
            Unit unit = entry.value;

            if(unit == null){
                lostBuffer.add(uuid);
                continue;
            }

            if(unit.dead()){
                // UnitDestroyEvent handles ordinary death.
                continue;
            }

            /*
             * Fast Travel payloads are checked before isValid(). This matters
             * when the unit is incorrectly both in the carrier and added to the
             * world due to a desync.
             */
            if(fastTravelPayloads.contains(uuid)){
                Posc holder = findHolder(unit);

                if(holder != null){
                    holders.put(uuid, holder);
                    lostScans.remove(uuid);

                    if(unit.isAdded()){
                        unit.remove();
                    }

                    Player player = playerByUuid(uuid);

                    if(
                        player != null
                            && player.unit() != null
                    ){
                        player.clearUnit();
                    }

                    continue;
                }
            }

            if(unit.isValid()){
                holders.remove(uuid);
                lostScans.remove(uuid);
                continue;
            }

            // Alive but not in the world: it must be inside a payload somewhere.
            Posc holder = findHolder(unit);

            if(holder != null){
                holders.put(uuid, holder);
                lostScans.remove(uuid);
            }else{
                int misses = lostScans.get(uuid, 0) + 1;
                lostScans.put(uuid, misses);

                if(misses >= lostScanThreshold){
                    lostBuffer.add(uuid);
                }
            }
        }

        for(String uuid : lostBuffer){
            handleOwnedUnitLost(uuid);
        }
    }

    @Nullable Posc findHolder(Unit unit){
        if(unit == null) return null;

        for(Building building : Groups.build){
            Payload payload = building.getPayload();

            if(
                payload == null
                    && building
                        instanceof PayloadConveyor.PayloadConveyorBuild conveyor
            ){
                payload = conveyor.item;
            }

            if(
                payload instanceof UnitPayload unitPayload
                    && unitPayload.unit == unit
            ){
                return building;
            }
        }

        for(Unit carrierUnit : Groups.unit){
            if(
                carrierUnit instanceof Payloadc payloadCarrier
                    && payloadCarrier.payloads().contains(
                        payload ->
                            payload instanceof UnitPayload unitPayload
                                && unitPayload.unit == unit
                    )
            ){
                return carrierUnit;
            }
        }

        return null;
    }

    /** Players may only ever control their owned unit. Crux (and StormSystem-exempt) players are skipped entirely. */
    void enforceControl(){
        for(Player player : Groups.player){
            if(
                player.con == null
                    || !player.con.isConnected()
            ){
                continue;
            }

            if(ownershipExempt(player)) continue;

            String uuid = player.uuid();
            Unit ownedUnit = owned.get(uuid);

            if(fastTravelBoarding.contains(uuid)){
                if(player.unit() != null){
                    player.clearUnit();
                }

                continue;
            }

            /*
             * An FT passenger is always off-world. Even if it gets randomly
             * re-added by a payload/network race, remove it again immediately.
             */
            if(fastTravelPayloads.contains(uuid)){
                if(
                    ownedUnit != null
                        && ownedUnit.isAdded()
                ){
                    ownedUnit.remove();
                }

                if(player.unit() != null){
                    player.clearUnit();
                }

                continue;
            }

            // No living owned unit: they may not be in ANY unit.
            if(ownedUnit == null || ownedUnit.dead()){
                if(player.unit() != null){
                    player.clearUnit();
                }

                continue;
            }

            // Owned unit alive but off-world (inside a payload): same rule.
            if(!ownedUnit.isValid()){
                if(
                    player.unit() != null
                        && player.unit() != ownedUnit
                ){
                    player.clearUnit();
                }

                continue;
            }

            if(player.unit() != ownedUnit){
                player.unit(ownedUnit);
            }
        }
    }

    /** Offer /exit via private message every exitReminderSeconds while stored in a payload block. */
    void offerExitCommand(){
        for(Player player : Groups.player){
            if(
                player.con == null
                    || !player.con.isConnected()
            ){
                continue;
            }

            String uuid = player.uuid();
            Unit unit = owned.get(uuid);

            if(
                unit == null
                    || unit.dead()
                    || unit.isValid()
            ){
                continue;
            }

            Posc holder = holders.get(uuid);

            if(
                !(holder instanceof Building building)
                    || !building.isValid()
            ){
                continue;
            }

            offerExitText(uuid, building, player);
        }
    }

    void offerExitText(
        String uuid,
        Building building,
        Player player
    ){
        long now = Time.millis();

        if(
            now - lastExitOffer.get(uuid, 0L)
                >= (long)(exitReminderSeconds * 1000)
        ){
            lastExitOffer.put(uuid, now);

            player.sendMessage(
                "[accent]You are in a [white]"
                    + building.block.name
                    + "[accent]. Type [white]/exit[] to climb out."
            );
        }
    }

    /** Once the unlock delay has passed, repeatedly offer /respawn via private message. */
    void offerRespawnCommand(){
        for(Player player : Groups.player){
            if(
                player.con == null
                    || !player.con.isConnected()
            ){
                continue;
            }

            if(
                !StormSystem.respawnAllowed()
                    || ownershipExempt(player)
            ){
                continue;
            }

            String uuid = player.uuid();
            Long at = respawnAt.get(uuid);

            if(
                at == null
                    || Time.millis() < at
                    || !needsUnit(player)
            ){
                continue;
            }

            long now = Time.millis();

            if(
                now - lastRespawnOffer.get(uuid, 0L)
                    >= (long)(respawnOfferSeconds * 1000)
            ){
                lastRespawnOffer.put(uuid, now);

                player.sendMessage(
                    "[accent]Type [white]/respawn[] to start over."
                );
            }
        }
    }

    void syncPayloadHolder(Building build){
        if(
            build == null
                || !build.isValid()
                || !net.server()
        ){
            return;
        }

        syncOne(build);

        for(int i = 0; i < 4; i++){
            Building near = build.nearby(i);

            if(
                near instanceof PayloadConveyor.PayloadConveyorBuild
            ){
                syncOne(near);
            }
        }
    }

    void syncOne(Building building){
        if(
            building == null
                || !building.isValid()
                || !net.server()
        ){
            return;
        }

        mindustry.core.NetServer.syncBuilding(building);

        Time.run(2f, () -> {
            if(building.isValid() && net.server()){
                mindustry.core.NetServer.syncBuilding(building);
            }
        });
    }

    void exit(Player player){
        if(zombiemode.items.ColouringSystem.exit(player)) return;
        String uuid = player.uuid();
        Unit unit = owned.get(uuid);

        if(
            unit == null
                || unit.dead()
                || unit.isValid()
        ){
            player.sendMessage(
                "[scarlet]Your unit is not inside a payload block."
            );
            return;
        }

        Posc holder = findHolder(unit);

        if(
            !(holder instanceof Building)
                || !((Building)holder).isValid()
        ){
            holder = findHolder(unit);
        }

        if(!(holder instanceof Building build)){
            player.sendMessage(
                "[scarlet]Failed to exit. Try again"
            );
            return;
        }

        Payload taken = build.takePayload();

        if(
            !(taken instanceof UnitPayload unitPayload)
                || unitPayload.unit != unit
        ){
            if(taken != null){
                build.handlePayload(build, taken);
                syncPayloadHolder(build);
            }

            player.sendMessage(
                "[scarlet]Failed to exit. Try again"
            );
            return;
        }

        if(tryDump(build, unitPayload)){
            syncPayloadHolder(build);

            holders.remove(uuid);
            fastTravelPayloads.remove(uuid);
            lastExitOffer.remove(uuid);

            player.sendMessage(
                "[accent]You climbed out!"
            );
        }else{
            build.handlePayload(build, unitPayload);
            syncPayloadHolder(build);

            player.sendMessage(
                "[scarlet]No space to exit here![] Try again later."
            );
        }
    }

    boolean tryDump(
        Building build,
        UnitPayload payload
    ){
        float edge =
            build.block.size * tilesize / 2f
                + payload.unit.hitSize / 2f
                + 2f;

        float[] offsets = {
            0f, 0f,
            edge, 0f,
            -edge, 0f,
            0f, edge,
            0f, -edge
        };

        for(int i = 0; i < offsets.length; i += 2){
            payload.set(
                build.x + offsets[i],
                build.y + offsets[i + 1],
                payload.rotation()
            );

            if(payload.dump()){
                return true;
            }
        }

        return false;
    }

    // == Fast Travel payload helpers ==

    static void beginFastTravelBoarding(String uuid){
        if(instance == null || uuid == null) return;

        instance.fastTravelBoarding.add(uuid);
    }

    static void cancelFastTravelBoarding(String uuid){
        if(instance == null || uuid == null) return;

        instance.fastTravelBoarding.remove(uuid);
    }

    /**
     * Marks an owned unit as stored inside a Fast Travel carrier.
     *
     * This method is intentionally safe to call every tick. If a desync or
     * another system re-adds the passenger to Groups.unit while it is still
     * in the payload, it is immediately removed again.
     */
    static void markFastTravelPayload(
        String uuid,
        Unit unit,
        Posc holder
    ){
        if(
            instance == null
                || uuid == null
                || unit == null
                || holder == null
        ){
            return;
        }

        instance.fastTravelBoarding.remove(uuid);

        if(instance.owned.get(uuid) != unit) return;

        instance.fastTravelPayloads.add(uuid);
        instance.holders.put(uuid, holder);
        instance.lostScans.remove(uuid);

        /*
         * Authoritative duplicate repair: the same Unit object must not be
         * both added to Groups.unit and present inside UnitPayload.
         */
        if(unit.isAdded()){
            unit.remove();
        }

        Player player = instance.playerByUuid(uuid);

        if(
            player != null
                && player.unit() != null
        ){
            player.clearUnit();
        }
    }

    /**
     * Clears the special FT payload guard after UnitPayload.dump() succeeds.
     * UnitUnloadEvent normally does this too, but the explicit call prevents
     * an event-order race from removing the freshly dumped unit again.
     */
    static void finishFastTravelPayload(Unit unit){
        if(instance == null || unit == null) return;

        String uuid = instance.ownerOf(unit);
        if(uuid == null) return;

        instance.fastTravelPayloads.remove(uuid);
        instance.holders.remove(uuid);
        instance.lostScans.remove(uuid);
    }

    /** Kill an owned unit while it is stored inside a payload (e.g. storm damage). */
    public static void killStoredUnit(
        String uuid,
        Unit unit
    ){
        if(
            instance == null
                || uuid == null
                || unit == null
        ){
            return;
        }

        if(instance.owned.get(uuid) != unit) return;

        Posc holder = instance.holders.get(uuid);

        // Pull the corpse out of whatever is holding it.
        if(holder instanceof Building building && building.isValid()){
            Payload payload = building.getPayload();

            if(
                payload instanceof UnitPayload unitPayload
                    && unitPayload.unit == unit
            ){
                building.takePayload();
            }else if(
                building
                    instanceof PayloadConveyor.PayloadConveyorBuild conveyor
                    && conveyor.item
                        instanceof UnitPayload unitPayload
                    && unitPayload.unit == unit
            ){
                conveyor.item = null;
            }

            instance.syncPayloadHolder(building);
        }else if(holder instanceof Payloadc carrier){
            carrier.payloads().remove(
                payload ->
                    payload instanceof UnitPayload unitPayload
                        && unitPayload.unit == unit
            );
        }

        unit.health = 0f;

        // Visible/audible feedback at the holder so it doesn't die silently.
        if(holder != null){
            Call.effect(
                Fx.dynamicExplosion,
                holder.x(),
                holder.y(),
                1f,
                Color.white
            );

            Call.soundAt(
                Sounds.explosion,
                holder.x(),
                holder.y(),
                1f,
                1f
            );
        }

        instance.handleOwnedUnitLost(uuid);
    }

    // == helpers ==

    /** Callback for iterating owned units stored inside a payload holder. */
    public interface PayloadUnitCons{
        void get(String uuid, Unit unit, Posc holder);
    }

    /** Iterate owned units that are alive but currently stored inside a payload block / carrier. */
    public static void eachPayloadUnit(PayloadUnitCons cons){
        if(instance == null) return;

        for(ObjectMap.Entry<String, Posc> entry : instance.holders){
            Unit unit = instance.owned.get(entry.key);

            // isValid() means it's on the map; the normal damage loop already covers it.
            if(
                unit == null
                    || unit.dead()
                    || unit.isValid()
            ){
                continue;
            }

            Posc holder = entry.value;

            if(
                holder instanceof Building building
                    && !building.isValid()
            ){
                continue;
            }

            if(
                holder instanceof Unit holderUnit
                    && !holderUnit.isValid()
            ){
                continue;
            }

            cons.get(entry.key, unit, holder);
        }
    }

    /** Connected player owning the given uuid, or null. */
    public static @Nullable Player playerOf(String uuid){
        if(instance == null || uuid == null) return null;

        Player player = instance.playerByUuid(uuid);

        return player != null
            && player.con != null
            && player.con.isConnected()
            ? player
            : null;
    }

    /**
     * Resolve where a player effectively is: their controlled unit, or the
     * payload holder (block / carrier unit) containing their owned unit.
     * Null if neither.
     */
    public static @Nullable Vec2 effectivePosition(
        Player player,
        Vec2 out
    ){
        if(player == null) return null;

        if(
            !player.dead()
                && player.unit() != null
                && player.unit().isValid()
        ){
            return out.set(
                player.unit().x,
                player.unit().y
            );
        }

        if(instance != null){
            Posc holder = instance.holders.get(player.uuid());

            if(
                holder instanceof Building building
                    && building.isValid()
            ){
                return out.set(building.x, building.y);
            }

            if(
                holder instanceof Unit unit
                    && unit.isValid()
            ){
                return out.set(unit.x, unit.y);
            }
        }

        return null;
    }

    boolean needsUnit(Player player){
        Unit unit = owned.get(player.uuid());
        return unit == null || unit.dead();
    }

    boolean valid(@Nullable Player player){
        return player != null
            && player.con != null
            && player.con.isConnected()
            && state.isGame();
    }

    /**
     * Crux-team players (and anyone StormSystem currently grants free control
     * to) are exempt from the UUID-based ownership lifecycle: they use plain
     * Mindustry unit possession and must never be pulled into the join/menu
     * flow, ownership enforcement, or respawn offers.
     */
    boolean ownershipExempt(@Nullable Player player){
        return player != null
            && (
                player.team() == Team.crux
                    || StormSystem.freeCruxControl(player)
            );
    }

    @Nullable String ownerOf(Unit unit){
        if(unit == null) return null;

        for(ObjectMap.Entry<String, Unit> entry : owned){
            if(entry.value == unit){
                return entry.key;
            }
        }

        return null;
    }

    @Nullable Player playerByUuid(String uuid){
        return Groups.player.find(
            player -> uuid.equals(player.uuid())
        );
    }

    /** In-memory only: tracks a player's painted unit type for the current match (reset on WorldLoadEvent). */
    public void persistColour(@Nullable Player player, @Nullable Unit unit){
        if(player == null || unit == null || unit.type == null) return;
        paintedUnitTypes.put(player.uuid(), unit.type.name);
    }

    public @Nullable String getPersistedColour(@Nullable Player player){
        return player == null ? null : paintedUnitTypes.get(player.uuid());
    }

    public void requestOpenTeamMenu(@Nullable Player player){
        if(player == null || player.con == null || !player.con.isConnected()) return;
        showTeamChoice(player);
    }

    public static Seq<Player> playersWithUnits(){
        if(instance == null) return new Seq<>();
        Seq<Player> out = new Seq<>();
        for(ObjectMap.Entry<String, Player> entry : instance.trackedPlayers){
            Unit u = instance.owned.get(entry.key);
            if(u != null && !u.dead()) out.add(entry.value);
        }
        return out;
    }

    public void onPlayerDataWiped(@Nullable Player player){
        if(player == null) return;
        String uuid = player.uuid();
        paintedUnitTypes.remove(uuid);
        trackedPlayers.remove(uuid);
        respawnAt.remove(uuid);
        lastRespawnOffer.remove(uuid);
        lastExitOffer.remove(uuid);
    }

    /**
     * Pin the player's camera to the unit for cameraSnapSeconds (repeated
     * sends so nothing the client does in between can yank the camera back).
     */
    public void snapCamera(Player player, Unit unit){
        int sends = Math.max(
            1,
            (int)(cameraSnapSeconds * 60f / 3f)
        );

        for(int i = 0; i <= sends; i++){
            Time.run(i * 3f, () -> {
                if(
                    player.con != null
                        && player.con.isConnected()
                        && unit.isValid()
                ){
                    Call.setCameraPosition(
                        player.con,
                        unit.x,
                        unit.y
                    );
                }
            });
        }
    }
}