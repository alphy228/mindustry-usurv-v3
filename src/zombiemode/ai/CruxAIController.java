package zombiemode.ai;

import arc.graphics.*;
import arc.math.*;
import arc.math.geom.*;
import arc.struct.*;
import arc.util.*;
import mindustry.*;
import mindustry.ai.types.*;
import mindustry.content.*;
import mindustry.entities.*;
import mindustry.entities.units.*;
import mindustry.game.*;
import mindustry.gen.*;
import mindustry.type.*;
import mindustry.world.*;
import mindustry.world.blocks.defense.*;
import mindustry.world.blocks.defense.turrets.*;
import mindustry.world.blocks.production.*;
import mindustry.world.blocks.storage.*;
import mindustry.world.blocks.units.*;
import mindustry.world.blocks.payloads.Payload;
import mindustry.world.blocks.payloads.UnitPayload;
import mindustry.world.blocks.payloads.PayloadConveyor;

import zombiemode.core.Crux.*;

import static mindustry.Vars.*;

/** Crux zombie AI: only replaces movement while leaving native weapon targeting/shooting intact. */
public class CruxAIController extends AIController{
    static final float tiles = Vars.tilesize;

    static final float senseInterval = 15f;
    static final float maxAggression = 1f;
    static final float sightGainPerSecond = maxAggression / 2f;
    static final float hearingGainPerSecond = maxAggression / 5f;
    static final float aggressionDrainPerSecond = maxAggression / 20f;

    static final float baseHearingTiles = 5f;
    static final float wanderSpeedMultiplier = 0.45f;
    static final float idleChance = 0.60f;

    static final float offscreenSpeedTilesPerSecond = 0.1f;
    static final float offscreenDebugSpeedMultiplier = 40f;
    static final float offscreenRandomness = 0.5f;
    static final float offscreenPointBias = 0.65f;

    /** How long a noise position stays locked before a non-closer noise can override it. */
    static final long noiseLockMillis = 5000;

    /** Toggled by the /debugai server command. */
    public static boolean debug = false;

    static final Rand rand = new Rand();
    static final Vec2 tmp = new Vec2();
    static final LootHeatmap heatmap = new LootHeatmap();
    static final MigrationPoints migration = new MigrationPoints();

    float aggression;
    float lastKnownX, lastKnownY;
    boolean hasLastKnown;
    boolean lastKnownFromNoise;

    /** Millis timestamp: noise position is locked until this time. */
    long noiseLockedUntil;
    /** If true, unit moves to lastKnown but does NOT shoot (crux-originated noise). */
    boolean investigateOnly;

    /** If nonzero, unit is locked to the last visually seen position until this time. */
    long lastSeenLockedUntil;

    /** True if the previous sense check had visual contact. Used to detect sight loss. */
    boolean hadSightLastSense;

    float wanderTimer;
    boolean idling;
    final Vec2 wander = new Vec2();

    final Interval senseTimer = new Interval(1);

    // ---- static API ----

    public static void assignAI(Unit unit){
        if(unit == null || unit.team != Team.crux || unit.controller() instanceof CruxAIController) return;
        unit.controller(new CruxAIController());
    }

    /** Update shared offscreen systems. Call once per offscreen tick, not per unit. */
    public static void updateOffscreenSystems(float delta){
        if(world.width() <= 0 || world.height() <= 0) return;
        heatmap.update(delta);
        migration.update(delta);
        if(debug) migration.drawDebug();
    }

    public static void updateOffscreen(VirtualUnit unit, float delta){
        if(unit == null || world.width() <= 0 || world.height() <= 0) return;

        Vec2 dir = migration.biasFor(unit.x, unit.y, tmp).scl(offscreenPointBias);
        dir.add(Tmp.v1.trns(rand.random(360f), offscreenRandomness));

        if(dir.isZero(0.0001f)){
            dir.set(Tmp.v1.trns(unit.rotation, 1f));
        }

        float speed = offscreenSpeedTilesPerSecond * tiles * (delta / 60f);
        speed *= 0.2f;
        if(debug) speed *= offscreenDebugSpeedMultiplier;
        dir.setLength(speed);

        float nx = Mathf.clamp(unit.x + dir.x, 0f, world.unitWidth());
        float ny = Mathf.clamp(unit.y + dir.y, 0f, world.unitHeight());

        //ground units must not walk onto solid or liquid tiles
        if(!unit.type.flying){
            Tile tile = world.tileWorld(nx, ny);
            if(tile != null && (tile.solid() || (tile.floor() != null && tile.floor().isLiquid))){
                //reject the move, just rotate randomly to try a new direction next tick
                unit.rotation = rand.random(360f);
                return;
            }
        }

        unit.x = nx;
        unit.y = ny;
        unit.rotation = dir.angle();
    }

    // ---- heatmap access for initial spawn ----

    /** Force a complete heatmap scan. Blocks until every chunk is scored. */
    public static void primeHeatmap(){
        if(world.width() <= 0 || world.height() <= 0) return;
        heatmap.forceScan();
    }

    /** Number of heatmap chunks on the X axis. */
    public static int heatChunksX(){ return heatmap.chunksX; }
    /** Number of heatmap chunks on the Y axis. */
    public static int heatChunksY(){ return heatmap.chunksY; }
    /** Tile size of one heatmap chunk edge. */
    public static int heatChunkTiles(){ return LootHeatmap.chunkTiles; }
    /** Score of heatmap chunk at (cx, cy). */
    public static float heatScore(int cx, int cy){
        int idx = cx + cy * heatmap.chunksX;
        return idx >= 0 && idx < heatmap.scores.length ? heatmap.scores[idx] : 0f;
    }

    // ---- noise API ----

    /** Decides whether a new noise at (x,y) may replace the current locked position. */
    boolean shouldAcceptNoise(float x, float y, boolean isEnemyNoise){
        // If currently seeing a target, noise never overrides.
        if(sensedThisCheck == 2) return false;

        // After losing sight, stay committed to the last seen position for 5 seconds.
        // During this time, NO noise retargets the unit. Only sight can override this.
        if(Time.millis() < lastSeenLockedUntil) return false;

        // Enemy noise can interrupt an idle crux-noise investigation.
        if(investigateOnly && isEnemyNoise) return true;

        // No active noise lock.
        if(Time.millis() >= noiseLockedUntil || !hasLastKnown) return true;

        // Locked to a noise: only override if the new source is physically closer.
        return unit.dst2(x, y) < unit.dst2(lastKnownX, lastKnownY);
    }

    /** Enemy noise (bullets, building activity, unit proximity). Respects the 5s lock; closer-only override. */
    public void hear(float x, float y, float strength){
        if(unit == null || !unit.isValid()) return;

        if(shouldAcceptNoise(x, y, true)){
            aggression = Mathf.clamp(aggression + strength);
            setLastKnown(x, y, true);
            investigateOnly = false;
            noiseLockedUntil = Time.millis() + noiseLockMillis;
            unit.unapply(StatusEffects.slow);
        }
    }

    /** Crux-originated noise: ignored if aggro > 0; if idle, move to investigate but never shoot. */
    public void hearCrux(float x, float y, float strength){
        if(unit == null || !unit.isValid()) return;
        if(aggression > 0.001f) return;

        if(shouldAcceptNoise(x, y, false)){
            aggression = Mathf.clamp(aggression + strength);
            setLastKnown(x, y, true);
            investigateOnly = true;
            noiseLockedUntil = Time.millis() + noiseLockMillis;
            unit.unapply(StatusEffects.slow);
        }
    }

    // ---- per-unit AI ----

    @Override
    public void updateUnit(){
        if(unit == null || unit.team != Team.crux){
            super.updateUnit();
            return;
        }
        super.updateUnit();
    }

    @Override
    public void updateMovement(){
        if(senseTimer.get(senseInterval)){
            sensedThisCheck = senseTargets();
        }

        updateAggression();

        if(aggression > 0.001f && hasLastKnown){
            moveAggressive();
        }else{
            wander();
        }

        if(debug) drawDebug();
        faceTarget();
        shootAtNoiseSource();
    }

    @Override
    public Teamc findTarget(float x, float y, float range, boolean air, boolean ground){
        return Units.closestTarget(unit.team, x, y, range,
            u -> u.team != Team.crux
                && u.checkTarget(air, ground)
                && hasLineOfSight(x, y, u.x, u.y),

            b -> ground
                && hasEnemyPayload(b)
                && hasLineOfSight(x, y, b.x, b.y, b)
        );
    }

    @Override
    public Teamc findMainTarget(float x, float y, float range, boolean air, boolean ground){
        return findTarget(x, y, range, air, ground);
    }

    int sensedThisCheck;

    int senseTargets(){
        // --- vision: ONLY thing that unconditionally overrides all locks ---
        Unit seen = closestVisibleUnit();
        Building seenPay = closestVisiblePayload();

        float seenDst2 = seen != null ? unit.dst2(seen) : Float.MAX_VALUE;
        float seenPayDst2 = seenPay != null ? unit.dst2(seenPay) : Float.MAX_VALUE;

        if(seen != null || seenPay != null){
            if(seenDst2 <= seenPayDst2 && seen != null){
                setLastKnown(seen.x, seen.y, false);
            }else{
                setLastKnown(seenPay.x, seenPay.y, false);
            }

            // Sight breaks every kind of lock.
            noiseLockedUntil = 0;
            lastSeenLockedUntil = 0;
            investigateOnly = false;
            hadSightLastSense = true;

            return 2;
        }

        // We had sight last sense check, but no longer do:
        // lock onto the last seen position for 5 seconds before allowing noise retarget.
        if(hadSightLastSense && hasLastKnown && !lastKnownFromNoise){
            lastSeenLockedUntil = Time.millis() + noiseLockMillis;
        }
        hadSightLastSense = false;

        // --- hearing a unit/payload: same priority as bullet/building noise ---
        // respects the 5s noise lock, and also cannot override last-seen lock
        Unit heard = closestHeardUnit();
        Building heardPay = closestHeardPayload();

        float heardDst2 = heard != null ? unit.dst2(heard) : Float.MAX_VALUE;
        float heardPayDst2 = heardPay != null ? unit.dst2(heardPay) : Float.MAX_VALUE;

        if(heard != null || heardPay != null){
            float hx = (heardDst2 <= heardPayDst2 && heard != null) ? heard.x : heardPay.x;
            float hy = (heardDst2 <= heardPayDst2 && heard != null) ? heard.y : heardPay.y;

            if(shouldAcceptNoise(hx, hy, true)){
                setLastKnown(hx, hy, true);
                investigateOnly = false;
                noiseLockedUntil = Time.millis() + noiseLockMillis;
            }

            return 1;
        }

        return 0;
    }

    void updateAggression(){
        if(sensedThisCheck == 2){
            aggression = Mathf.clamp(aggression + sightGainPerSecond * Time.delta / 60f);
            unit.unapply(StatusEffects.slow);
            investigateOnly = false;
        }else if(sensedThisCheck == 1){
            aggression = Mathf.clamp(aggression + hearingGainPerSecond * Time.delta / 60f);
            unit.unapply(StatusEffects.slow);
        }else{
            aggression = Math.max(0f, aggression - aggressionDrainPerSecond * Time.delta / 60f);
            if(aggression <= 0.001f){
                aggression = 0f;
                lastKnownFromNoise = false;
                hasLastKnown = false;
                noiseLockedUntil = 0;
                lastSeenLockedUntil = 0;
                hadSightLastSense = false;
                investigateOnly = false;
            }
        }
    }

    float sightRange(){
        return Math.max(unit.range() * 1.7f, 20f * tiles);
    }

    float hearingRange(Unit other){
        float multiplier = other.vel().len2() > 0.01f ? 2.5f : 1f;
        return baseHearingTiles * tiles * multiplier;
    }

    Unit closestVisibleUnit(){
        float range = sightRange();
        Unit best = null;
        float bestDst2 = range * range;

        for(Unit other : Groups.unit){
            if(!validTarget(other)) continue;
            float dst2 = unit.dst2(other);
            if(dst2 <= bestDst2 && hasLineOfSight(unit.x, unit.y, other.x, other.y)){
                best = other;
                bestDst2 = dst2;
            }
        }
        return best;
    }

    /** Fire weapons at the last heard/noise/last-seen position when no target is visible. */
    void shootAtNoiseSource(){
        if(unit == null || unit.mounts == null) return;
        if(!hasLastKnown) return;
        if(aggression <= 0.001f) return;
        if(investigateOnly) return; // never shoot at friendly crux sounds

        // Do not blind-fire if this sense check currently sees something.
        if(sensedThisCheck == 2) return;

        boolean lastSeenLockActive = Time.millis() < lastSeenLockedUntil && !lastKnownFromNoise;

        // Allowed blind-fire cases:
        // - normal noise targeting
        // - temporary last-seen-position targeting after losing sight
        if(!lastKnownFromNoise && !lastSeenLockActive) return;

        if(!Mathf.within(unit.x, unit.y, lastKnownX, lastKnownY, unit.range())) return;

        unit.lookAt(lastKnownX, lastKnownY);

        for(WeaponMount mount : unit.mounts){
            if(mount == null || mount.weapon == null) continue;

            mount.aimX = lastKnownX;
            mount.aimY = lastKnownY;
            mount.shoot = true;
            mount.rotate = true;
        }
    }

    Unit closestHeardUnit(){
        Unit best = null;
        float bestDst2 = Float.MAX_VALUE;

        for(Unit other : Groups.unit){
            if(!validTarget(other)) continue;
            float range = hearingRange(other);
            float dst2 = unit.dst2(other);
            if(dst2 <= range * range && dst2 < bestDst2){
                best = other;
                bestDst2 = dst2;
            }
        }
        return best;
    }

    Building closestVisiblePayload(){
        float range = sightRange();
        Building best = null;
        float bestDst2 = range * range;

        for(Building b : Groups.build){
            if(!hasEnemyPayload(b)) continue;
            float dst2 = unit.dst2(b);
            // pass `b` as ignore so the building's own tiles are not treated as blockers
            if(dst2 <= bestDst2 && hasLineOfSight(unit.x, unit.y, b.x, b.y, b)){
                best = b;
                bestDst2 = dst2;
            }
        }
        return best;
    }

    Building closestHeardPayload(){
        Building best = null;
        float bestDst2 = Float.MAX_VALUE;
        // stationary payload: use base hearing range only (no movement multiplier)
        float range = baseHearingTiles * tiles;
        float range2 = range * range;

        for(Building b : Groups.build){
            if(!hasEnemyPayload(b)) continue;
            float dst2 = unit.dst2(b);
            if(dst2 <= range2 && dst2 < bestDst2){
                best = b;
                bestDst2 = dst2;
            }
        }
        return best;
    }

    /** Returns the payload a building is currently carrying, from any payload block type. */
    static Payload payloadOf(Building b){
        if(b == null || !b.isValid()) return null;

        //PayloadBlock subclasses (constructor, reconstructor, unit factory output, etc.)
        Payload pay = b.getPayload();
        if(pay != null) return pay;

        //payload conveyors AND payload routers (router extends conveyor) carry in .item
        if(b instanceof PayloadConveyor.PayloadConveyorBuild conv){
            return conv.item;
        }

        return null;
    }

    static boolean hasEnemyPayload(Building b){
        Payload pay = payloadOf(b);
        return pay instanceof UnitPayload up && up.unit != null && up.unit.team != Team.crux;
    }

    boolean validTarget(Unit other){
        return other != null && other != unit && other.team != Team.crux && other.isValid() && !other.dead()
            && other.checkTarget(unit.type.targetAir, unit.type.targetGround);
    }

    void moveAggressive(){
        float range = unit.range();

        float stop = range < 15f * tiles
            ? Math.max(1f, unit.hitSize * 0.5f)
            : range * 0.6f;

        if(!Mathf.within(unit.x, unit.y, lastKnownX, lastKnownY, stop)){
            moveTo(Tmp.v2.set(lastKnownX, lastKnownY), stop);
        }

        unit.lookAt(lastKnownX, lastKnownY);
    }

    void wander(){
        unit.apply(StatusEffects.slow, 20f);

        wanderTimer -= Time.delta;
        if(wanderTimer <= 0f){
            wanderTimer = Mathf.random(4f, 10f) * 60f;
            idling = Mathf.chance(idleChance);

            Vec2 random = Tmp.v1.trns(rand.random(360f), 0.8f);
            Vec2 playerBias = directionToNearestPlayer(Tmp.v2).scl(0.2f);
            wander.set(random.add(playerBias));
            if(!wander.isZero(0.001f)) wander.nor();
        }

        if(!idling && !wander.isZero(0.001f)){
            unit.movePref(wander.cpy().setLength(unit.speed() * wanderSpeedMultiplier));
            unit.lookAt(wander.angle());
        }
    }

    Vec2 directionToNearestPlayer(Vec2 out){
        out.setZero();
        float best = Float.MAX_VALUE;

        for(Player p : Groups.player){
            if(p == null || p.unit() == null || p.unit().team == Team.crux) continue;
            float dst2 = unit.dst2(p.unit());
            if(dst2 < best){
                best = dst2;
                out.set(p.unit().x - unit.x, p.unit().y - unit.y);
            }
        }

        if(!out.isZero(0.001f)) out.nor();
        return out;
    }

    void setLastKnown(float x, float y){
        setLastKnown(x, y, false);
    }

    void setLastKnown(float x, float y, boolean fromNoise){
        lastKnownX = x;
        lastKnownY = y;
        hasLastKnown = true;
        lastKnownFromNoise = fromNoise;
    }

    // ---- debug visuals ----

    void drawDebug(){
        String label = Strings.fixed(aggression, 2);
        if(investigateOnly) label += " [gray]inv[]";
        if(Time.millis() < noiseLockedUntil) label += " [yellow]noise-lock[]";
        if(Time.millis() < lastSeenLockedUntil) label += " [cyan]seen-lock[]";
        Call.label(label, 0.3f, unit.x, unit.y + unit.hitSize);

        for(Player p : Groups.player){
            if(p == null || p.con == null || !p.con.isConnected() || p.unit() == null) continue;
            if(p.unit().team == Team.crux) continue;
            float range = hearingRange(p.unit());
            Call.effect(p.con, Fx.colorTrail, unit.x, unit.y, range, Color.yellow);
        }

        if(aggression > 0.001f && hasLastKnown){
            Color color = hasLineOfSight(unit.x, unit.y, lastKnownX, lastKnownY) ? Color.lime : Color.scarlet;
            if(investigateOnly) color = Color.gray;
            if(Time.millis() < lastSeenLockedUntil) color = Color.cyan;
            Call.effect(Fx.pointBeam, lastKnownX, lastKnownY, 0f, color, Tmp.v1.set(unit.x, unit.y));
        }
    }

    // ---- line of sight ----

    static int toTile(float worldCoord){
        return Mathf.floor(worldCoord / tiles);
    }

    static boolean blocksVisionTile(int x, int y, int startX, int startY, int endX, int endY, Building ignore){
        if((x == startX && y == startY) || (x == endX && y == endY)) return false;

        Tile tile = world.tile(x, y);
        if(tile == null) return true;

        // explicitly ignored building (payload blocks pass themselves here)
        if(ignore != null && tile.build == ignore) return false;

        // also allow vision into whichever building sits at the endpoint
        // (covers unit-to-unit LOS where ignore is null but endpoint is a multiblock)
        Building targetBuild = world.build(endX, endY);
        if(targetBuild != null && tile.build == targetBuild) return false;

        Block block = tile.block();
        return block != null && block.solid;
    }

    static boolean hasLineOfSight(float x1, float y1, float x2, float y2){
        return hasLineOfSight(x1, y1, x2, y2, null);
    }

    static boolean hasLineOfSight(float x1, float y1, float x2, float y2, Building ignore){
        int startX = toTile(x1), startY = toTile(y1);
        int endX = toTile(x2), endY = toTile(y2);

        if(startX == endX && startY == endY) return true;

        float gx1 = x1 / tiles, gy1 = y1 / tiles;
        float gx2 = x2 / tiles, gy2 = y2 / tiles;

        float dx = gx2 - gx1;
        float dy = gy2 - gy1;

        int x = startX, y = startY;

        int stepX = dx > 0f ? 1 : dx < 0f ? -1 : 0;
        int stepY = dy > 0f ? 1 : dy < 0f ? -1 : 0;

        float tDeltaX = stepX == 0 ? Float.POSITIVE_INFINITY : 1f / Math.abs(dx);
        float tDeltaY = stepY == 0 ? Float.POSITIVE_INFINITY : 1f / Math.abs(dy);

        float nextBoundaryX = stepX > 0 ? x + 1f : x;
        float nextBoundaryY = stepY > 0 ? y + 1f : y;

        float tMaxX = stepX == 0 ? Float.POSITIVE_INFINITY : (nextBoundaryX - gx1) / dx;
        float tMaxY = stepY == 0 ? Float.POSITIVE_INFINITY : (nextBoundaryY - gy1) / dy;

        int guard = Math.abs(endX - startX) + Math.abs(endY - startY) + 8;

        while((x != endX || y != endY) && guard-- > 0){
            if(Math.abs(tMaxX - tMaxY) < 0.0001f){
                int sideX = x + stepX;
                int sideY = y + stepY;

                if(blocksVisionTile(sideX, y, startX, startY, endX, endY, ignore)) return false;
                if(blocksVisionTile(x, sideY, startX, startY, endX, endY, ignore)) return false;

                x = sideX;
                y = sideY;
                tMaxX += tDeltaX;
                tMaxY += tDeltaY;

                if(blocksVisionTile(x, y, startX, startY, endX, endY, ignore)) return false;
            }else if(tMaxX < tMaxY){
                x += stepX;
                tMaxX += tDeltaX;

                if(blocksVisionTile(x, y, startX, startY, endX, endY, ignore)) return false;
            }else{
                y += stepY;
                tMaxY += tDeltaY;

                if(blocksVisionTile(x, y, startX, startY, endX, endY, ignore)) return false;
            }
        }

        return x == endX && y == endY;
    }

    /** Asynchronous migration targets for unloaded Crux. Replaces single-best-chunk bias. */
    static class MigrationPoints{
        /** Full-pool cycle duration: every point is replaced over this period (staggered). */
        static final float cycleSeconds = 60f * 10f;
        static final float debugCycleSeconds = 60f * 2f;
        /** Units only bias toward a point within this range. */
        static final float biasTiles = 200f;
        /** Score cap for selection weight, so hot chunks bias but don't dominate. */
        static final float maxWeightScore = 5f;
        /** 1 migration point per this many chunks. */
        static final int chunkDivisor = 80;

        static class Point{
            final float x, y;
            Point(float x, float y){ this.x = x; this.y = y; }
        }

        final Seq<Point> points = new Seq<>();
        int lastChunksX = -1, lastChunksY = -1;
        float timer, nextInterval;

        int capacity(){
            return Math.max(1, (heatmap.chunksX * heatmap.chunksY) / chunkDivisor);
        }

        void update(float delta){
            if(heatmap.chunksX <= 0 || heatmap.chunksY <= 0) return;

            //world changed: existing points hold stale world coords, reseed the pool
            if(heatmap.chunksX != lastChunksX || heatmap.chunksY != lastChunksY){
                lastChunksX = heatmap.chunksX;
                lastChunksY = heatmap.chunksY;
                reseed();
                return;
            }

            timer += delta;
            if(timer >= nextInterval){
                timer = 0f;
                addPoint();      //creates one; trims oldest if over capacity
                scheduleNext();
            }
        }

        /** Fill the whole pool at once (only on world load), then cycle asynchronously. */
        void reseed(){
            points.clear();
            int cap = capacity();
            for(int i = 0; i < cap; i++) addPoint();
            timer = 0f;
            scheduleNext();
        }

        /** Average one new point per (cycle / poolSize), randomised so additions are async. */
        void scheduleNext(){
            float cycleTicks = (debug ? debugCycleSeconds : cycleSeconds) * 60f;
            float avg = cycleTicks / Math.max(1, capacity());
            nextInterval = Mathf.random(avg * 0.5f, avg * 1.5f);
        }

        void addPoint(){
            int chunk = weightedPickChunk();
            if(chunk < 0) return;

            int cx = chunk % heatmap.chunksX;
            int cy = chunk / heatmap.chunksX;
            float wx = (cx * LootHeatmap.chunkTiles + LootHeatmap.chunkTiles / 2f) * tiles;
            float wy = (cy * LootHeatmap.chunkTiles + LootHeatmap.chunkTiles / 2f) * tiles;

            points.add(new Point(wx, wy));

            //rolling replacement: drop the oldest once over capacity
            while(points.size > capacity()) points.remove(0);
        }

        int weightedPickChunk(){
            float[] scores = heatmap.scores;
            if(scores.length == 0) return -1;

            float total = 0f;
            for(float s : scores) total += weight(s);
            if(total <= 0f) return -1;

            float roll = Mathf.random(total);
            float acc = 0f;
            for(int i = 0; i < scores.length; i++){
                acc += weight(scores[i]);
                if(roll <= acc) return i;
            }
            return scores.length - 1;
        }

        static float weight(float score){
            //empty chunk = 1; a couple of containers (score ~2) ≈ 3x as likely;
            //capped so the hottest chunks bias but are never guaranteed
            return 1f + Math.min(Math.max(score, 0f), maxWeightScore);
        }


        /** Normalised direction to the nearest point, or zero if none within biasTiles. */
        Vec2 biasFor(float x, float y, Vec2 out){
            out.setZero();
            float range = biasTiles * tiles;
            float minRange = 50f * tiles; // avoid clumping: no bias within 50 tiles
            float bestDst2 = range * range;
            float bestX = 0f, bestY = 0f;
            boolean found = false;

            for(Point p : points){
                float dst2 = Mathf.dst2(x, y, p.x, p.y);
                if(dst2 <= bestDst2 && dst2 > minRange * minRange){
                    bestDst2 = dst2;
                    bestX = p.x;
                    bestY = p.y;
                    found = true;
                }
            }

            if(found){
                out.set(bestX - x, bestY - y);
                if(!out.isZero(0.001f)) out.nor();
            }
            return out;
        }

        void drawDebug(){
            for(Point p : points){
                Call.label("[orange]migration point[]", 1.2f, p.x, p.y);
                Call.effect(Fx.colorTrail, p.x, p.y, LootHeatmap.chunkTiles * tiles / 2f, Color.orange);
            }
        }
    }
    // ---- loot heatmap ----

    static class LootHeatmap{
        static final int chunkTiles = 125;
        static final float updateInterval = 60f * 60f;
        static final int chunksPerTick = 4;

        float[] scores = new float[0];
        int chunksX, chunksY;
        int nextChunk;
        float timer;
        boolean primed;

        /** Score every chunk immediately. */
        void forceScan(){
            ensureSize();
            for(int i = 0; i < scores.length; i++){
                scores[i] = scoreChunk(i % chunksX, i / chunksX);
            }
            nextChunk = 0;
            timer = 0f;
            primed = true;
        }

        void update(float delta){
            ensureSize();

            if(primed){
                timer += delta;
                if(timer < updateInterval) return;
            }

            for(int i = 0; i < chunksPerTick && nextChunk < scores.length; i++, nextChunk++){
                scores[nextChunk] = scoreChunk(nextChunk % chunksX, nextChunk / chunksX);
            }

            if(nextChunk >= scores.length){
                nextChunk = 0;
                timer = 0f;
                primed = true;
            }
        }

        void ensureSize(){
            int expectedX = Math.max(1, Mathf.ceil((float)world.width() / chunkTiles));
            int expectedY = Math.max(1, Mathf.ceil((float)world.height() / chunkTiles));

            if(expectedX != chunksX || expectedY != chunksY || scores.length != expectedX * expectedY){
                chunksX = expectedX;
                chunksY = expectedY;
                scores = new float[chunksX * chunksY];
                nextChunk = 0;
                timer = 0f;
                primed = false;
            }
        }

        Vec2 direction(float x, float y, Vec2 out){
            out.setZero();
            if(scores.length == 0) return out;

            float best = 0f;
            float bestX = x, bestY = y;

            for(int cy = 0; cy < chunksY; cy++){
                for(int cx = 0; cx < chunksX; cx++){
                    float score = scores[cx + cy * chunksX];
                    if(score <= 0f) continue;

                    float wx = (cx * chunkTiles + chunkTiles / 2f) * tiles;
                    float wy = (cy * chunkTiles + chunkTiles / 2f) * tiles;
                    float distTiles = Mathf.dst(x, y, wx, wy) / tiles;
                    float weighted = score * distanceFactor(distTiles);

                    if(weighted > best){
                        best = weighted;
                        bestX = wx;
                        bestY = wy;
                    }
                }
            }

            out.set(bestX - x, bestY - y);
            if(!out.isZero(0.001f)) out.nor();
            return out;
        }

        float scoreChunk(int cx, int cy){
            int minX = cx * chunkTiles, minY = cy * chunkTiles;
            int maxX = Math.min(world.width(), minX + chunkTiles);
            int maxY = Math.min(world.height(), minY + chunkTiles);
            float score = 0f;

            for(Player p : Groups.player){
                if(p.unit() == null) continue;
                int px = toTile(p.unit().x), py = toTile(p.unit().y);
                if(px >= minX && px < maxX && py >= minY && py < maxY) score += 5f;
            }

            for(int y = minY; y < maxY; y++){
                for(int x = minX; x < maxX; x++){
                    Tile tile = world.tile(x, y);
                    if(tile == null || tile.block() == null || tile.build == null) continue;
                    if(tile.build.tile != tile) continue;

                    Block block = tile.block();
                    if(block instanceof StorageBlock){
                        score += block instanceof CoreBlock ? 0f : block.size >= 3 ? 2f : 1f;
                    }else if(block instanceof Reconstructor){
                        score += 1f;
                    }else if(block instanceof Turret){
                        if(block.size > 1 && block != Blocks.scatter) score += 0.5f;
                    }else if(block instanceof GenericCrafter || block instanceof Drill){
                        score += 0.1f * block.size;
                    }else if(block instanceof Wall){
                        score += block.size == 1 ? 0.005f : block.size == 2 ? 0.01f : 0f;
                    }
                }
            }
            return score;
        }

        float distanceFactor(float distTiles){
            if(distTiles <= 100f) return 1f;
            if(distTiles <= 500f) return Mathf.map(distTiles, 100f, 500f, 1f, 0.33f);
            return Math.max(0.05f, 165f / Math.max(distTiles, 1f));
        }
    }
}