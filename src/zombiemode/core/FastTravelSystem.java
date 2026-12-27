package zombiemode.core;

import arc.Events;
import arc.math.Angles;
import arc.math.Mathf;
import arc.math.geom.Point2;
import arc.math.geom.Vec2;
import arc.struct.IntMap;
import arc.struct.IntSet;
import arc.struct.ObjectMap;
import arc.struct.Seq;
import arc.util.Log;
import arc.util.Time;
import arc.util.Timer;
import arc.util.Tmp;
import mindustry.Vars;
import mindustry.content.Blocks;
import mindustry.content.Fx;
import mindustry.content.Items;
import mindustry.content.StatusEffects;
import mindustry.entities.EntityGroup;
import mindustry.entities.Units;
import mindustry.game.EventType.ConfigEvent;
import mindustry.game.EventType.DepositEvent;
import mindustry.game.EventType.PlayerLeave;
import mindustry.game.EventType.Trigger;
import mindustry.game.EventType.WorldLoadEvent;
import mindustry.game.MapObjectives;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.gen.Call;
import mindustry.gen.Groups;
import mindustry.gen.Payloadc;
import mindustry.gen.Player;
import mindustry.gen.Unit;
import mindustry.type.UnitType;
import mindustry.ui.Menus;
import mindustry.world.Block;
import mindustry.world.Tile;
import mindustry.world.blocks.logic.MessageBlock;
import mindustry.world.blocks.logic.SwitchBlock;
import mindustry.world.blocks.payloads.Payload;
import mindustry.world.blocks.payloads.UnitPayload;

public class FastTravelSystem{

    public static final int COAL_COST = 100;
    public static final int REUSE_COAL_COST = 10;

    public static final String STATION_BLOCK_NAME = "dp-ft-station";
    public static final String UNIT_TYPE_NAME = "dp-fast-travel";

    private static final int MSG_SEARCH_RADIUS = 3;

    private static final float CALL_RANGE = 15f;
    /** Maximum distance from the edge of a station for interaction. */
    private static final float INTERACTION_RANGE_TILES = 15f;
    private static final float ABORT_RANGE = 25f;
    private static final float PICKUP_SPEED = 3.5f;

    /** Delay after clearUnit before remove/pickup so clients stop treating the unit as local player. */
    private static final float GRAB_DELAY_TICKS = 18f;

    private static final float CALL_WAIT_TICKS = 60f * 60f;
    private static final float MIN_DWELL_TICKS = 10f * 60f;
    private static final float REUSE_WINDOW_TICKS = 60f * 60f;

    private static final int DROP_RADIUS_TILES = 10;
    /** World units per tick while flying from station to a drop tile. */
    private static final float DROP_FLY_SPEED = 5.6f;

    /** Beyond this radius (tiles) the carrier moves at full speed. */
    private static final float STATION_SLOW_RADIUS_TILES = 40f;
    /** Within this radius (tiles) the carrier is pinned to the minimum speed. */
    private static final float STATION_VERY_SLOW_RADIUS_TILES = 15f;
    /** 2x the old minimum (0.04). */
    private static final float MIN_STATION_SPEED_SCALE = 0.14f;

    /** Station markers only appear for a player within this many tiles of a station. */
    private static final float MARKER_REVEAL_RADIUS_TILES = 20f;

    /** High base so FT marker ids don't collide with map/logic markers. */
    private static final int MARKER_ID_BASE = 1_500_000;

    /** Travel-status markers live in their own id space, above station markers. */
    private static final int TRAVEL_MARKER_ID_BASE = 2_000_000;

    /** Camera follow smoothing. Lower = smoother/slower. */
    private static final float CAMERA_LERP = 0.1f;

    /**
     * Marker square radius in world units. The old text label rendered roughly
     * 8 world units tall at fontSize 1; a square 10x that size = 80 wide/high,
     * i.e. a half-extent of 40.
     */
    private static final float MARKER_HALF_SIZE = 40f;

    private static int nextTravelMarkerId = TRAVEL_MARKER_ID_BASE;

    private int menuId;
    private Block stationBlock;
    private UnitType ftUnit;

    private final Seq<StationData> stations = new Seq<>();
    private final Seq<ActiveTravel> activeTravels = new Seq<>();
    private final ObjectMap<Player, PendingMenu> pendingMenus = new ObjectMap<>();

    /** uuid -> currently visible route ids for that player. */
    private final ObjectMap<String, IntSet> playerVisibleRoutes = new ObjectMap<>();

    private final IntSet tmpDesired = new IntSet();
    private final IntSet tmpToRemove = new IntSet();

    private Timer.Task scanTask;

    public void start(){
        if(!"true".equals(System.getProperty("zombiemode.teampatcher.active"))){
            Log.err("YOU DID NOT RUN THE SERVER WITH -javaagent");
            Log.err("NOW YOU WILL SUFFER");
            Timer.schedule(()->{
                String penis = null;
                penis.length();
            },5);
        }

        menuId = Menus.registerMenu(this::handleMenu);

        Events.on(WorldLoadEvent.class, e -> {
            stations.clear();
            activeTravels.clear();
            pendingMenus.clear();
            playerVisibleRoutes.clear();

            stationBlock = null;
            ftUnit = null;

            if(scanTask != null) scanTask.cancel();

            scanTask = Timer.schedule(() -> {
                scanStations();
                linkStations();
                scanTask = null;
            }, 5f);
        });

        Events.on(PlayerLeave.class, e -> {
            pendingMenus.remove(e.player);
            clearPlayerMarkers(e.player);

            // Travel markers are per-connection and die with the client;
            // reset the cached text so a reused/reassigned travel doesn't
            // think its marker is still displayed somewhere.
            for(ActiveTravel travel : activeTravels){
                if(travel.caller == e.player){
                    travel.lastMarkerText = "";
                }
            }
        });

        Events.on(ConfigEvent.class, e -> {
            if(e.player == null || e.tile == null) return;
            if(!isStation(e.tile.block)) return;

            if(e.tile instanceof SwitchBlock.SwitchBuild sb){
                sb.enabled = true;
                Call.tileConfig(null, e.tile, true);
            }

            if(!requireStationInteractionRange(e.player, e.tile)){
                return;
            }

            StationData station = getStation(e.tile.tileX(), e.tile.tileY());
            if(station != null){
                processStationTap(station, e.player);
            }
        });

        // Vanilla transferInventory() reaches DepositEvent, but acceptStack()
        // returns 0 whenever the depositing unit's team differs from the
        // station's real (derelict) team. This completes that rejected
        // transfer server-side, without needing a custom SwitchBuild.
        Events.on(DepositEvent.class, this::handleStationDeposit);

        Events.run(Trigger.update, () -> {
            updateTravels();
            updatePlayerMarkers();
        });
    }

    // ------------------------------------------------------------------------
    // Station helpers
    // ------------------------------------------------------------------------

    private boolean requireStationInteractionRange(Player player, Building station){
        Unit unit = PlayerUnitSystem.ownedUnit(player);

        if(unit != null && unit.isValid() && !unit.dead()){
            // Adding half the hit size measures approximately from the station edge.
            float range =
                INTERACTION_RANGE_TILES * Vars.tilesize
                    + station.hitSize() / 2f;

            if(unit.within(station, range)){
                return true;
            }
        }

        player.sendMessage(
            "[scarlet]Too far from the station to use Fast Travel"
        );
        return false;
    }

    private boolean isStation(Block block){
        if(stationBlock == null){
            stationBlock = Vars.content.block(STATION_BLOCK_NAME);
            if(stationBlock == null){
                stationBlock = Vars.content.blocks().find(b -> b.name.endsWith("ft-station"));
            }
        }
        return stationBlock != null && block == stationBlock;
    }

    private StationData getStation(int x, int y){
        return stations.find(s -> Math.abs(s.x - x) <= 1 && Math.abs(s.y - y) <= 1);
    }

    private Building stationBuild(StationData station){
        Tile tile = Vars.world.tile(station.x, station.y);
        return tile != null && isStation(tile.block()) ? tile.build : null;
    }

    private void scanStations(){
        if(stationBlock == null && !isStation(Blocks.air)){
            // trigger lookup
        }

        Block block = stationBlock;
        if(block == null){
            Log.err("[FastTravel] Station block not found!");
            return;
        }

        for(Tile tile : Vars.world.tiles){
            if(tile.block() != block || !tile.isCenter()) continue;

            if(tile.build != null && tile.build.team != Team.derelict){
                tile.build.changeTeam(Team.derelict);
            }

            Tile msgTile = findNearestMessage(tile, block.size);
            if(msgTile == null){
                Log.warn("[FastTravel] Station at @,@ has no message block - skipped.", tile.x, tile.y);
                continue;
            }

            try{
                String text = String.valueOf(((MessageBlock.MessageBuild)msgTile.build).config());
                String[] parts = text.trim().split("[,;\\s]+");
                int route = Integer.parseInt(parts[0]);
                int id = Integer.parseInt(parts[1]);

                StationData data = new StationData(tile.x, tile.y, route, id);
                data.markerId = MARKER_ID_BASE + stations.size;
                stations.add(data);

                if(tile.build instanceof SwitchBlock.SwitchBuild sb){
                    sb.enabled = true;
                }

                msgTile.setNet(Blocks.air);
            }catch(Exception ex){
                Log.err("[FastTravel] Bad config message near @,@", tile.x, tile.y);
            }
        }

        Log.info("[FastTravel] Configured @ stations.", stations.size);
    }

    private Tile findNearestMessage(Tile center, int blockSize){
        int radius = MSG_SEARCH_RADIUS + blockSize / 2;
        Tile best = null;
        float bestDst = Float.MAX_VALUE;

        for(int dx = -radius; dx <= radius; dx++){
            for(int dy = -radius; dy <= radius; dy++){
                Tile tile = Vars.world.tile(center.x + dx, center.y + dy);
                if(tile != null && tile.build instanceof MessageBlock.MessageBuild){
                    float dst = Mathf.dst2(dx, dy);
                    if(dst < bestDst){
                        bestDst = dst;
                        best = tile;
                    }
                }
            }
        }
        return best;
    }

    private void linkStations(){
        IntMap<Seq<StationData>> routes = new IntMap<>();
        for(StationData station : stations){
            routes.get(station.route, Seq::new).add(station);
        }

        for(IntMap.Entry<Seq<StationData>> entry : routes){
            Seq<StationData> route = entry.value;
            if(route.size < 2){
                Log.err("[FastTravel] Route @ has only 1 station - disabled.", entry.key);
                continue;
            }

            route.sort(s -> s.id);
            for(int i = 0; i < route.size; i++){
                StationData station = route.get(i);
                station.next = route.get((i + 1) % route.size);
                station.prev = route.get((i - 1 + route.size) % route.size);
            }
        }
    }

    // ------------------------------------------------------------------------
    // Per-player route markers (minimap only, 20-tile reveal)
    // ------------------------------------------------------------------------

    private MapObjectives.ShapeMarker makeMarker(StationData station){
        MapObjectives.ShapeMarker marker = new MapObjectives.ShapeMarker(
            station.x * Vars.tilesize,
            station.y * Vars.tilesize
        );
        marker.sides = 4;
        marker.rotation = 45f; // axis-aligned square
        marker.radius = MARKER_HALF_SIZE;
        marker.fill = true;
        marker.outline = false;

        // route colour = colour of the team with number (route + 1)
        Team routeTeam = Team.get(Mathf.clamp(station.route + 1, 0, Team.all.length - 1));
        marker.color.set(routeTeam.color);

        // minimap only, never in the world
        marker.world = false;
        marker.minimap = true;

        return marker;
    }

    private void showRouteMarkers(Player player, int route){
        if(player == null || player.con == null || !player.con.isConnected()) return;

        for(StationData station : stations){
            if(station.route != route) continue;
            // per-connection overload: only that client adds the marker
            Call.createMarker(player.con, station.markerId, makeMarker(station));
        }
    }

    private void hideRouteMarkers(Player player, int route){
        if(player == null || player.con == null || !player.con.isConnected()) return;

        for(StationData station : stations){
            if(station.route != route) continue;
            Call.removeMarker(player.con, station.markerId);
        }
    }

    private void clearPlayerMarkers(Player player){
        if(player == null) return;

        IntSet routes = playerVisibleRoutes.remove(player.uuid());
        if(routes == null || routes.isEmpty()) return;

        // only attempt network remove while still connected
        if(player.con != null && player.con.isConnected()){
            routes.each(route -> hideRouteMarkers(player, route));
        }
    }

    /**
     * For each player: if within 20 tiles of any station, show every station
     * on that route (only) on their client. Leave range -> hide that route.
     * Near multiple routes -> show each of those routes.
     */
    private void updatePlayerMarkers(){
        if(stations.isEmpty() || Vars.net.client()) return;

        float rangeWorld = MARKER_REVEAL_RADIUS_TILES * Vars.tilesize;
        float range2 = rangeWorld * rangeWorld;

        for(Player player : Groups.player){
            if(player.con == null || !player.con.isConnected()) continue;

            float px = player.x;
            float py = player.y;
            Unit unit = player.unit();
            if(unit != null && unit.isValid()){
                px = unit.x;
                py = unit.y;
            }

            IntSet desired = tmpDesired;
            desired.clear();
            for(StationData station : stations){
                float dx = station.x * Vars.tilesize - px;
                float dy = station.y * Vars.tilesize - py;
                if(dx * dx + dy * dy <= range2){
                    desired.add(station.route);
                }
            }

            String uuid = player.uuid();
            IntSet current = playerVisibleRoutes.get(uuid);
            if(current == null){
                current = new IntSet();
                playerVisibleRoutes.put(uuid, current);
            }

            // hide routes no longer in range
            IntSet toRemove = tmpToRemove;
            toRemove.clear();
            IntSet cur = current;
            cur.each(route -> {
                if(!desired.contains(route)) toRemove.add(route);
            });
            toRemove.each(route -> {
                hideRouteMarkers(player, route);
                cur.remove(route);
            });

            // show newly revealed routes
            desired.each(route -> {
                if(!cur.contains(route)){
                    showRouteMarkers(player, route);
                    cur.add(route);
                }
            });
        }
    }

    // ------------------------------------------------------------------------
    // Per-travel status markers (caller's connection only)
    // ------------------------------------------------------------------------

    /**
     * Creates or replaces the travel's status marker on the caller's client.
     * Re-sends only when the text actually changes, so a persistent marker
     * replaces the old flickering repeated Call.label() spam. Sent exclusively
     * to travel.caller.con — no other player ever receives it.
     */
    private void updateTravelMarker(ActiveTravel travel, String text, float x, float y){
        if(text.equals(travel.lastMarkerText)) return;

        Player p = travel.caller;
        if(p == null || p.con == null || !p.con.isConnected()) return;

        travel.lastMarkerText = text;

        MapObjectives.TextMarker marker = new MapObjectives.TextMarker(text, x, y);
        marker.fontSize = 1f;
        marker.world = true;
        marker.minimap = false;

        // same id -> client replaces the existing marker in place
        Call.createMarker(p.con, travel.travelMarkerId, marker);
    }

    /** Removes the travel's status marker from the caller's client, if shown. */
    private void clearTravelMarker(ActiveTravel travel){
        if(travel.lastMarkerText.isEmpty()) return;

        Player p = travel.caller;
        travel.lastMarkerText = "";

        if(p != null && p.con != null && p.con.isConnected()){
            Call.removeMarker(p.con, travel.travelMarkerId);
        }
    }

    // ------------------------------------------------------------------------
    // Interaction
    // ------------------------------------------------------------------------

    /**
     * Sets the station's coal count directly and broadcasts the change to
     * clients, so every viewer's local ItemModule stays in sync with the
     * server's authoritative total.
     */
    private void setStationCoal(Building build, int amount){
        if(build == null || build.items == null) return;

        Call.setItem(
            build,
            Items.coal,
            Mathf.clamp(amount, 0, COAL_COST)
        );
    }

    /**
     * Completes cross-team coal deposits. The real station is Team.derelict,
     * so Building.acceptStack()'s "source.team() == team" check rejects
     * every deposit from an actual player unit (which can never itself be
     * derelict), causing transferInventory to fire this event with amount
     * == 0. Call.transferItemTo() bypasses that second check and performs
     * the real transfer, while everything else (range, cooldown, admin,
     * interaction) has already been validated by the time this event fires.
     */
    private void handleStationDeposit(DepositEvent event){
        if(Vars.net.client()) return;

        Building build = event.tile;
        Player player = event.player;

        if(build == null || player == null || build.items == null) return;
        if(!isStation(build.block)) return;

        // FT stations only ever accept coal.
        if(event.item != Items.coal) return;

        // A positive amount means vanilla already completed the transfer
        // normally (e.g. same-team station); nothing left to compensate for.
        if(event.amount != 0) return;

        Unit unit = player.unit();
        if(
            unit == null
                || unit.dead()
                || !unit.isValid()
                || unit.item() != Items.coal
                || unit.stack.amount <= 0
        ){
            return;
        }

        int stored = build.items.get(Items.coal);
        int room = COAL_COST - stored;
        int amount = Math.min(room, unit.stack.amount);

        if(amount <= 0) return;

        Call.transferItemTo(
            unit,
            Items.coal,
            amount,
            unit.x,
            unit.y,
            build
        );
    }

    /** Player taps the station while carrying coal -> deposit. Returns true if handled. */
    private boolean tryTapDeposit(StationData station, Player player){
        Building build = stationBuild(station);
        if(build == null || build.items == null) return false;

        Unit unit = player.unit();
        if(unit == null || unit.dead() || unit.item() != Items.coal || unit.stack.amount <= 0){
            return false;
        }

        int stored = build.items.get(Items.coal);
        int room = COAL_COST - stored;          // hard cap: 100
        if(room <= 0) return false;             // full -> fall through to travel menu

        int take = Math.min(room, unit.stack.amount);
        int before = unit.stack.amount;

        // Server-side execution + broadcast to every client that has this building
        // loaded (streamed clients get the coal count + the flying-item effect;
        // clients without the chunk resolve the building to null and no-op safely).
        Call.transferItemTo(unit, Items.coal, take, unit.x, unit.y, build);

        // Defensive: transferItemTo decrements the unit stack in current versions.
        // If this version didn't, do it ourselves; unit snapshots sync it out.
        if(unit.item() == Items.coal && unit.stack.amount == before){
            unit.stack.amount = Math.max(before - take, 0);
        }

        // Absolute clamp — nothing can push it past 100.
        if(build.items.get(Items.coal) > COAL_COST){
            build.items.set(Items.coal, COAL_COST);
        }

        player.sendMessage("[lime]+" + take + " coal[white]  ("
            + build.items.get(Items.coal) + "/" + COAL_COST + ")");
        return true;
    }

    private void processStationTap(StationData station, Player player){
        if(station.prev == null || station.next == null) return;

        if(tryTapDeposit(station, player)) return;

        ActiveTravel parked = findReusableCarrier(station, player);
        if(parked != null){
            reserveReusableCarrier(parked, station, player);
            return;
        }

        Unit passenger = validPassenger(player);
        if(passenger == null) return;

        Building build = stationBuild(station);
        if(build == null) return;

        int coal = build.items == null ? 0 : build.items.get(Items.coal);
        if(coal < COAL_COST){
            player.sendMessage(
                "[scarlet]This station needs " + COAL_COST + " Coal! (has " + coal + ")"
            );
            return;
        }

        PendingMenu pending = new PendingMenu();
        pending.station = station;
        pending.targets.add(station.prev, station.next);
        pendingMenus.put(player, pending);

        Call.menu(
            player.con,
            menuId,
            "Fast Travel",
            "",
            new String[][]{
                {getDirection(station, station.prev)},
                {getDirection(station, station.next)}
            }
        );
    }

    private ActiveTravel findReusableCarrier(StationData station, Player player){
        String uuid = player.uuid();
        return activeTravels.find(tr ->
            tr.state == TravelState.PARKED
                && tr.source == station
                && tr.ownerUuid != null
                && tr.ownerUuid.equals(uuid)
                && tr.unit != null
                && tr.unit.isValid()
                && !hasPayload(tr)
        );
    }

    private void reserveReusableCarrier(
        ActiveTravel travel,
        StationData station,
        Player player
    ){
        Unit passenger = validPassenger(player);
        if(passenger == null) return;

        Building build = stationBuild(station);
        if(build == null) return;

        int coal = build.items == null ? 0 : build.items.get(Items.coal);
        if(coal < REUSE_COAL_COST){
            player.sendMessage(
                "[scarlet]Carrier reuse needs " + REUSE_COAL_COST
                    + " Coal! (has " + coal + ")"
            );
            return;
        }

        StationData next = travel.direction > 0 ? station.next : station.prev;
        if(next == null) return;

        setStationCoal(build, coal - REUSE_COAL_COST);

        // Remove the PARKED marker while travel.caller still points at the
        // connection that actually has it, before reassigning ownership.
        clearTravelMarker(travel);

        travel.caller = player;
        travel.ownerUuid = player.uuid();

        // Refresh exact per-connection ownership.
        ChunkStreamer.manageFastTravelUnit(travel.unit, player);

        travel.source = station;
        travel.dest = next;
        travel.passenger = null;
        travel.waitTimer = CALL_WAIT_TICKS;
        travel.dwellTimer = 0f;
        travel.state = TravelState.WAITING;
        travel.dropCandidates.clear();
        travel.dropTarget = null;
    }

    private Unit validPassenger(Player player){
        Unit passenger = PlayerUnitSystem.ownedUnit(player);

        if(passenger == null || passenger.dead() || !passenger.isValid()){
            return null;
        }

        if(passenger.isFlying()){
            player.sendMessage(
                "[scarlet]Air units cannot use Fast Travel"
            );
            return null;
        }

        return passenger;
    }

    private void handleMenu(Player player, int option){
        PendingMenu pending = pendingMenus.remove(player);
        if(pending == null || option < 0 || option >= pending.targets.size) return;

        Building build = stationBuild(pending.station);
        if(build == null) return;

        // Player may have moved away after opening the menu.
        if(!requireStationInteractionRange(player, build)){
            return;
        }

        Unit passenger = validPassenger(player);
        if(passenger == null) return;
        if(!ensureFastTravelUnit(player)) return;

        if(build.items == null || build.items.get(Items.coal) < COAL_COST){
            player.sendMessage("[scarlet]Not enough coal in the station!");
            return;
        }

        StationData destination = pending.targets.get(option);
        setStationCoal(build, build.items.get(Items.coal) - COAL_COST);
        spawnFTUnit(player, pending.station, destination);
    }

    private String getDirection(StationData from, StationData to){
        float angle = Mathf.mod(Angles.angle(from.x, from.y, to.x, to.y), 360f);
        if(angle < 22.5f || angle >= 337.5f) return "East";
        if(angle < 67.5f) return "Northeast";
        if(angle < 112.5f) return "North";
        if(angle < 157.5f) return "Northwest";
        if(angle < 202.5f) return "West";
        if(angle < 247.5f) return "Southwest";
        if(angle < 292.5f) return "South";
        return "Southeast";
    }

    // ------------------------------------------------------------------------
    // Spawn / lifecycle
    // ------------------------------------------------------------------------

    private boolean ensureFastTravelUnit(Player player){
        if(ftUnit == null){
            ftUnit = Vars.content.unit(UNIT_TYPE_NAME);
            if(ftUnit == null){
                ftUnit = Vars.content.units().find(u -> u.name.endsWith("fast-travel"));
            }
        }
        if(ftUnit == null){
            Log.err("[FastTravel] Fast travel unit type not found.");
            return false;
        }
        return true;
    }

    private void spawnFTUnit(Player caller, StationData source, StationData destination){
        if(!ensureFastTravelUnit(caller)) return;

        Unit unit = ftUnit.create(caller.team());
        Vec2 edge = randomEdgePos();

        unit.set(edge.x, edge.y);
        unit.add();

        ChunkStreamer.manageFastTravelUnit(unit, caller);

        Call.effect(
            Fx.spawnShockwave,
            source.x * Vars.tilesize,
            source.y * Vars.tilesize,
            0f,
            caller.team().color
        );

        ActiveTravel travel = new ActiveTravel();
        travel.unit = unit;
        travel.caller = caller;
        travel.ownerUuid = caller.uuid();
        travel.source = source;
        travel.dest = destination;
        travel.direction = source.next == destination ? 1 : -1;
        travel.state = TravelState.INBOUND;
        travel.setRoute(
            unit.x, unit.y,
            source.x * Vars.tilesize,
            source.y * Vars.tilesize
        );
        activeTravels.add(travel);
    }

    private Vec2 randomEdgePos(){
        float width = Vars.world.width() * Vars.tilesize;
        float height = Vars.world.height() * Vars.tilesize;
        if(Mathf.chance(0.5)){
            return Tmp.v2.set(Mathf.chance(0.5) ? 0f : width, Mathf.random(height));
        }
        return Tmp.v2.set(Mathf.random(width), Mathf.chance(0.5) ? 0f : height);
    }

    private void updateTravels(){
        if(!Vars.state.isGame() || Vars.state.isPaused()) return;

        for(int i = activeTravels.size - 1; i >= 0; i--){
            ActiveTravel travel = activeTravels.get(i);

            if(travel.unit == null || !travel.unit.isValid()){
                clearTravelMarker(travel);
                activeTravels.remove(i);
                continue;
            }

            applyStationSlow(travel);
            guardStoredPassenger(travel);

            float routeScale = stationMovementScale(travel.unit.x, travel.unit.y);
            travel.updateRoute(routeScale);

            switch(travel.state){
                case INBOUND -> updateInbound(travel);
                case WAITING -> updateWaiting(travel);
                case PICKUP -> updatePickup(travel);
                case GRABBING -> updateGrabbing(travel);
                case BOARDING -> {
                    trackCamera(travel);
                    updateBoarding(travel);
                }
                case TRAVELING -> {
                    trackCamera(travel);
                    updateTraveling(travel);
                }
                case DROP_SEEK -> {
                    trackCamera(travel);
                    updateDropSeek(travel);
                }
                case DROP_ATTEMPT -> {
                    trackCamera(travel);
                    updateDropAttempt(travel);
                }
                case PARKED -> updateParked(travel);
                case DESPAWNING -> {
                    if(travel.t >= 1f){
                        if(hasPayload(travel)){
                            travel.state = TravelState.DROP_SEEK;
                            continue;
                        }
                        travel.unit.remove();
                        activeTravels.remove(i);
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------------
    // Smooth camera (every tick, lerped)
    // ------------------------------------------------------------------------

    private void trackCamera(ActiveTravel travel){
        Player p = travel.caller;
        if(p == null || p.con == null || !p.con.isConnected()) return;
        if(travel.unit == null) return;
        // only drive camera while passenger is not controlling a unit
        if(p.unit() != null) return;

        if(!travel.camReady){
            travel.cam.set(travel.unit.x, travel.unit.y);
            travel.camReady = true;
        }

        travel.cam.lerpDelta(travel.unit.x, travel.unit.y, CAMERA_LERP);
        Call.setCameraPosition(p.con, travel.cam.x, travel.cam.y);
    }

    // ------------------------------------------------------------------------
    // States
    // ------------------------------------------------------------------------

    private void updateInbound(ActiveTravel travel){
        // Whole seconds: marker re-sends at most once per second.
        int eta = Mathf.ceil(Math.max(0f, (1f - travel.t) / travel.speed / 60f));
        updateTravelMarker(
            travel,
            "ETA: " + eta + "s",
            travel.source.x * Vars.tilesize,
            travel.source.y * Vars.tilesize + 16f
        );

        if(travel.t >= 1f){
            arriveForPickup(travel);
        }
    }

    private void arriveForPickup(ActiveTravel travel){
        clearTravelMarker(travel);
        travel.unit.set(travel.source.x * Vars.tilesize, travel.source.y * Vars.tilesize);
        travel.unit.vel.set(0f, 0f);
        travel.state = TravelState.WAITING;
        travel.waitTimer = CALL_WAIT_TICKS;
        // departure delay starts only after a successful pickup
        travel.dwellTimer = 0f;
        travel.passenger = null;
    }

    private void updateWaiting(ActiveTravel travel){
        boolean callerGone =
            travel.caller == null
                || travel.caller.con == null
                || !travel.caller.con.isConnected();

        if(callerGone){
            beginDespawn(travel);
            return;
        }

        int seconds = Mathf.ceil(travel.waitTimer / 60f);
        updateTravelMarker(
            travel,
            "Waiting... " + seconds + "s",
            travel.source.x * Vars.tilesize,
            travel.source.y * Vars.tilesize + 16f
        );

        Unit target = PlayerUnitSystem.ownedUnit(travel.caller);
        if(
            target != null
                && !target.dead()
                && target.isValid()
                && !target.isFlying()
                && target.dst(
                    travel.source.x * Vars.tilesize,
                    travel.source.y * Vars.tilesize
                ) <= CALL_RANGE * Vars.tilesize
        ){
            if(travel.unit instanceof Payloadc payload && !payload.hasPayload()){
                clearTravelMarker(travel);
                travel.passenger = target;
                travel.state = TravelState.PICKUP;
                return;
            }
        }

        travel.waitTimer -= Time.delta;
        if(travel.waitTimer <= 0f){
            beginDespawn(travel);
        }
    }

    private void updatePickup(ActiveTravel travel){
        Unit target = travel.passenger;
        boolean abort =
            travel.caller == null
                || travel.caller.con == null
                || !travel.caller.con.isConnected()
                || target == null
                || target.dead()
                || !target.isValid()
                || target.isFlying()
                || target.dst(
                    travel.source.x * Vars.tilesize,
                    travel.source.y * Vars.tilesize
                ) > ABORT_RANGE * Vars.tilesize;

        if(abort){
            travel.passenger = null;
            if(travel.waitTimer <= 0f) beginDespawn(travel);
            else travel.state = TravelState.WAITING;
            return;
        }

        float speedScale = stationMovementScale(travel.unit.x, travel.unit.y);
        float maxMove = PICKUP_SPEED * speedScale * Time.delta;

        Tmp.v1.set(target.x - travel.unit.x, target.y - travel.unit.y).limit(maxMove);
        travel.unit.move(Tmp.v1.x, Tmp.v1.y);
        travel.unit.rotation(travel.unit.angleTo(target));

        float contact = (travel.unit.hitSize + target.hitSize) / 2f + 4f;
        if(travel.unit.within(target, contact)){
            beginGrab(travel, target);
        }
    }

    private void beginGrab(ActiveTravel travel, Unit target){
        travel.passenger = target;
        travel.grabTimer = GRAB_DELAY_TICKS;
        travel.state = TravelState.GRABBING;

        if(travel.caller != null){
            travel.caller.clearUnit();
        }
        PlayerUnitSystem.beginFastTravelBoarding(travel.ownerUuid);
    }

    private void updateGrabbing(ActiveTravel travel){
        Unit target = travel.passenger;

        if(target == null || target.dead() || !target.isValid()){
            PlayerUnitSystem.cancelFastTravelBoarding(travel.ownerUuid);
            travel.passenger = null;
            if(travel.waitTimer <= 0f) beginDespawn(travel);
            else travel.state = TravelState.WAITING;
            return;
        }

        travel.unit.set(target.x, target.y);
        travel.unit.vel.set(0f, 0f);
        target.vel.set(0f, 0f);

        if(travel.caller != null && travel.caller.unit() != null){
            travel.caller.clearUnit();
        }

        travel.grabTimer -= Time.delta;
        if(travel.grabTimer <= 0f){
            finalizePickup(travel, target);
        }
    }

    private void finalizePickup(ActiveTravel travel, Unit target){
        if(!(travel.unit instanceof Payloadc payload) || payload.hasPayload()){
            PlayerUnitSystem.cancelFastTravelBoarding(travel.ownerUuid);
            travel.passenger = null;
            beginDespawn(travel);
            return;
        }

        if(travel.caller != null){
            travel.caller.clearUnit();
        }

        target.set(travel.unit.x, travel.unit.y);
        target.vel.set(0f, 0f);

        // Ghost fix: broadcast the despawn so every client deletes its copy of
        // the entity. A plain server-side remove() can leave a client-side
        // ghost (especially for the ex-local player unit), because the id is
        // reassigned below and clients never match the removal to their entity.
        Call.unitDespawn(target);
        if(target.isAdded()){
            target.remove();
        }

        payload.pickup(target);
        target.id = EntityGroup.nextId();

        PlayerUnitSystem.markFastTravelPayload(travel.ownerUuid, target, travel.unit);

        travel.passenger = null;
        travel.camReady = false;

        // start camera on carrier immediately
        if(travel.caller != null && travel.caller.con != null && travel.caller.con.isConnected()){
            travel.cam.set(travel.unit.x, travel.unit.y);
            travel.camReady = true;
            Call.setCameraPosition(travel.caller.con, travel.unit.x, travel.unit.y);
        }

        // 10s departure delay starts only once a player has been picked up
        travel.dwellTimer = MIN_DWELL_TICKS;
        travel.state = TravelState.BOARDING;
    }

    private void updateBoarding(ActiveTravel travel){
        travel.dwellTimer = Math.max(0f, travel.dwellTimer - Time.delta);

        updateTravelMarker(
            travel,
            "Departing in " + Mathf.ceil(travel.dwellTimer / 60f) + "s",
            travel.unit.x,
            travel.unit.y + 16f
        );

        if(travel.dwellTimer <= 0f){
            clearTravelMarker(travel);
            beginStationTravel(travel);
        }
    }

    private void beginStationTravel(ActiveTravel travel){
        if(travel.dest == null){
            beginDespawn(travel);
            return;
        }
        travel.state = TravelState.TRAVELING;
        travel.setRoute(
            travel.unit.x, travel.unit.y,
            travel.dest.x * Vars.tilesize,
            travel.dest.y * Vars.tilesize
        );
    }

    private void updateTraveling(ActiveTravel travel){
        if(travel.t < 1f) return;

        // stop at destination station — do NOT dump here
        travel.unit.set(travel.dest.x * Vars.tilesize, travel.dest.y * Vars.tilesize);
        travel.unit.vel.set(0f, 0f);
        travel.dropCandidates.clear();
        travel.dropTarget = null;
        travel.state = TravelState.DROP_SEEK;
    }

    // ------------------------------------------------------------------------
    // Physical drop: fly to a tile, dump under carrier, retry if blocked
    // ------------------------------------------------------------------------

    private void updateDropSeek(ActiveTravel travel){
        if(!hasPayload(travel)){
            parkAfterDrop(travel);
            return;
        }

        Payloadc payload = (Payloadc)travel.unit;
        UnitPayload unitPayload = (UnitPayload)payload.payloads().first();

        if(travel.dropTarget == null){
            if(travel.dropCandidates.isEmpty()){
                refillDropCandidates(travel, travel.dest, unitPayload.unit);
            }
            if(travel.dropCandidates.isEmpty()){
                return; // rebuild next tick
            }

            Point2 point = travel.dropCandidates.pop();
            travel.dropTarget = new Vec2(point.x * Vars.tilesize, point.y * Vars.tilesize);
            travel.dropFrom.set(travel.unit.x, travel.unit.y);
            travel.dropT = 0f;
        }

        float dist = Math.max(travel.dropFrom.dst(travel.dropTarget), 1f);
        float speedScale = stationMovementScale(travel.unit.x, travel.unit.y);
        travel.dropT = Math.min(
            travel.dropT + (DROP_FLY_SPEED * speedScale * Time.delta) / dist,
            1f
        );

        float x = Mathf.lerp(travel.dropFrom.x, travel.dropTarget.x, travel.dropT);
        float y = Mathf.lerp(travel.dropFrom.y, travel.dropTarget.y, travel.dropT);

        travel.unit.rotation(travel.unit.angleTo(x, y));
        travel.unit.set(x, y);
        travel.unit.vel.set(0f, 0f);

        if(travel.dropT >= 1f){
            travel.state = TravelState.DROP_ATTEMPT;
        }
    }

    private void updateDropAttempt(ActiveTravel travel){
        if(!hasPayload(travel)){
            parkAfterDrop(travel);
            return;
        }

        Payloadc payload = (Payloadc)travel.unit;
        UnitPayload unitPayload = (UnitPayload)payload.payloads().first();

        // dump directly under the carrier
        unitPayload.set(travel.unit.x, travel.unit.y, travel.unit.rotation);

        if(unitPayload.dump()){
            payload.payloads().remove(0);
            Unit dumped = unitPayload.unit;

            PlayerUnitSystem.finishFastTravelPayload(dumped);

            if(!dumped.isAdded()){
                dumped.add();
            }
            Units.notifyUnitSpawn(dumped);

            Call.effect(
                Fx.spawnShockwave,
                dumped.x, dumped.y, 0f,
                travel.unit.team.color
            );

            Player owner = playerByUuid(travel.ownerUuid);
            if(owner != null){
                forceControlAndSnap(owner, dumped);
            }

            travel.dropTarget = null;
            travel.dropCandidates.clear();
            travel.camReady = false;
            parkAfterDrop(travel);
            return;
        }

        // blocked — fly to a different tile
        travel.dropTarget = null;
        travel.state = TravelState.DROP_SEEK;
    }

    private void forceControlAndSnap(Player player, Unit unit){
        if(player.con == null || !player.con.isConnected() || !unit.isValid() || unit.dead()) return;

        player.unit(unit);
        Call.setCameraPosition(player.con, unit.x, unit.y);

        Time.run(2f, () -> {
            if(player.con != null && player.con.isConnected() && unit.isValid() && !unit.dead()){
                player.unit(unit);
                Call.setCameraPosition(player.con, unit.x, unit.y);
            }
        });

        Time.run(6f, () -> {
            if(player.con != null && player.con.isConnected() && unit.isValid() && !unit.dead()){
                player.unit(unit);
                Call.setCameraPosition(player.con, unit.x, unit.y);
            }
        });
    }

    private void refillDropCandidates(ActiveTravel travel, StationData station, Unit passenger){
        travel.dropCandidates.clear();

        for(int dx = -DROP_RADIUS_TILES; dx <= DROP_RADIUS_TILES; dx++){
            for(int dy = -DROP_RADIUS_TILES; dy <= DROP_RADIUS_TILES; dy++){
                if(dx * dx + dy * dy > DROP_RADIUS_TILES * DROP_RADIUS_TILES) continue;
                // skip station footprint
                if(Math.abs(dx) <= 1 && Math.abs(dy) <= 1) continue;

                Tile tile = Vars.world.tile(station.x + dx, station.y + dy);
                if(tile == null || tile.solid()) continue;
                if(!passenger.canPass(tile.x, tile.y)) continue;

                travel.dropCandidates.add(new Point2(tile.x, tile.y));
            }
        }

        travel.dropCandidates.shuffle();
    }

    // ------------------------------------------------------------------------
    // Park / despawn
    // ------------------------------------------------------------------------

    private void parkAfterDrop(ActiveTravel travel){
        StationData arrived = travel.dest;
        if(arrived == null){
            beginDespawn(travel);
            return;
        }

        // stay at the drop position — do not teleport back to station center
        travel.unit.vel.set(0f, 0f);

        travel.source = arrived;
        travel.dest = null;
        travel.passenger = null;
        travel.dropTarget = null;
        travel.dropCandidates.clear();
        travel.camReady = false;

        travel.state = TravelState.PARKED;
        travel.waitTimer = REUSE_WINDOW_TICKS;
        travel.dwellTimer = 0f;
    }

    private void updateParked(ActiveTravel travel){
        travel.waitTimer -= Time.delta;

        updateTravelMarker(
            travel,
            "Reuse: " + REUSE_COAL_COST + " Coal  |  "
                + Mathf.ceil(travel.waitTimer / 60f) + "s",
            travel.source.x * Vars.tilesize,
            travel.source.y * Vars.tilesize + 16f
        );

        if(travel.waitTimer <= 0f){
            beginDespawn(travel);
        }
    }

    private void beginDespawn(ActiveTravel travel){
        if(hasPayload(travel)){
            clearTravelMarker(travel);
            travel.state = TravelState.DROP_SEEK;
            return;
        }

        clearTravelMarker(travel);
        travel.passenger = null;
        travel.camReady = false;
        travel.state = TravelState.DESPAWNING;

        Vec2 edge = randomEdgePos();
        travel.setRoute(travel.unit.x, travel.unit.y, edge.x, edge.y);
    }

    // ------------------------------------------------------------------------
    // Desync / slow helpers
    // ------------------------------------------------------------------------

    private boolean hasPayload(ActiveTravel travel){
        return travel.unit instanceof Payloadc payload && payload.hasPayload();
    }

    private void guardStoredPassenger(ActiveTravel travel){
        if(!(travel.unit instanceof Payloadc payload)) return;
        if(payload.payloads().isEmpty()) return;

        Payload stored = payload.payloads().first();
        if(!(stored instanceof UnitPayload unitPayload)) return;

        PlayerUnitSystem.markFastTravelPayload(
            travel.ownerUuid,
            unitPayload.unit,
            travel.unit
        );
    }

    private void applyStationSlow(ActiveTravel travel){
        float distance = nearestStationDistance(travel.unit.x, travel.unit.y);
        if(distance <= STATION_SLOW_RADIUS_TILES * Vars.tilesize){
            travel.unit.apply(StatusEffects.slow, 5f);
        }
    }

    /** Uniform low speed inside the 10-tile station radius; full speed outside. */
    private float stationMovementScale(float x, float y){
        float distanceTiles = nearestStationDistance(x, y) / Vars.tilesize;
        if(distanceTiles >= STATION_SLOW_RADIUS_TILES) return 1f;

        float progress = Mathf.curve(
            distanceTiles,
            STATION_VERY_SLOW_RADIUS_TILES,
            STATION_SLOW_RADIUS_TILES
        );
        return Mathf.lerp(MIN_STATION_SPEED_SCALE, 1f, progress);
    }

    private float nearestStationDistance(float x, float y){
        float best = Float.MAX_VALUE;
        for(StationData station : stations){
            best = Math.min(
                best,
                Mathf.dst(x, y, station.x * Vars.tilesize, station.y * Vars.tilesize)
            );
        }
        return best;
    }

    private Player playerByUuid(String uuid){
        if(uuid == null) return null;
        return Groups.player.find(p -> uuid.equals(p.uuid()));
    }

    // ------------------------------------------------------------------------
    // Data
    // ------------------------------------------------------------------------

    static class PendingMenu{
        StationData station;
        final Seq<StationData> targets = new Seq<>(2);
    }

    static class StationData{
        final int x, y, route, id;
        int markerId;
        StationData next, prev;

        StationData(int x, int y, int route, int id){
            this.x = x;
            this.y = y;
            this.route = route;
            this.id = id;
        }
    }

    enum TravelState{
        INBOUND,
        WAITING,
        PICKUP,
        GRABBING,
        BOARDING,
        TRAVELING,
        /** Physically flying from station toward a candidate drop tile. */
        DROP_SEEK,
        /** Arrived over a tile; try dump under the carrier once. */
        DROP_ATTEMPT,
        PARKED,
        DESPAWNING
    }

    static class ActiveTravel{
        Unit unit;
        Player caller;
        Unit passenger;
        String ownerUuid;

        /** Unique id for this travel's status marker on the caller's client. */
        final int travelMarkerId = nextTravelMarkerId++;
        /** Last text sent; "" means no marker currently displayed. */
        String lastMarkerText = "";

        StationData source, dest;
        /** +1 = next, -1 = prev */
        int direction;

        TravelState state;

        final Vec2 startPos = new Vec2();
        final Vec2 control = new Vec2();
        final Vec2 targetPos = new Vec2();

        final Seq<Point2> dropCandidates = new Seq<>();
        Vec2 dropTarget;
        final Vec2 dropFrom = new Vec2();
        float dropT;

        final Vec2 cam = new Vec2();
        boolean camReady;

        float t;
        float speed = 0.01f;
        float waitTimer;
        float dwellTimer;
        float grabTimer;

        void setRoute(float sx, float sy, float ex, float ey){
            startPos.set(sx, sy);
            targetPos.set(ex, ey);
            t = 0f;

            float distance = startPos.dst(targetPos);
            float angle = startPos.angleTo(targetPos);
            float offset = distance * Mathf.random(0.1f, 0.25f) * (Mathf.chance(0.5) ? 1f : -1f);

            control.set(startPos).lerp(targetPos, 0.5f).add(Tmp.v1.trns(angle + 90f, offset));

            float totalDistance = distance + Math.abs(offset);
            speed = 1f / Math.max((totalDistance / 280f) * 60f, 1f);
        }

        void updateRoute(float movementScale){
            if(
                state != TravelState.INBOUND
                    && state != TravelState.TRAVELING
                    && state != TravelState.DESPAWNING
            ){
                return;
            }

            t = Math.min(t + speed * movementScale * Time.delta, 1f);
            float inverse = 1f - t;

            float px =
                inverse * inverse * startPos.x
                    + 2f * inverse * t * control.x
                    + t * t * targetPos.x;
            float py =
                inverse * inverse * startPos.y
                    + 2f * inverse * t * control.y
                    + t * t * targetPos.y;

            unit.rotation(unit.angleTo(px, py));
            unit.set(px, py);

            if(t >= 1f){
                unit.set(targetPos);
            }
        }
    }
}