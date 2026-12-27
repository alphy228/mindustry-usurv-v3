package zombiemode.core;

import arc.*;
import arc.graphics.*;
import arc.math.*;
import arc.struct.*;
import arc.util.*;
import mindustry.content.*;
import mindustry.entities.Units;
import mindustry.game.*;
import mindustry.game.EventType.*;
import mindustry.gen.*;
import mindustry.world.blocks.*;
import mindustry.world.blocks.defense.*;
import mindustry.world.blocks.distribution.*;
import mindustry.world.blocks.payloads.*;
import mindustry.world.blocks.power.*;
import mindustry.world.blocks.production.*;
import mindustry.world.blocks.units.*;
import static mindustry.game.EventType.*;

import zombiemode.ai.CruxAIController;

import static mindustry.Vars.*;

/**
 * Noise system: instant aggro spikes to nearby Crux units.
 * Bullet noise is built in. Building noise scans every second.
 * Crux-originated bullet noise is filtered separately (investigate-only).
 * Other sources call {@link #emit} directly.
 */
public class Noise{

    static final float minBulletRangeTiles = 15f;
    static final float buildingScanInterval = 60f; // 1 second

    final IntSet seenBullets = new IntSet();
    final IntSet tmpAlive = new IntSet();
    final Interval cleanup = new Interval(1);
    final Interval buildingTimer = new Interval(1);

    /** build id -> progress at last scan; used to detect active (de)construction. */
    IntFloatMap constructProgress = new IntFloatMap();
    IntFloatMap constructProgressNext = new IntFloatMap();

    public void start(){
        Events.on(WorldLoadEvent.class, e -> {
            seenBullets.clear();
            constructProgress.clear();
            constructProgressNext.clear();
        });

        Events.on(BlockBuildEndEvent.class, e -> {
            if(e.tile == null) return;
            if(e.team == Team.crux) return;

            // both construction and deconstruction finishing make the same noise
            emit(e.tile.worldx(), e.tile.worldy(), 20f * tilesize, 0.2f);
        });


        Events.run(Trigger.update, () -> {
            if(!state.isGame() || state.isPaused()) return;

            // ---- bullet noise ----
            for(Bullet b : Groups.bullet){
                if(b == null || !b.isAdded()) continue;
                if(!seenBullets.add(b.id)) continue;
                if(b.damage <= 0f) continue;

                float pow = (float)Math.pow(b.damage, 0.66);
                float range = Math.max(minBulletRangeTiles * tilesize, b.type.range + pow);
                float strength = pow / 20f;

                if(b.team == Team.crux){
                    emitCrux(b.x, b.y, range, strength);
                }else{
                    emit(b.x, b.y, range, strength);
                }
            }

            if(cleanup.get(300f)){
                tmpAlive.clear();
                for(Bullet b : Groups.bullet) tmpAlive.add(b.id);
                seenBullets.clear();
                seenBullets.addAll(tmpAlive);
            }

            // ---- building noise ----
            if(buildingTimer.get(buildingScanInterval)){
                scanBuildings();
            }
        });

        Log.info("[Noise] started");
    }

    /** Building noise uses the regular {@link #emit} path: same priority as bullet/unit noise. */
    void scanBuildings(){
        for(Building b : Groups.build){
            if(b == null || !b.isValid()) continue;
            if(b.team == Team.crux) continue;

            var block = b.block;

            if(b instanceof ConstructBlock.ConstructBuild cb){
                // active construction/deconstruction site: noisy while progress is moving
                float last = constructProgress.get(b.id, -1f);
                if(!Mathf.equal(last, cb.progress)){
                    emit(b.x, b.y, 7f * tilesize, 0.2f);
                }
                constructProgressNext.put(b.id, cb.progress);
            }

            else if(block instanceof Reconstructor){
                if(b.getPayload() != null && b.efficiency > 0){
                    emit(b.x, b.y, 15f * tilesize, 0.2f);
                }
            }else if(block instanceof UnitFactory){
                if(b.efficiency > 0 && ((UnitFactory.UnitFactoryBuild)b).currentPlan >= 0){
                    emit(b.x, b.y, 15f * tilesize, 0.2f);
                }
            }

            else if(block instanceof GenericCrafter || block instanceof PowerGenerator){
                // only noisy if actually consuming something (burning fuel, processing inputs)
                if(b.efficiency > 0 && block.hasConsumers && block.consumers.length > 0){
                    emit(b.x, b.y, 15f * tilesize, 0.2f);
                }
            }

            else if(block instanceof Conveyor || block instanceof Duct
                || block instanceof Router  || block instanceof Junction
                || block instanceof ItemBridge
                || block instanceof PayloadConveyor){

                emit(b.x, b.y, 6f * tilesize, 0.1f);
            }

            else if(block instanceof MendProjector || block instanceof OverdriveProjector){
                if(b.efficiency > 0){
                    emit(b.x, b.y, 7f * tilesize, 0.2f);
                }
            }
        }

        // swap maps: entries for removed/finished construct builds are dropped automatically
        IntFloatMap tmp = constructProgress;
        constructProgress = constructProgressNext;
        constructProgressNext = tmp;
        constructProgressNext.clear();
    }

    /** Emit an enemy noise at (x,y). Every Crux unit within range gets strength added to aggro. */
    public static void emit(float x, float y, float range, float strength){
        if(range <= 0f || strength <= 0f) return;
        float r2 = range * range;

        Units.nearby(x - range, y - range, range * 2f, range * 2f, u -> {
            if(u != null && u.isValid() && u.controller() instanceof CruxAIController ai){
                if(Mathf.dst2(u.x, u.y, x, y) <= r2){
                    ai.hear(x, y, strength);
                }
            }
        });

        if(CruxAIController.debug){
            Color color = Tmp.c1.set(Color.orange).lerp(Color.red, Mathf.clamp(strength)).cpy();
            Call.effect(Fx.colorTrail, x, y, range, color);
            Call.label("[orange]noise[] " + Strings.fixed(strength, 2), 0.6f, x, y);
        }
    }

    /** Emit crux-originated noise. Ignored by units with aggro; investigate-only for idle units. */
    public static void emitCrux(float x, float y, float range, float strength){
        if(range <= 0f || strength <= 0f) return;
        float r2 = range * range;

        Units.nearby(x - range, y - range, range * 2f, range * 2f, u -> {
            if(u != null && u.isValid() && u.controller() instanceof CruxAIController ai){
                if(Mathf.dst2(u.x, u.y, x, y) <= r2){
                    ai.hearCrux(x, y, strength);
                }
            }
        });

        if(CruxAIController.debug){
            Call.effect(Fx.colorTrail, x, y, range, Color.gray);
            Call.label("[gray]crux noise[] " + Strings.fixed(strength, 2), 0.6f, x, y);
        }
    }
}