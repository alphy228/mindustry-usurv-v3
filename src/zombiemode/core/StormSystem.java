package zombiemode.core;

import java.util.Random;

import arc.*;
import arc.graphics.*;
import arc.math.*;
import arc.math.geom.*;
import arc.struct.*;
import arc.util.*;

import mindustry.content.*;
import mindustry.game.*;
import mindustry.game.EventType.*;
import mindustry.game.MapObjectives.*;
import mindustry.gen.*;
import mindustry.graphics.*;
import mindustry.type.*;
import mindustry.world.*;
import mindustry.logic.*;
import mindustry.entities.Units;
import mindustry.core.GameState.State;

import zombiemode.ai.CruxAIController;


import static mindustry.Vars.*;

public class StormSystem{

    // == admin overrides ==
    public boolean paused = false;
    public float lockedRadius = -1f;
    public boolean respawnOverride = false;

    // == timing (seconds) ==
    public float appearAtSeconds = 10 * 60f;
    public float minSizeAtSeconds = 60 * 60f;
    public float respawnCutoffSeconds = 55 * 60f;
    public float endlessDelaySeconds = 10 * 60f;
    public float waveIntervalSeconds = 30f;
    public float allDeadEndSeconds = 60f;

    // == geometry (tiles) ==
    public int minRadiusTiles = 35;
    /**
     * Center jitter, expressed for the reference map size ({@link #referenceMapTiles}).
     * The value actually used is {@link #centerRange()}, which rescales this to the
     * loaded map so the storm center always lands within the same relative band
     * (+-25% of the map edge) regardless of map size.
     */
    public int centerRangeTiles = 500;
    /** Map edge length the tile-based tuning above was balanced against. */
    public static final float referenceMapTiles = 2000f;
    public int solidSampleSize = 100;
    public int solidSampleStep = 2;
    public float maxSolidFraction = 0.3f;
    public int centerTries = 400;

    // == damage ==
    public float baseDamageFraction = 0.01f;
    public float damageGrowth = 1.1f;

    // == endless ==
    public int tierFiveWave = 30;
    public float waveSpawnMarginTiles = 4f;

    // == [SOUND] storm ambience / hit ==
    public float stormSoundRangeTiles = 20f;
    public float stormSoundMaxVol     = 0.4f;
    public float stormSoundPitch      = 0.8f;

    // == empty-server pause ==
    public float pauseCutoffSeconds = 50 * 60f;      
    public float pausedGameOverSeconds = 10 * 60f;  

    boolean pausedByEmpty = false;
    @Nullable Long pausedSince = null;

    static final int stormMarkerId = new Random().nextInt(80000);
    static final int centerMarkerId = stormMarkerId + 1;
    boolean markerCreated;
    final Interval timer = new Interval(4);       // [SOUND] was 3 → 4 (added slot 3)
    public Color stormColor = Color.valueOf("ff5b5b");

    public static @Nullable StormSystem instance;

    final PlayerUnitSystem units;
    final Crux crux;

    public final UnitType[][] tiers = {
        {UnitTypes.dagger, UnitTypes.crawler, UnitTypes.flare},
        {UnitTypes.mace, UnitTypes.atrax, UnitTypes.horizon},
        {UnitTypes.fortress, UnitTypes.spiroct, UnitTypes.zenith},
        {UnitTypes.scepter, UnitTypes.arkyid, UnitTypes.antumbra},
        {UnitTypes.reign, UnitTypes.toxopid, UnitTypes.eclipse}
    };

    public float elapsed;
    public boolean placed;
    public final Vec2 center = new Vec2();
    public float startRadius, radius;
    public float minReachedAt = -1f;

    public boolean endless;
    public int wave;
    public float waveTimer;

    @Nullable Long allDeadSince;

    final IntFloatMap exposure = new IntFloatMap();
    final ObjectSet<String> cruxControllers = new ObjectSet<>();
    final Vec2 tmp = new Vec2();

    public StormSystem(PlayerUnitSystem units, Crux crux){
        this.units = units;
        this.crux = crux;
    }

    public void start(){
        instance = this;

        Events.on(WorldLoadEvent.class, e -> reset());

        Events.on(UnitDestroyEvent.class, e -> {
            if(e.unit != null) exposure.remove(e.unit.id, 0f);
        });

        Events.run(Trigger.update, () -> {
            if(!state.isGame() || state.gameOver) return;

            updateEmptyPause();

            if(state.isPaused() || !placed) return;

            float delta = Time.delta / 60f;
            if(!paused) elapsed += delta;


            updateRadius();
            if(timer.get(1, 6f)){
                updateStormMarker();
            }

            if(timer.get(2, 60f * 5f) && active()){
                createStormMarker();
                createCenterMarker();
            }

            if(active()){
                if(timer.get(0, 60f)) damageTick();

                // [SOUND] ambient storm-line proximity sound (~every 25 ticks ≈ 0.4 s)
                if(timer.get(3, 25f)) playStormAmbience();

                checkAllDead();
                updateEndless(delta);
            }
        });
    }

    // == static API ==

    public static boolean respawnAllowed(){
        if(instance == null || !instance.placed) return true;
        if(instance.respawnOverride) return true;
        return instance.elapsed < instance.respawnCutoffSeconds;
    }

    public static boolean freeCruxControl(Player p){
        return instance != null
            && p != null
            && instance.endless
            && instance.cruxControllers.contains(p.uuid());
    }

    public static boolean inStorm(float x, float y){
        return instance != null && instance.active() && instance.inStormRaw(x, y);
    }

    public static String hudStatus(){
        StormSystem s = instance;
        if(s == null || !s.placed) return "";

        if(s.endless){
            return "[scarlet]\uE861 Endless[] - Wave [accent]" + s.wave;
        }
        if(s.elapsed < s.appearAtSeconds){
            return "[accent]Storm starting in [white]"
                + fmt(s.appearAtSeconds - s.elapsed);
        }
        if(!s.atMinSize()){
            return "[accent]Storm reaching minimal size in [white]"
                + fmt(s.minSizeAtSeconds - s.elapsed);
        }
        return "[scarlet]Storm at minimal size";
    }

    public static String fmt(float seconds){
        int total = Math.max(0, (int)seconds);
        return (total / 60) + ":" + Strings.format("@@", total % 60 / 10, total % 60 % 10);
    }

    // == center placement ==

    /**
     * {@link #centerRangeTiles} rescaled to the loaded map.
     *
     * The jitter is a fraction of the map edge, not an absolute tile count: at the
     * 2000x2000 reference this returns 500 (center stays in the middle 50% of the map),
     * at 1200x1200 it returns 300, which keeps the same relative placement instead of
     * letting the center land 100 tiles from the edge.
     *
     * Uses the shorter edge so the jitter box stays square and in-bounds on
     * non-square maps.
     */
    public int centerRange(){
        int shortEdge = Math.min(world.width(), world.height());
        if(shortEdge <= 0) return centerRangeTiles;

        int scaled = Math.round(centerRangeTiles * (shortEdge / referenceMapTiles));

        //never exceed half the map, and always allow at least a little jitter
        return Mathf.clamp(scaled, 0, Math.max(0, shortEdge / 2 - 1));
    }

    void pickCenter(){
        int cx = world.width() / 2, cy = world.height() / 2;
        int range = centerRange();
        int bestX = cx, bestY = cy;
        float bestFrac = Float.MAX_VALUE;

        for(int i = 0; i < centerTries; i++){
            int tx = cx + Mathf.random(-range, range);
            int ty = cy + Mathf.random(-range, range);

            float frac = solidFraction(tx, ty);

            if(frac < bestFrac){
                bestFrac = frac;
                bestX = tx;
                bestY = ty;
            }

            if(frac < maxSolidFraction) break;
        }

        center.set(bestX * tilesize, bestY * tilesize);

        float w = world.unitWidth(), h = world.unitHeight();
        startRadius = Math.max(
            Math.max(center.dst(0, 0), center.dst(w, 0)),
            Math.max(center.dst(0, h), center.dst(w, h))
        );
        radius = startRadius;
        placed = true;

        Log.info("Storm center: @, @ (solid @%, jitter +-@ tiles on @x@)",
            bestX, bestY, (int)(bestFrac * 100), range, world.width(), world.height());
    }

    float solidFraction(int cx, int cy){
        int half = solidSampleSize / 2, solid = 0, total = 0;

        for(int x = cx - half; x < cx + half; x += solidSampleStep){
            for(int y = cy - half; y < cy + half; y += solidSampleStep){
                total++;
                Tile t = world.tile(x, y);
                if(t == null || t.solid()) solid++;
            }
        }
        return solid / (float)total;
    }

    // == storm shrink / damage ==

    public boolean active(){
        return placed && elapsed >= appearAtSeconds;
    }

    boolean atMinSize(){
        return minReachedAt >= 0f;
    }

    boolean inStormRaw(float x, float y){
        return !center.within(x, y, radius);
    }

    public void reset(){
        elapsed = 0f;
        placed = false;
        endless = false;
        wave = 0;
        waveTimer = 0f;
        minReachedAt = -1f;
        allDeadSince = null;
        lockedRadius = -1f;
        paused = false;
        respawnOverride = false;
        exposure.clear();
        cruxControllers.clear();
        markerCreated = false;
        Call.removeMarker(stormMarkerId);
        Call.removeMarker(centerMarkerId);
        pickCenter();
        if(pausedByEmpty){
            state.set(State.playing);
        }
        pausedByEmpty = false;
        pausedSince = null;
        pickCenter();
    }

    public void updateRadius(){
        if(lockedRadius >= 0f){
            radius = lockedRadius;
            return;
        }

        float minR = minRadiusTiles * tilesize;
        if(elapsed <= appearAtSeconds){
            radius = startRadius;
            return;
        }

        float f = Mathf.clamp(
            (elapsed - appearAtSeconds) / (minSizeAtSeconds - appearAtSeconds)
        );
        radius = Mathf.lerp(startRadius, minR, f);

        if(f >= 1f && minReachedAt < 0f){
            minReachedAt = elapsed;
            Call.sendMessage("[scarlet]The storm has reached its minimal size.");
        }
    }

    void damageTick(){
        for(Unit u : Groups.unit){
            if(u == null || !u.isValid() || u.dead()) continue;

            if(u.team == Team.crux){
                exposure.remove(u.id, 0f);
                continue;
            }

            if(inStormRaw(u.x, u.y)){
                float frac = exposure.get(u.id, baseDamageFraction);
                u.damagePierce(u.maxHealth * frac);
                exposure.put(u.id, frac * damageGrowth);

                // [SOUND] hit sounds – only for player-controlled units
                playHitSounds(u.getPlayer());
            }else{
                exposure.remove(u.id, 0f);
            }
        }
        damagePayloadUnits();
    }

    // [PAYLOAD] units stored in payload blocks/carriers take storm damage at the holder's position
    void damagePayloadUnits(){
        PlayerUnitSystem.eachPayloadUnit((uuid, u, holder) -> {
            if(u.team == Team.crux){
                exposure.remove(u.id, 0f);
                return;
            }

            if(!inStormRaw(holder.x(), holder.y())){
                exposure.remove(u.id, 0f);
                return;
            }

            float frac = exposure.get(u.id, baseDamageFraction);
            u.damagePierce(u.maxHealth * frac);
            exposure.put(u.id, frac * damageGrowth);

            // u.getPlayer() is null here — the player never controls a stored unit
            playHitSounds(PlayerUnitSystem.playerOf(uuid));

            // off-world units can't die through kill()/destroy(), so do it manually
            if(u.health <= 0f){
                exposure.remove(u.id, 0f);
                PlayerUnitSystem.killStoredUnit(uuid, u);
            }
        });
    }

    // [SOUND] hit sounds for the owning player
    void playHitSounds(@Nullable Player owner){
        if(owner == null || owner.con == null || !owner.con.isConnected()) return;

        Call.sound(owner.con, Sounds.shootArc, 1f, 0.5f, 0f);

        // delayed chargeLancer 1 s later
        Time.run(60f, () -> {
            if(owner.con != null && owner.con.isConnected()){
                Call.sound(owner.con, Sounds.chargeLancer, 0.2f, 0.5f, 0f);
            }
        });
    }

    // == [SOUND] ambient storm-line proximity ==

    void playStormAmbience(){
        float maxDist = stormSoundRangeTiles * tilesize;

        for(Player p : Groups.player){
            if(p.con == null || !p.con.isConnected()) continue;

            // [PAYLOAD] effectivePosition also resolves players stored in payload blocks
            Vec2 pos = PlayerUnitSystem.effectivePosition(p, tmp);
            if(pos == null) continue;

            float distToLine = Math.abs(center.dst(pos.x, pos.y) - radius);
            if(distToLine >= maxDist) continue;

            // t goes 0 → 1 as the player approaches the line
            float t = 1f - distToLine / maxDist;

            // quadratic ramp: quiet far away, dramatically louder near the line
            float vol = stormSoundMaxVol * t * t;

            Call.sound(p.con, Sounds.acceleratorCharge, vol, stormSoundPitch, 0f);
        }
    }

    // == game over ==

    void checkAllDead(){
        int online = 0;
        boolean anyAliveSurvivor = false;

        for(Player p : Groups.player){
            if(p.con == null || !p.con.isConnected()) continue;
            online++;

            if(cruxControllers.contains(p.uuid())) continue;
            if(p.team() == Team.crux) continue;

            Unit u = PlayerUnitSystem.ownedUnit(p);

            /*
            * Do not check isValid(): living units inside payloads are
            * off-world but still count as alive.
            */
            if(
                u != null
                    && !u.dead()
                    && u.team != Team.crux
            ){
                anyAliveSurvivor = true;
                break;
            }
        }

        // Empty-server handling is managed by updateEmptyPause().
        if(online == 0){
            allDeadSince = null;
            return;
        }

        if(anyAliveSurvivor){
            allDeadSince = null;
            return;
        }

        if(endless || !respawnAllowed()){
            allDeadSince = null;
            endGame();
            return;
        }


        long now = Time.millis();

        if(allDeadSince == null){
            allDeadSince = now;
        }else if(
            now - allDeadSince
                >= (long)(allDeadEndSeconds * 1000f)
        ){
            endGame();
        }
    }

    void endGame(){
        if(state.gameOver) return;
        Call.sendMessage("[scarlet]The storm has claimed everyone. Game over.");
        Events.fire(new GameOverEvent(Team.crux));
    }

    // == endless ==

    void updateEndless(float delta){
        if(!endless && atMinSize()){
            boolean waited = elapsed - minReachedAt >= endlessDelaySeconds;
            if(waited || allLivingSameTeam()){
                startEndless();
            }
        }

        if(!endless) return;

        convertDeadPlayers();

        waveTimer += delta;
        if(waveTimer >= waveIntervalSeconds){
            waveTimer = 0f;
            wave++;
            spawnWave();
        }
    }

    boolean allLivingSameTeam(){
        Team team = null;

        for(Player p : Groups.player){
            if(p.con == null || !p.con.isConnected()) continue;

            Unit u = PlayerUnitSystem.ownedUnit(p);
            if(u == null || u.dead()) continue;

            if(team == null){
                team = u.team;
            }else if(team != u.team){
                return false;
            }
        }
        return team != null;
    }

    public void startEndless(){
        endless = true;
        wave = 1;
        waveTimer = 0f;

        Call.announce("[scarlet]\uE861 ENDLESS \uE861[]\n[lightgray]Infinite waves :)");
        spawnWave();
    }

    void convertDeadPlayers(){
        for(Player p : Groups.player){
            if(p.con == null || !p.con.isConnected()) continue;

            String uuid = p.uuid();
            Unit u = PlayerUnitSystem.ownedUnit(p);
            boolean dead = u == null || u.dead();

            if(dead && !cruxControllers.contains(uuid)){
                cruxControllers.add(uuid);
                p.clearUnit();
                p.team(Team.crux);
                p.sendMessage("[scarlet]You have been converted to [red]crux[].");
            }else if(cruxControllers.contains(uuid) && p.team() != Team.crux){
                p.team(Team.crux);
            }
        }
    }

    void spawnWave(){ spawnWave(-1); }

    public void spawnWave(int forcedCount){
        emitWaveNoise();

        int players = Math.max(1, Groups.player.size());
        int maxCount = Math.max(1, Mathf.ceil(players * 5 + wave * 0.5f));
        int count = forcedCount > 0 ? forcedCount : Mathf.random(1, maxCount);
        int spawned = 0;

        for(int i = 0; i < count; i++){
            UnitType type = pickType(rollTier(wave));
            Vec2 pos = findWaveSpawn(type);
            if(pos == null) continue;

            Unit u = type.spawn(Team.crux, pos.x, pos.y);
            u.rotation = pos.angleTo(center.x, center.y);
            CruxAIController.assignAI(u);   
            Units.notifyUnitSpawn(u);       
            spawned++;
        }

        Call.sendMessage("[scarlet]Wave " + wave);
    }

    int rollTier(int wave){
        float chance = Mathf.clamp(wave / (tierFiveWave * 1.9f), 0f, 0.92f);
        int tier = 0;

        while(tier < tiers.length - 1 && Mathf.chance(chance)){
            tier++;
        }
        return tier;
    }

    UnitType pickType(int tier){
        UnitType[] pool = tiers[Mathf.clamp(tier, 0, tiers.length - 1)];
        return pool[Mathf.random(pool.length - 1)];
    }

    @Nullable Vec2 findWaveSpawn(UnitType type){
        for(int attempt = 0; attempt < 20; attempt++){
            float angle = Mathf.random(360f);
            float r = Math.max(
                0f,
                radius - waveSpawnMarginTiles * tilesize - type.hitSize / 2f
            );

            float wx = center.x + Angles.trnsx(angle, r);
            float wy = center.y + Angles.trnsy(angle, r);

            if(type.flying) return tmp.set(wx, wy);

            Tile t = world.tileWorld(wx, wy);
            if(
                t != null
                    && !t.solid()
                    && (t.floor() == null || !t.floor().isLiquid)
            ){
                return tmp.set(t.worldx(), t.worldy());
            }
        }
        return null;
    }

    // == markers ==


    void createCenterMarker(){
        TextMarker text = new TextMarker(
            "[scarlet]\uE861 Storm center[]",
            center.x,
            center.y
        );

        text.fontSize = 8f;
        text.world = false;
        text.minimap = true;

        Call.createMarker(centerMarkerId, text);
    }

    void createStormMarker(){
        ShapeMarker shape = new ShapeMarker(center.x, center.y, radius, 0f);

        shape.sides = 96;
        shape.stroke = 12f;
        shape.fill = false;
        shape.outline = false;
        shape.color = stormColor;
        shape.world = true;
        shape.minimap = true;

        shape.control(LMarkerControl.drawLayer, Layer.effect, Double.NaN, Double.NaN);

        Call.createMarker(stormMarkerId, shape);
        markerCreated = true;
    }

    void updateStormMarker(){
        if(!active()) return;

        if(!markerCreated){
            createStormMarker();
            createCenterMarker();
            return;
        }

        Call.updateMarker(
            stormMarkerId,
            LMarkerControl.radius,
            radius,
            Double.NaN,
            Double.NaN
        );

        Call.updateMarker(
            stormMarkerId,
            LMarkerControl.pos,
            center.x / tilesize,
            center.y / tilesize,
            Double.NaN
        );
    }

    void updateEmptyPause(){
        int online = 0;
        for(Player p : Groups.player){
            if(p.con != null && p.con.isConnected()) online++;
        }

        boolean shouldPause = online == 0 && elapsed < pauseCutoffSeconds;

        if(shouldPause){
            if(!pausedByEmpty){
                pausedByEmpty = true;
                pausedSince = Time.millis();
                state.set(State.paused);
                Log.info("Game paused");
            }else if(pausedSince != null
                && Time.millis() - pausedSince >= (long)(pausedGameOverSeconds * 1000)){

                // paused too long -> unpause and end the game
                pausedByEmpty = false;
                pausedSince = null;
                state.set(State.playing);

                Log.info("Restarting.");
                endGame();
            }
        }else if(pausedByEmpty){
            pausedByEmpty = false;
            pausedSince = null;
            state.set(State.playing);
            Log.info("Game unpaused");
        }
    }

    // ==========================================
    // == SERVER COMMANDS (static registration) ==
    // ==========================================

    public static void registerServerCommands(CommandHandler handler){

        handler.register("storm-status", "Print full storm state.", args -> {
            StormSystem s = instance;
            if(s == null){ Log.err("Storm not initialized."); return; }

            Log.info("placed: @ | active: @ | endless: @ | paused: @", s.placed, s.active(), s.endless, s.paused);
            Log.info("elapsed: @s (@)", (int)s.elapsed, fmt(s.elapsed));
            Log.info("center: @, @ (tiles)", (int)(s.center.x / tilesize), (int)(s.center.y / tilesize));
            Log.info("radius: @ tiles (start @, min @, locked: @)",
                (int)(s.radius / tilesize), (int)(s.startRadius / tilesize), s.minRadiusTiles,
                s.lockedRadius >= 0 ? (int)(s.lockedRadius / tilesize) : "no");
            Log.info("centerRange: @ tiles (scaled from @ at the @-tile reference)",
                s.centerRange(), s.centerRangeTiles, (int)referenceMapTiles);
            Log.info("minReachedAt: @ | wave: @ | waveTimer: @/@",
                s.minReachedAt, s.wave, (int)s.waveTimer, (int)s.waveIntervalSeconds);
            Log.info("respawnOverride: @ | respawnAllowed: @", s.respawnOverride, respawnAllowed());
            Log.info("damage: base @%, growth x@", s.baseDamageFraction * 100f, s.damageGrowth);
        });

        handler.register("storm-time", "<minutes>", "Set the storm clock (minutes, decimals ok).", args -> {
            StormSystem s = instance;
            if(s == null){ Log.err("Storm not initialized."); return; }

            float mins = Strings.parseFloat(args[0], -1f);
            if(mins < 0){ Log.err("Invalid number: @", args[0]); return; }
            s.elapsed = mins * 60f;
            if(s.elapsed < s.minSizeAtSeconds) s.minReachedAt = -1f;
            Log.info("Storm clock set to @.", fmt(s.elapsed));
        });

        handler.register("storm-skip", "<appear/min/endless>", "Jump the storm to a phase.", args -> {
            StormSystem s = instance;
            if(s == null){ Log.err("Storm not initialized."); return; }

            switch(args[0].toLowerCase()){
                case "appear" -> {
                    s.elapsed = s.appearAtSeconds;
                    Log.info("Storm is now appearing.");
                }
                case "min" -> {
                    s.elapsed = s.minSizeAtSeconds;
                    Log.info("Storm jumped to minimal size.");
                }
                case "endless" -> {
                    s.elapsed = Math.max(s.elapsed, s.minSizeAtSeconds);
                    s.updateRadius();
                    if(!s.endless) s.startEndless();
                    Log.info("Endless mode forced on.");
                }
                default -> Log.err("Usage: storm-skip <appear/min/endless>");
            }
        });

        handler.register("storm-pause", "<on/off>", "Freeze/unfreeze the storm clock.", args -> {
            StormSystem s = instance;
            if(s == null){ Log.err("Storm not initialized."); return; }
            s.paused = args[0].equalsIgnoreCase("on");
            Log.info("Storm clock @.", s.paused ? "PAUSED" : "running");
        });

        handler.register("storm-center", "<x> <y>", "Move the storm center (tile coords).", args -> {
            StormSystem s = instance;
            if(s == null){ Log.err("Storm not initialized."); return; }

            int tx = Strings.parseInt(args[0], -1), ty = Strings.parseInt(args[1], -1);
            if(tx < 0 || ty < 0 || tx >= world.width() || ty >= world.height()){
                Log.err("Out of bounds (map is @x@).", world.width(), world.height());
                return;
            }
            s.center.set(tx * tilesize, ty * tilesize);

            float w = world.unitWidth(), h = world.unitHeight();
            s.startRadius = Math.max(
                Math.max(s.center.dst(0, 0), s.center.dst(w, 0)),
                Math.max(s.center.dst(0, h), s.center.dst(w, h))
            );

            Call.updateMarker(centerMarkerId, LMarkerControl.pos,
            s.center.x / tilesize, s.center.y / tilesize, Double.NaN);
            s.placed = true;
            Log.info("Storm center moved to @, @.", tx, ty);
        });

        handler.register("storm-radius", "<tiles/auto>", "Lock radius in tiles, or 'auto' to resume shrinking.", args -> {
            StormSystem s = instance;
            if(s == null){ Log.err("Storm not initialized."); return; }

            if(args[0].equalsIgnoreCase("auto")){
                s.lockedRadius = -1f;
                Log.info("Storm radius unlocked.");
                return;
            }
            float r = Strings.parseFloat(args[0], -1f);
            if(r <= 0){ Log.err("Invalid radius: @", args[0]); return; }
            s.lockedRadius = r * tilesize;
            Log.info("Storm radius locked at @ tiles.", (int)r);
        });

        handler.register("storm-damage", "<baseFraction> <growth>", "Set damage, e.g. 'storm-damage 0.01 1.1'.", args -> {
            StormSystem s = instance;
            if(s == null){ Log.err("Storm not initialized."); return; }

            float base = Strings.parseFloat(args[0], -1f);
            float growth = Strings.parseFloat(args[1], -1f);
            if(base <= 0 || growth <= 0){ Log.err("Both values must be positive."); return; }
            s.baseDamageFraction = base;
            s.damageGrowth = growth;
            Log.info("Damage: @% base, x@ growth.", base * 100f, growth);
        });

        handler.register("storm-wave", "[count]", "Force an endless wave (optional fixed unit count).", args -> {
            StormSystem s = instance;
            if(s == null){ Log.err("Storm not initialized."); return; }
            if(!s.endless){ Log.err("Endless not active. Use 'storm-skip endless' first."); return; }

            int count = args.length > 0 && !args[0].isEmpty() ? Strings.parseInt(args[0], -1) : -1;
            s.wave++;
            s.waveTimer = 0f;
            s.spawnWave(count);
            Log.info("Forced wave @.", s.wave);
        });

        handler.register("storm-endless", "<on/off>", "Force endless mode on/off.", args -> {
            StormSystem s = instance;
            if(s == null){ Log.err("Storm not initialized."); return; }

            boolean on = args[0].equalsIgnoreCase("on");
            if(on && !s.endless){
                s.elapsed = Math.max(s.elapsed, s.minSizeAtSeconds);
                s.updateRadius();
                s.startEndless();
            }else if(!on && s.endless){
                s.endless = false;
                Log.info("Endless disabled (converted crux players NOT reverted).");
                return;
            }
            Log.info("Endless: @", s.endless ? "ON" : "OFF");
        });

        handler.register("storm-respawn", "<on/off>", "Override the respawn seal.", args -> {
            StormSystem s = instance;
            if(s == null){ Log.err("Storm not initialized."); return; }
            s.respawnOverride = args[0].equalsIgnoreCase("on");
            Log.info("Respawn override: @", s.respawnOverride ? "ALWAYS ALLOWED" : "normal");
        });

        handler.register("storm-timing", "<appear/min/cutoff/delay/interval> <seconds>", "Change a storm timing.", args -> {
            StormSystem s = instance;
            if(s == null){ Log.err("Storm not initialized."); return; }

            float v = Strings.parseFloat(args[1], -1f);
            if(v <= 0){ Log.err("Invalid seconds: @", args[1]); return; }
            switch(args[0].toLowerCase()){
                case "appear"   -> s.appearAtSeconds = v;
                case "min"      -> s.minSizeAtSeconds = v;
                case "cutoff"   -> s.respawnCutoffSeconds = v;
                case "delay"    -> s.endlessDelaySeconds = v;
                case "interval" -> s.waveIntervalSeconds = v;
                default -> { Log.err("Unknown timing key: @", args[0]); return; }
            }
            Log.info("@ set to @s.", args[0], (int)v);
        });

        handler.register("storm-reset", "Fully reset the storm and re-pick a center.", args -> {
            StormSystem s = instance;
            if(s == null){ Log.err("Storm not initialized."); return; }
            s.reset();
            Log.info("Storm reset. New center picked.");
        });
    }

    // [NOISE] infinite-range, max-aggro noise at every living player on wave start
    void emitWaveNoise(){
        // covers the entire map regardless of where players are
        float range = Math.max(world.unitWidth(), world.unitHeight()) * 2f;

        for(Player p : Groups.player){
            // skip converted crux players — we only want to draw crux TO the survivors
            if(cruxControllers.contains(p.uuid())) continue;

            // resolves normal + payload-stored player positions
            Vec2 pos = PlayerUnitSystem.effectivePosition(p, tmp);
            if(pos == null) continue;

            Timer.schedule(() -> {Noise.emit(pos.x, pos.y, range, 1_000_000f);},5);
        }
    }
}