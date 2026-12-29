package zombiemode.core;

import arc.*;
import arc.math.*;
import arc.math.geom.Point2;
import arc.struct.*;
import arc.util.*;
import mindustry.content.*;
import mindustry.game.EventType.*;
import mindustry.gen.*;
import mindustry.world.*;
import mindustry.world.blocks.distribution.*;
import mindustry.world.blocks.logic.*;

import static mindustry.Vars.*;

public class MapRotator{

    static final boolean logRotation = true;
    /** Reentrancy guard for the WorldLoadEvent we re-fire. */
    static boolean rotating = false;

    public void start(){
        Events.on(WorldLoadEvent.class, e -> {
            if(rotating) return;
            if(world.tiles == null || world.width() <= 0 || world.height() <= 0) return;
            rotate(Mathf.random(1, 3));
        });

        Log.info("[MapRotator] started");
    }

    static void rotate(int turns){
        turns = Mathf.mod(turns, 4);
        if(turns == 0) return;

        Tiles old = world.tiles;
        int oldW = old.width, oldH = old.height;
        int newW = (turns % 2 == 1) ? oldH : oldW;
        int newH = (turns % 2 == 1) ? oldW : oldH;

        //snapshot each building exactly once, from its canonical tile
        Seq<Building> builds = new Seq<>();
        for(Tile t : old){
            if(t.build != null && t.build.tile == t){
                builds.add(t.build);
            }
        }

        //suppress changed()/recache side effects, like the vanilla loader does
        world.setGenerating(true);
        try{
            //pass 1: bare tiles. NEVER pass a building block to the Tile
            //constructor - it spawns a fresh empty Building via changeBuild().
            Tiles rotated = new Tiles(newW, newH);
            for(Tile t : old){
                int nx = rx(t.x, t.y, oldW, oldH, turns);
                int ny = ry(t.x, t.y, oldW, oldH, turns);
                Block wall = t.block().hasBuilding() ? Blocks.air : t.block();
                rotated.set(nx, ny, new Tile(nx, ny, t.floor(), t.overlay(), wall));
            }

            //swap BEFORE placing buildings so setBlock links against new tiles
            world.tiles = rotated;

            //pass 2: re-attach the ORIGINAL buildings at rotated centers.
            for(Building b : builds){
                int s = b.block.size;
                //old footprint corners
                int mx = b.tile.x - (s - 1) / 2, my = b.tile.y - (s - 1) / 2;
                int Mx = mx + s - 1, My = my + s - 1;
                //rotated footprint min corner -> new canonical tile
                int ax = rx(mx, my, oldW, oldH, turns), ay = ry(mx, my, oldW, oldH, turns);
                int bx = rx(Mx, My, oldW, oldH, turns), by = ry(Mx, My, oldW, oldH, turns);
                int cx = Math.min(ax, bx) + (s - 1) / 2;
                int cy = Math.min(ay, by) + (s - 1) / 2;

                Tile center = world.tile(cx, cy);
                if(center == null) continue;

                int rot = b.block.rotate ? (b.rotation + turns) % 4 : b.rotation;
                //reuses the exact same Building instance: code/items/health survive
                center.setBlock(b.block, b.team, rot, () -> b);
            }

            //pass 3: remap position-based links now that everything is placed
            for(Building b : builds){
                if(b.power != null){
                    IntSeq links = b.power.links;
                    for(int i = 0; i < links.size; i++){
                        links.set(i, remapPos(links.get(i), oldW, oldH, turns));
                    }
                }
                if(b instanceof LogicBlock.LogicBuild lb){
                    for(LogicBlock.LogicLink link : lb.links){
                        int nx = rx(link.x, link.y, oldW, oldH, turns);
                        int ny = ry(link.x, link.y, oldW, oldH, turns);
                        //snap to the linked building's new canonical tile
                        Building target = world.build(nx, ny);
                        link.x = target != null ? target.tileX() : nx;
                        link.y = target != null ? target.tileY() : ny;
                    }
                }
                if(b instanceof ItemBridge.ItemBridgeBuild ib && ib.link != -1){
                    ib.link = remapPos(ib.link, oldW, oldH, turns);
                }
                if(b instanceof MassDriver.MassDriverBuild md && md.link != -1){
                    md.link = remapPos(md.link, oldW, oldH, turns);
                }
            }

            //rebuild proximity/power graphs once everything is final
            for(Building b : builds){
                b.updateProximity();
            }

            rotateUnits(oldW, oldH, turns);
        }finally{
            world.setGenerating(false);
        }

        //let vanilla rebuild indexer/pathfinder/spawner/fog for the new geometry
        rotating = true;
        try{
            Events.fire(new WorldLoadEvent());
        }finally{
            rotating = false;
        }

        if(logRotation){
            Log.info("[MapRotator] rotated @ degrees. New size: @x@", turns * 90, newW, newH);
        }
    }

    static int rx(int x, int y, int w, int h, int turns){
        return switch(turns){
            case 1 -> h - 1 - y;
            case 2 -> w - 1 - x;
            default -> y;
        };
    }

    static int ry(int x, int y, int w, int h, int turns){
        return switch(turns){
            case 1 -> x;
            case 2 -> h - 1 - y;
            default -> w - 1 - x;
        };
    }

    static int remapPos(int pos, int w, int h, int turns){
        int x = Point2.x(pos), y = Point2.y(pos);
        int nx = rx(x, y, w, h, turns), ny = ry(x, y, w, h, turns);
        Building target = world.build(nx, ny);
        return target != null ? target.pos() : Point2.pack(nx, ny);
    }

    static void rotateUnits(int oldW, int oldH, int turns){
        //last tile CENTER, not map edge - your old version was off by one tile
        float mw = (oldW - 1) * tilesize, mh = (oldH - 1) * tilesize;

        for(Unit u : Groups.unit){
            float x = u.x, y = u.y;
            switch(turns){
                case 1 -> u.set(mh - y, x);
                case 2 -> u.set(mw - x, mh - y);
                case 3 -> u.set(y, mw - x);
            }
            u.rotation = Mathf.mod(u.rotation + turns * 90f, 360f);
        }
    }
}