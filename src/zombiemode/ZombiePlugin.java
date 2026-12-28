package zombiemode;

import arc.func.Cons2;
import arc.math.Mathf;
import arc.graphics.Color;
import arc.*;
import arc.struct.*;
import arc.util.*;
import arc.util.serialization.*;
import mindustry.*;
import mindustry.content.*;
import mindustry.game.*;
import mindustry.game.EventType.*;
import mindustry.gen.*;
import mindustry.maps.Map;
import mindustry.maps.MapException;
import mindustry.mod.*;
import mindustry.net.Administration.*;
import mindustry.net.Net;
import mindustry.net.NetConnection;
import mindustry.net.Packets;
import mindustry.server.ServerControl;
import mindustry.world.blocks.storage.*;

import arc.files.Fi;
import zombiemode.core.*;
import zombiemode.items.*;
import zombiemode.patches.*;
import zombiemode.ai.*;
import zombiemode.ui.*;

import static mindustry.Vars.*;

import java.lang.reflect.Field;

public class ZombiePlugin extends Plugin{

    public static final String debugKey = "zombiemode-debug";

    PlayerUnitSystem playerUnits;
    TeamSystem teams;
    StormSystem storm;
    BuildSystem buildSystem;
    EquipmentStore equipmentStore;
    AssetPatchLoader assetPatchLoader;
    PlayerItemSystem itemSystem;
    InventoryMenu inventoryMenu;
    ItemShopSystem itemShopSystem;
    ColouringSystem colouringSystem;

    public Crux crux;
    public Hud hud;

    public static final long connectGraceMs = 7000;
    private volatile boolean mapReloading = true;
    private volatile long connectGateUntil = 0L;
    private static final long connectPollMs = 250L;
    private Cons2<NetConnection, Object> vanillaConnectHandler;

    @Override
    public void init(){
        Log.info("the zombies are coming");

        teams = new TeamSystem();
        teams.start();
        new MapRotator().start();
        new ChunkStreamer().start();
        crux = new Crux();
        hud = new Hud(crux);
        crux.start();
        hud.start();
        buildSystem = new BuildSystem();
        buildSystem.start();
        new Noise().start();
        PatchInstaller.register();
        new FastTravelSystem().start();
        
        CruxDrops.init();

        Lang.load();

        playerUnits = new PlayerUnitSystem(crux,teams);
        playerUnits.start();

        Fi configBaseDir = Vars.dataDirectory != null ? Vars.dataDirectory : new Fi("config");
        Fi alphyDir = configBaseDir.child("alphystuff");
        try{
            new ColouringAssets(configBaseDir).generate();
        }catch(Throwable ex){
            Log.err("[ZombiePlugin] ColouringAssets generation failed; continuing without newly generated colouring assets.", ex);
        }
        assetPatchLoader = new AssetPatchLoader(configBaseDir);
        assetPatchLoader.reloadGeneratedAssets();
        UiSpriteSync.init(configBaseDir);

        equipmentStore = new EquipmentStore();
        itemSystem = new PlayerItemSystem(alphyDir, equipmentStore, buildSystem);
        itemSystem.start();
        new FlyingTerrainGuard(itemSystem.getWorldLogicManager()).start();
        inventoryMenu = new InventoryMenu(itemSystem);
        itemShopSystem = new ItemShopSystem(itemSystem, buildSystem, playerUnits);
        itemShopSystem.start();
        colouringSystem = new ColouringSystem(configBaseDir, itemSystem, playerUnits);
        colouringSystem.start();

        storm = new StormSystem(playerUnits, crux);
        storm.start();

        installConnectGate();

        Events.on(ServerLoadEvent.class, e -> autoHost());


        Events.on(WorldLoadEvent.class, e -> {
            openConnectGateAfterGrace();
            Timer.schedule(() -> {
                Vars.state.rules.unitCap = 99;
                Vars.state.rules.waves = false;
                Vars.state.rules.unitBuildSpeedMultiplier = 0.2f;
                state.rules.fog = true;
                state.rules.infiniteResources = false;
                state.rules.derelictRepair = false;
                state.rules.logicUnitControl = false;
                state.rules.deconstructRefundMultiplier = 1;

                Call.setMapArea(0,10,99999,99999);

                if(Core.settings.getBool(debugKey, false)){
                    state.rules.infiniteResources = true;
                    state.rules.fog = false;
                }
                Call.setRules(Vars.state.rules);
            }, 5);
        });



        Events.on(GameOverEvent.class, e -> {
            closeConnectGate();

            Timer.schedule(new Timer.Task(){
                int remaining = 120; 

                @Override
                public void run(){
                    if(remaining-- <= 0){
                        cancel();
                        return;
                    }

                    Groups.player.each(p -> {
                        Unit u = p.unit();
                        if(u != null && !u.dead() && p.con != null){
                            Call.setCameraPosition(p.con, u.x, u.y);
                        }
                    });
                }
            }, 0f, 1f / 60f);
        });

        Vars.netServer.admins.addChatFilter((player, text) -> text.replace("heck", "h*ck"));
    }

    void autoHost(){
        if(state.isGame()) return;

        Map map = maps.customMaps().any() ? maps.customMaps().random() : maps.all().random();

        if(map == null){
            Log.err("[ZombiePlugin] no maps available to host.");
            return;
        }

        try{
            Gamemode mode = Gamemode.survival;

            logic.reset();
            world.loadMap(map, map.applyRules(mode));
            state.rules = map.applyRules(mode);
            state.rules.canGameOver = false;
            logic.play();
            netServer.openServer();

            Log.info("[ZombiePlugin] auto-hosted map '@'.", map.plainName());
        }catch(MapException e){
            Log.err("[ZombiePlugin] failed to host @: @", e.map.plainName(), e.getMessage());
        }
    }

    @Override
    public void registerServerCommands(CommandHandler handler){

        // *** STATIC call — no instance needed at registration time ***
        StormSystem.registerServerCommands(handler);
        if(itemShopSystem != null) itemShopSystem.registerServerCommands(handler);

        handler.register("langreload", "Re-scan the locale folder.", args -> Lang.reload());

        handler.register("debug", "<on/off>", "Toggle debug mode (infinite resources, fog off). Persists across restarts.", args -> {
            boolean on = args[0].equalsIgnoreCase("on");
            if(!on && !args[0].equalsIgnoreCase("off")){
                Log.info("Usage: debug <on/off>");
                return;
            }

            Core.settings.put(debugKey, on);
            Core.settings.forceSave();

            if(state.isGame()){
                if(on){
                    state.rules.infiniteResources = true;
                    state.rules.fog = false;
                }else{
                    state.rules.infiniteResources = false;
                    state.rules.fog = true;
                }
                Call.setRules(state.rules);
            }

            Log.info("Debug mode: @", on ? "ON" : "OFF");
        });

        handler.register("debugai", "<on/off>", "Toggle Crux AI debug visuals.", args -> {
            boolean on = args[0].equalsIgnoreCase("on");
            if(!on && !args[0].equalsIgnoreCase("off")){
                Log.info("Usage: debugai <on/off>");
                return;
            }

            CruxAIController.debug = on;
            Log.info("Crux AI debug: @", on ? "ON" : "OFF");
        });

        handler.register("cruxlevel", "<level>", "Set the crux level, will upgrade/downgrade unloaded units", args -> {
            int lvl = Strings.parseInt(args[0], -1);

            if(lvl < 1 || lvl > CruxLevels.maxLevel()){
                Log.err("Level must be between 1 and @.", CruxLevels.maxLevel());
                return;
            }

            crux.setLevel(lvl);
            Log.info("Crux level is now @.", crux.level());
        });

        handler.register("setunit", "<player> <unit_name>", "Change a player's unit by internal name.", args -> {
            mindustry.gen.Player target = mindustry.gen.Groups.player.find(p -> p.name.equalsIgnoreCase(args[0]) || p.name.contains(args[0]));

            if(target == null){
                arc.util.Log.err("Player '@' not found.", args[0]);
                return;
            }

            mindustry.type.UnitType type = mindustry.Vars.content.unit(args[1]);

            if(type == null){
                arc.util.Log.err("Unit '@' not found in the content registry.", args[1]);
                return;
            }

            mindustry.gen.Unit newUnit = type.create(target.team());
            newUnit.set(target.x, target.y);
            newUnit.rotation = target.unit() != null ? target.unit().rotation : 0f;
            newUnit.add();

            target.unit(newUnit);

            arc.util.Log.info("Successfully set @'s unit to @.", target.name, args[1]);
        });
    }

    @Override
    public void registerClientCommands(CommandHandler handler){
        playerUnits.registerCommands(handler);
        teams.registerCommands(handler);
        if(inventoryMenu != null) inventoryMenu.registerCommands(handler);

        handler.<Player>register("reply", "<text...>", "A simple ping command that echoes a player's text.", (args, player) -> {
            player.sendMessage("You said: [accent] " + args[0]);
        });

        handler.<Player>register("whisper", "<player> <text...>", "Whisper text to another player.", (args, player) -> {
            Player other = Groups.player.find(p -> p.name.equalsIgnoreCase(args[0]));
            if(other == null){
                player.sendMessage("[scarlet]No player by that name found!");
                return;
            }
            other.sendMessage("[lightgray](whisper) " + player.name + ":[] " + args[1]);
        });

        handler.<Player>register("suicide", "Commit suicide, sometimes faster than finding a crux unit to die to", (args, player) -> {
            Unit unit = player.unit();

            if(unit == null || unit.dead()){
                player.sendMessage("[scarlet]You have no unit to sacrifice.");
                return;
            }

            String[] lastWords = {
                "[gray]i don't have another fight left in me.",
                "[slate]i've been running on nothing for a while now.",
                "[lightgray]i think i was done long before this moment.",
                "[gray]there's nothing dramatic about this. i'm just tired.",
                "[slate]i kept going because i thought it would get easier.",
                "[lightgray]i'm not angry. i'm not sad. i'm just finished.",
                "[gray]i gave everything i had. it wasn't enough.",
                "[slate]some people burn out. i just went quiet.",
                "[lightgray]i stopped feeling the hits a long time ago.",
                "[gray]i don't want to fight anymore. that's all.",
                "[slate]it's not that i lost. i just stopped wanting to win.",
                "[lightgray]i held on as long as i could. i promise i did.",
                "[gray]the tiredness got into my bones and never left.",
                "[slate]i've been on borrowed time and we both know it.",
                "[lightgray]i carried it until my hands gave out.",
                "[gray]i don't remember when it stopped being worth it.",
                "[slate]there's a kind of peace in not trying anymore.",
                "[lightgray]i just want to rest. really, truly rest.",
                "[gray]every step forward felt heavier than the last.",
                "[slate]i wasn't built to last this long.",
                "[lightgray]this was always how it was going to end.",
                "[gray]i've made my peace with this.",
                "[slate]some endings don't need an audience.",
                "[lightgray]there's no version of this where i make it out.",
                "[gray]i've known for a while. i just wasn't ready to say it.",
                "[slate]the outcome was decided before i got here.",
                "[lightgray]i'm not giving up. i'm letting go. there's a difference.",
                "[gray]i stopped pretending things would change.",
                "[slate]i've said goodbye in my head a hundred times already.",
                "[lightgray]the writing was on the wall. i just kept walking past it.",
                "[gray]acceptance is quieter than i thought it would be.",
                "[slate]i fought the inevitable for as long as i could.",
                "[lightgray]there's nothing left to postpone.",
                "[gray]this isn't a decision. it's an arrival.",
                "[slate]i ran out of reasons to stay, one by one.",
                "[lightgray]i've been standing at this edge longer than you know.",
                "[gray]it doesn't feel like falling. it feels like exhaling.",
                "[slate]i think a part of me left a long time ago.",
                "[lightgray]i've already grieved myself. this is just the formality.",
                "[gray]i'm not scared anymore. that's how i know.",
                "[slate]i wonder if anyone will notice the silence.",
                "[lightgray]i kept waiting for someone to ask if i was okay.",
                "[gray]it's hard to keep going when no one's walking with you.",
                "[slate]i was surrounded by people and completely alone.",
                "[lightgray]the loneliest thing is needing help and staying quiet.",
                "[gray]i think i forgot what it feels like to be seen.",
                "[slate]everyone was so busy. i didn't want to be a burden.",
                "[lightgray]i smiled so much my face forgot how to ask for help.",
                "[gray]there's a crowd out there and none of them are looking.",
                "[slate]i stopped reaching out when my hands came back empty.",
                "[lightgray]i built walls to protect myself and they became my prison.",
                "[gray]when did everyone become strangers.",
                "[slate]i was always the one who checked in. no one checked on me.",
                "[lightgray]i think the silence between us said everything.",
                "[gray]they'll say they didn't see it coming. they weren't looking.",
                "[slate]i needed someone to stay. just once.",
                "[lightgray]the distance between us grew and neither of us closed it.",
                "[gray]i've been talking to myself for so long i forgot the difference.",
                "[slate]even in a team, i was always solo.",
                "[lightgray]i think i just wanted to matter to someone.",
                "[gray]the world is beautiful. i just can't feel it anymore.",
                "[slate]i used to love the sound of rain.",
                "[lightgray]i had so many plans. they feel like someone else's now.",
                "[gray]there was a version of me that was happy. i miss him.",
                "[slate]i keep remembering how things used to feel.",
                "[lightgray]i'm mourning someone who's still breathing.",
                "[gray]the colors faded so slowly i didn't notice until everything was grey.",
                "[slate]i lost something i can't name and i can't get it back.",
                "[lightgray]it's strange to miss a feeling you can't describe.",
                "[gray]i think the saddest thing is that i saw it coming.",
                "[slate]i remember laughing. i just can't remember how.",
                "[lightgray]even the good memories hurt now.",
                "[gray]i'm not who i was and i can't find who i'm supposed to be.",
                "[slate]i think the worst part is how ordinary this sadness feels.",
                "[lightgray]there was warmth here once. i felt it.",
                "[gray]i keep reaching for something that isn't there anymore.",
                "[slate]somewhere along the way, the music stopped.",
                "[lightgray]it doesn't hurt sharply. it hurts slowly, like weather.",
                "[gray]i wish i could go back to before i understood.",
                "[slate]i'm homesick for a place that doesn't exist anymore.",
                "[lightgray]i wonder if i ever really tried or just told myself i did.",
                "[gray]i spent so long surviving i forgot to live.",
                "[slate]i was so afraid of failing that i never started.",
                "[lightgray]i think i've been apologizing for existing.",
                "[gray]i held myself to a standard no one asked for.",
                "[slate]i kept fixing everything except myself.",
                "[lightgray]i gave people the version of me they wanted. now there's nothing left.",
                "[gray]i don't know who i am without the weight.",
                "[slate]i confused being needed with being loved.",
                "[lightgray]i was always better at helping others than helping myself.",
                "[gray]i think i was afraid of who i'd be if i stopped.",
                "[slate]i've been performing strength for so long i forgot i was breaking.",
                "[lightgray]i don't blame anyone. that's what makes it harder.",
                "[gray]maybe i expected too much from a world that owes me nothing.",
                "[slate]i wish i had been kinder to myself.",
                "[lightgray]i was drowning and i kept telling everyone i could swim.",
                "[gray]i made myself small so i wouldn't inconvenience anyone.",
                "[slate]i think i've been running from myself this whole time.",
                "[lightgray]i put everyone first until there was no one left. not even me.",
                "[gray]i spent my whole life becoming someone i don't recognize.",
                "[slate]this is the quietest decision i've ever made.",
                "[lightgray]i'm not running away. i'm just not running anymore.",
                "[gray]there's nothing left to prove.",
                "[slate]i hope the next version of this goes better for someone.",
                "[lightgray]let me go gently. that's all i ask.",
                "[gray]i don't need anyone to understand. just to remember.",
                "[slate]the ending isn't always loud. sometimes it's just a breath.",
                "[lightgray]i'm putting it all down now.",
                "[gray]i hope wherever this leads, it's warm.",
                "[slate]i've carried this long enough.",
                "[lightgray]there's a kind of grace in knowing when to stop.",
                "[gray]i'm choosing stillness.",
                "[slate]don't look for meaning in this. there isn't always one.",
                "[lightgray]i wanted more time. but not like this.",
                "[gray]i hope the next morning is kinder than this one.",
                "[slate]let this be the last heavy thing.",
                "[lightgray]i'm stepping out of the story now.",
                "[gray]the page ends mid-sentence and that's okay.",
                "[slate]i didn't lose my way. the road just ended.",
                "[lightgray]i'm finally listening to the part of me that said stop.",
                "[gray]there's so much i never said.",
                "[slate]i wrote letters i'll never send.",
                "[lightgray]i hope they know. even if i never told them.",
                "[gray]the words were always there. the courage wasn't.",
                "[slate]i practiced the conversation a thousand times. never once out loud.",
                "[lightgray]some things are too heavy for language.",
                "[gray]i wanted to explain but i don't have the vocabulary for this kind of pain.",
                "[slate]if they ask why, tell them i couldn't answer that either.",
                "[lightgray]i didn't say goodbye because i didn't know how.",
                "[gray]everything i wanted to say is stuck somewhere between my chest and my throat.",
                "[slate]i hope my silence speaks louder than i ever could.",
                "[lightgray]there aren't enough words for this. trust me, i looked.",
                "[gray]tell them it wasn't their fault. please.",
                "[slate]i bit my tongue so many times it forgot how to speak.",
                "[lightgray]i kept a lot inside. it kept me up at night.",
                "[gray]the things left unsaid weigh more than the things that were.",
                "[slate]i swallowed every cry for help until it became part of me.",
                "[lightgray]i owe someone an apology i'll never get to give.",
                "[gray]there's a conversation i needed that never happened.",
                "[slate]i hope the silence after me is gentler than the silence before.",
                "[lightgray]i kept a small light going. the wind finally got it.",
                "[gray]i believed things would get better. i believed it for so long.",
                "[slate]hope is a muscle and mine finally gave out.",
                "[lightgray]i waited for the turn. it never came.",
                "[gray]i tried optimism. it felt like lying.",
                "[slate]i kept planting seeds in soil that gave nothing back.",
                "[lightgray]i wanted one good day. just one would have been enough.",
                "[gray]i held onto maybe until my fingers went numb.",
                "[slate]the hardest part was believing and being wrong every time.",
                "[lightgray]i looked for a reason to stay. i really did.",
                "[gray]tomorrow stopped meaning anything.",
                "[slate]i was waiting for something that was never coming.",
                "[lightgray]every sunrise felt like a dare i couldn't take.",
                "[gray]i kept the faith long after the faith left me.",
                "[slate]even the smallest light needs something to burn.",
                "[lightgray]i promised myself one more day, too many times.",
                "[gray]the future used to excite me. now it just exhausts me.",
                "[slate]i stopped wishing on things that can't hear me.",
                "[lightgray]the last spark went out and i didn't even feel it go.",
                "[gray]i tried. god, i tried.",
                "[slate]don't make this into something it isn't. i'm just done.",
                "[lightgray]there's no fanfare. there's just this.",
                "[gray]it ends the way it started. quietly, and without permission.",
                "[slate]i'd rather fade than shatter.",
                "[lightgray]this is the softest way i know how to leave.",
                "[gray]no last stand. no final charge. just me, putting it down.",
                "[slate]i don't want to be remembered for this part.",
                "[lightgray]let me disappear between the seconds.",
                "[gray]the exit was always here. i just wasn't looking.",
                "[slate]this isn't a cry for help. this is a sigh.",
                "[lightgray]i'll be the pause between two breaths.",
                "[gray]let me leave the way snow leaves. slowly, then all at once.",
                "[slate]i don't want a monument. just a moment of quiet.",
                "[lightgray]think of it as returning something borrowed.",
                "[gray]i was only passing through.",
                "[slate]the door was always open. i just finally walked through it.",
                "[lightgray]no echo. no footprint. just absence.",
                "[gray]i slipped away the moment you weren't watching.",
                "[slate]some people leave rooms and no one notices.",
                "[lightgray]this is the last quiet thing i'll ever do."
            };

            String line = lastWords[Mathf.random(lastWords.length - 1)];

            final float x = unit.x, y = unit.y;
            final Team team = unit.team();

            Call.label(line, 5f, x, y + 12f);

            unit.apply(StatusEffects.unmoving, 99999f * 60f);

            player.sendMessage("[lightgray]The bomb has been planted.");

            Timer.schedule(() -> {
                if(unit == null || unit.dead() || !unit.isValid()) return;

                float ux = unit.x, uy = unit.y;

                Call.effect(Fx.dynamicExplosion, ux, uy, 30f, Color.orange);
                Call.effect(Fx.massiveExplosion, ux, uy, 30f, Color.white);
                unit.kill();
            }, 5f);
        });
    }

    @SuppressWarnings("unchecked")
    void installConnectGate(){
        try{
            Field f = Net.class.getDeclaredField("serverListeners");
            f.setAccessible(true);
            ObjectMap<Class<?>, Cons2<NetConnection, Object>> listeners =
                (ObjectMap<Class<?>, Cons2<NetConnection, Object>>)f.get(Vars.net);

            vanillaConnectHandler = listeners.get(Packets.ConnectPacket.class);

            if(vanillaConnectHandler == null){
                Log.err("[ZombiePlugin] vanilla ConnectPacket handler not found, gate disabled.");
                return;
            }

            Vars.net.handleServer(Packets.ConnectPacket.class, (con, packet) -> {
                long remaining = connectGateRemaining();

                if(remaining <= 0L && state.isGame()){
                    vanillaConnectHandler.get(con, packet);
                    return;
                }

                Log.info("[ZombiePlugin] holding connection from @.", con.address);
                passConnectWhenReady(con, packet);
            });
        }catch(Exception ex){
            Log.err("[ZombiePlugin] failed to install connect gate", ex);
        }
    }
    void closeConnectGate(){
        mapReloading = true;
    }

    void openConnectGateAfterGrace(){
        mapReloading = false;
        connectGateUntil = Math.max(connectGateUntil, Time.millis() + connectGraceMs);
    }

    long connectGateRemaining(){
        if(mapReloading) return connectPollMs;
        return Math.max(0L, connectGateUntil - Time.millis());
    }

    void passConnectWhenReady(NetConnection con, Object packet){
        long remaining = connectGateRemaining();

        if(remaining <= 0L && state.isGame()){
            vanillaConnectHandler.get(con, packet);
            return;
        }

        long delay = remaining > 0L ? remaining : connectPollMs;

        Timer.schedule(() -> {
            if(con.isConnected()){
                passConnectWhenReady(con, packet);
            }
        }, delay / 1000f);
    }
}