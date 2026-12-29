package zombiemode.core;

import arc.*;
import arc.math.*;
import arc.math.geom.*;
import arc.struct.*;
import arc.util.*;
import mindustry.*;
import mindustry.entities.*;
import mindustry.game.*;
import mindustry.game.EventType.*;
import mindustry.gen.*;
import mindustry.type.*;
import mindustry.world.*;

import zombiemode.USurvV3Plugin;
import zombiemode.ai.CruxAIController;

public class Crux{

    public int activationDistance = 130;
    public int deactivationDistance = 165;

    public float population = 0.001f;

    public float logicInterval = 1f;
    public float debugInterval = 0.5f;

    public float unloadDelaySeconds = 2f;

    //crux levelup delay
    public float upgradeIntervalMinutes = 15f;

    public final Seq<VirtualUnit> hiddenUnits = new Seq<>();

    private final IntMap<Long> outOfRangeSince = new IntMap<>();
    private final Seq<Unit> toUnload = new Seq<>();
    private final Interval timer = new Interval(2);

    private float offscreenDelta;
    private boolean initialSpawnDone;

    private int level = 1;

    /**
     * Ticks since last Crux level change.
     * Mindustry / Arc uses 60 ticks per second.
     */
    private float upgradeCounter;

    public void start(){
        Events.on(WorldLoadEvent.class, e -> {
            hiddenUnits.clear();
            outOfRangeSince.clear();
            offscreenDelta = 0f;
            initialSpawnDone = false;

            level = 1;
            upgradeCounter = 0f;
        });

        Events.on(UnitDestroyEvent.class, e -> {
            if(e.unit != null && e.unit.team == Team.crux){
                outOfRangeSince.remove(e.unit.id);
            }
        });

        Events.run(Trigger.update, () -> {
            if(!Vars.state.isGame() || Vars.state.isPaused()) return;

            offscreenDelta += Time.delta;

            updateLevelTimer();

            if(timer.get(0, logicInterval * 60f)){
                float delta = offscreenDelta;
                offscreenDelta = 0f;

                updateUnloads();
                updateLoads(delta);
                maintainPopulation();
            }

            if(Core.settings.getBool(USurvV3Plugin.debugKey, false) &&
               timer.get(1, debugInterval * 60f)){
                drawDebugLabels();
            }
        });
    }

    // ---- crux levels / upgrades ----

    void updateLevelTimer(){
        if(level >= CruxLevels.maxLevel()) return;

        upgradeCounter += Time.delta;

        float intervalTicks = upgradeIntervalMinutes * 60f * 60f;

        if(upgradeCounter >= intervalTicks){
            setLevel(level + 1);
        }
    }

    public int level(){
        return level;
    }

    /**
     * Seconds until next automatic Crux level upgrade.
     * Returns -1 if already at max level.
     */
    public float timeToNextUpgrade(){
        if(level >= CruxLevels.maxLevel()) return -1f;

        float intervalTicks = upgradeIntervalMinutes * 60f * 60f;
        float remainingTicks = Math.max(0f, intervalTicks - upgradeCounter);

        return remainingTicks / 60f;
    }

    /**
     * Sets the Crux level.
     *
     * Important behavior:
     * - Only hidden virtual units are rolled.
     * - Loaded/live units are not touched.
     * - If going from level 1 to level 4, it rolls level 2, then 3, then 4.
     * - Each unit only changes if its roll succeeds.
     * - Failed rolls leave the unit exactly as it was.
     */
    public void setLevel(int newLevel){
        int oldLevel = level;
        int targetLevel = Mathf.clamp(newLevel, 1, CruxLevels.maxLevel());

        level = targetLevel;
        upgradeCounter = 0f;

        int changed = 0;
        int rollsApplied = 0;

        if(targetLevel > oldLevel){
            for(int current = oldLevel + 1; current <= targetLevel; current++){
                changed += rollVirtualUnitsForLevel(current);
                rollsApplied++;
            }
        }else{
            /*
             * If setting same/lower level manually, roll that target level once.
             * This does not forcibly downgrade anything; it only uses the upgrade map.
             */
            changed += rollVirtualUnitsForLevel(targetLevel);
            rollsApplied++;
        }

        Log.info(
            "[Crux] Level set to @. Applied @ upgrade roll(s). Changed @/@ virtual units.",
            level,
            rollsApplied,
            changed,
            hiddenUnits.size
        );
    }

    /**
     * Rolls all hidden units against one level's ordered upgrade list.
     *
     * CruxLevels.rollUpgrade(level) returns:
     * - a UnitType if one chance roll succeeds
     * - null if every roll fails
     *
     * So this does NOT always upgrade every unit.
     */
    int rollVirtualUnitsForLevel(int upgradeLevel){
        if(upgradeLevel <= 1) return 0;

        int changed = 0;

        for(VirtualUnit v : hiddenUnits){
            UnitType upgradedType = CruxLevels.rollUpgrade(upgradeLevel);

            // No roll succeeded. Leave this unit unchanged.
            if(upgradedType == null) continue;

            // Same type rolled. Count as no actual change.
            if(upgradedType == v.type) continue;

            float healthFraction = 1f;

            if(v.type != null && v.type.health > 0f){
                healthFraction = Mathf.clamp(v.health / v.type.health, 0f, 1f);
            }

            v.type = upgradedType;
            v.health = upgradedType.health * healthFraction;

            changed++;
        }

        return changed;
    }

    // ---- load / unload ----

    public void updateUnloads(){
        float unloadDistanceWorld = deactivationDistance * Vars.tilesize;
        long now = Time.millis();
        long delayMillis = (long)(unloadDelaySeconds * 1000f);

        toUnload.clear();

        for(Unit u : Groups.unit){
            if(u == null || u.team != Team.crux || !u.isValid()) continue;

            if(distanceToNearestPlayer(u.x, u.y) > unloadDistanceWorld){
                Long since = outOfRangeSince.get(u.id);

                if(since == null){
                    outOfRangeSince.put(u.id, now);
                }else if(now - since >= delayMillis){
                    toUnload.add(u);
                }
            }else{
                outOfRangeSince.remove(u.id);
            }
        }

        for(Unit u : toUnload){
            hiddenUnits.add(new VirtualUnit(u));

            u.remove();

            outOfRangeSince.remove(u.id);
        }
    }

    public void updateLoads(float delta){
        float loadDistanceWorld = activationDistance * Vars.tilesize;

        CruxAIController.updateOffscreenSystems(delta);

        for(int i = hiddenUnits.size - 1; i >= 0; i--){
            VirtualUnit v = hiddenUnits.get(i);

            CruxAIController.updateOffscreen(v, delta);

            if(distanceToNearestPlayer(v.x, v.y) <= loadDistanceWorld){
                v.materialize();
                hiddenUnits.remove(i);
            }
        }
    }

    // ---- population ----

    public void maintainPopulation(){
        int target = Math.max(0, Mathf.round(Vars.world.width() * Vars.world.height() * population));
        int current = hiddenUnits.size + liveCruxCount();
        int missing = target - current;

        if(missing <= 0) return;

        if(!initialSpawnDone){
            initialSpawnDone = true;
            spawnInitialHorde(missing);
            return;
        }

        spawnTrickle(missing);
    }

    // ---- initial horde: biased toward high-value heatmap chunks ----

    void spawnInitialHorde(int count){
        CruxAIController.primeHeatmap();

        int cx = CruxAIController.heatChunksX();
        int cy = CruxAIController.heatChunksY();

        if(cx <= 0 || cy <= 0) return;

        int total = cx * cy;
        int chunkTiles = CruxAIController.heatChunkTiles();

        // 1/4 random sample of the map, sorted by score;
        // the top 25% of it are considered "hot".
        IntSeq sample = new IntSeq();

        for(int i = 0; i < total; i++){
            if(Mathf.chance(0.25)) sample.add(i);
        }

        if(sample.isEmpty()){
            sample.add(Mathf.random(total - 1));
        }

        sortByScoreDesc(sample, cx);

        int hotCount = Math.max(1, Mathf.ceil(sample.size * 0.25f));

        // Map-wide weights for the scatter pass.
        // 1 + score keeps cold chunks reachable.
        float[] weights = new float[total];
        float weightSum = 0f;

        for(int i = 0; i < total; i++){
            weights[i] = 1f + score(i, cx);
            weightSum += weights[i];
        }

        // 60% focused into hot sample chunks, 40% scattered map-wide weighted by score.
        int focused = Mathf.round(count * 0.6f);
        int scattered = count - focused;

        int placedFocused = 0;
        int placedScattered = 0;

        for(int tries = focused * 10; placedFocused < focused && tries > 0; tries--){
            if(trySpawnInChunk(sample.get(Mathf.random(hotCount - 1)), cx, chunkTiles)){
                placedFocused++;
            }
        }

        for(int tries = scattered * 10; placedScattered < scattered && tries > 0; tries--){
            if(trySpawnInChunk(weightedPick(weights, weightSum), cx, chunkTiles)){
                placedScattered++;
            }
        }

        Log.info(
            "[Crux] Initial horde: @/@ units (@ focused in @ hot / @ sampled chunks, @ scattered).",
            placedFocused + placedScattered,
            count,
            placedFocused,
            hotCount,
            sample.size,
            placedScattered
        );
    }

    static float score(int chunk, int cx){
        return CruxAIController.heatScore(chunk % cx, chunk / cx);
    }

    static void sortByScoreDesc(IntSeq seq, int cx){
        for(int i = 0; i < seq.size - 1; i++){
            for(int j = i + 1; j < seq.size; j++){
                int a = seq.get(i);
                int b = seq.get(j);

                if(score(a, cx) < score(b, cx)){
                    seq.set(i, b);
                    seq.set(j, a);
                }
            }
        }
    }

    static int weightedPick(float[] weights, float total){
        float roll = Mathf.random(total);
        float acc = 0f;

        for(int i = 0; i < weights.length; i++){
            acc += weights[i];

            if(roll <= acc){
                return i;
            }
        }

        return weights.length - 1;
    }

    boolean trySpawnInChunk(int chunk, int cx, int chunkTiles){
        int tx = (chunk % cx) * chunkTiles + Mathf.random(chunkTiles - 1);
        int ty = (chunk / cx) * chunkTiles + Mathf.random(chunkTiles - 1);

        tx = Mathf.clamp(tx, 0, Vars.world.width() - 1);
        ty = Mathf.clamp(ty, 0, Vars.world.height() - 1);

        Tile tile = Vars.world.tile(tx, ty);

        if(tile == null || tile.solid()) return false;
        if(tile.floor() != null && tile.floor().isLiquid) return false;

        hiddenUnits.add(new VirtualUnit(
            CruxLevels.spawnForLevel(level),
            tx * Vars.tilesize,
            ty * Vars.tilesize
        ));

        return true;
    }

    // ---- trickle spawn: random placement far from players ----

    void spawnTrickle(int count){
        float minDistanceWorld = deactivationDistance * Vars.tilesize;
        int attempts = count * 20;

        while(count > 0 && attempts-- > 0){
            int tx = Mathf.random(Vars.world.width() - 1);
            int ty = Mathf.random(Vars.world.height() - 1);

            Tile tile = Vars.world.tile(tx, ty);

            if(tile == null || tile.solid()) continue;
            if(tile.floor() != null && tile.floor().isLiquid) continue;

            float wx = tx * Vars.tilesize;
            float wy = ty * Vars.tilesize;

            if(distanceToNearestPlayer(wx, wy) <= minDistanceWorld) continue;

            hiddenUnits.add(new VirtualUnit(
                CruxLevels.spawnForLevel(level),
                wx,
                wy
            ));

            count--;
        }
    }

    // ---- utility ----

    public int liveCruxCount(){
        int count = 0;

        for(Unit u : Groups.unit){
            if(u != null && u.team == Team.crux && u.isValid()){
                count++;
            }
        }

        return count;
    }

    public float distanceToNearestPlayer(float x, float y){
        float best = Float.MAX_VALUE;
        boolean found = false;

        for(Player p : Groups.player){
            if(p == null || p.con == null || !p.con.isConnected()) continue;

            Vec2 pos = PlayerUnitSystem.effectivePosition(p, Tmp.v1);
            if(pos == null) continue;

            found = true;

            float dst = Mathf.dst(x, y, pos.x, pos.y);

            if(dst < best){
                best = dst;
            }
        }

        return found ? best : Float.MAX_VALUE;
    }

    public void drawDebugLabels(){
        for(VirtualUnit v : hiddenUnits){
            int tx = (int)(v.x / Vars.tilesize);
            int ty = (int)(v.y / Vars.tilesize);

            Call.label(
                "[gray]hidden[] [accent]" + v.type.name + "[]\n[lightgray]" + tx + ", " + ty,
                debugInterval + 0.1f,
                v.x,
                v.y
            );
        }
    }

    // ---- virtual unit ----

    public static class VirtualUnit{
        public UnitType type;
        public float x;
        public float y;
        public float rotation;
        public float health;

        public VirtualUnit(UnitType type, float x, float y){
            this.type = type;
            this.x = x;
            this.y = y;
            this.rotation = Mathf.random(360f);
            this.health = type.health;
        }

        public VirtualUnit(Unit u){
            this.type = u.type;
            this.x = u.x;
            this.y = u.y;
            this.rotation = u.rotation;
            this.health = u.health();
        }

        public Unit materialize(){
            Unit u = type.spawn(Team.crux, x, y, rotation);

            if(u != null){
                CruxAIController.assignAI(u);
                Units.notifyUnitSpawn(u);

                float clamped = Math.min(health, type.health);

                if(clamped < type.health){
                    u.damage(type.health - clamped);
                }
            }

            return u;
        }
    }
}