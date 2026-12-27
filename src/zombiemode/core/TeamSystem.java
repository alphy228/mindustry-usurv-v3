package zombiemode.core;

import arc.*;
import arc.math.geom.*;
import arc.struct.*;
import arc.util.*;
import mindustry.game.*;
import mindustry.game.EventType.*;
import mindustry.gen.*;
import mindustry.ui.*;

import static mindustry.Vars.*;

/**
 * Per-player team ownership + squad mechanics.
 *
 * - Every player spawns on a random UNUSED team with id > 10.
 * - If every id is taken, recycling priority:
 *     #1 used teams with no connected players AND no units
 *     #2 used teams with no connected players, longest in that state
 *   Recycled teams are wiped first (buildings -> derelict, units removed,
 *   stale uuid assignments purged so a rejoiner gets a fresh team instead
 *   of someone else's).
 * - /invite-team <player>: menu-based accept. On accept, ALL buildings and
 *   units of the joiner's old (solo) team convert to the inviter's team.
 *   The first successful invite makes the inviter the team leader.
 * - /leave-team: the leaver gets a fresh team and takes NOTHING - buildings
 *   always stay with the remaining (bigger) part of the team. If the leader
 *   leaves, leadership passes to the earliest-joined remaining member.
 *   Everyone on the old team is notified, and the leaver's position is
 *   private-messaged to the old team every 30s for 5 minutes.
 */
public class TeamSystem{

    static final int minTeamId = 11;
    static final long inviteExpiryMillis = 60_000;
    static final long revealDurationMillis = 5 * 60_000;
    static final long revealIntervalMillis = 30_000;
    static final float upkeepIntervalTicks = 60f;

    static final String bugMessage =
        "[scarlet]what the fuck is going on i cant find a team for you, you probably should bug report this";

    static class Invite{
        String inviterUuid, inviterName;
        long expiresAt;
    }

    static class Reveal{
        String uuid, name;
        Team toTeam;
        long until;
        long lastSent;
    }

    /** uuid -> team. Survives rejoins within a session. */
    final ObjectMap<String, Team> assigned = new ObjectMap<>();
    /** team -> member uuids in JOIN ORDER (index 0 = earliest). */
    final ObjectMap<Team, Seq<String>> members = new ObjectMap<>();
    /** team -> leader uuid (set by the first successful invite). */
    final ObjectMap<Team, String> leaders = new ObjectMap<>();
    /** team -> millis since the last connected player on it vanished. */
    final ObjectMap<Team, Long> emptySince = new ObjectMap<>();
    /** invited uuid -> pending invite. */
    final ObjectMap<String, Invite> invites = new ObjectMap<>();
    final Seq<Reveal> reveals = new Seq<>();
    final Interval timer = new Interval(1);

    int menuInvite;

    public void start(){
        menuInvite = Menus.registerMenu((player, option) -> {
            Invite inv = invites.get(player.uuid());
            if(inv == null) return;

            if(option == 0){
                invites.remove(player.uuid());
                accept(player, inv);
            }else if(option == 1){
                invites.remove(player.uuid());
                notifyInviter(inv, "[scarlet]" + player.name + "[scarlet] declined your invite.");
            }
            //option 2 / closed: keep the invite pending until it expires
        });

        Events.on(WorldLoadEvent.class, e -> {
            assigned.clear();
            members.clear();
            leaders.clear();
            emptySince.clear();
            invites.clear();
            reveals.clear();
        });

        Events.on(PlayerJoin.class, e -> {
            Player p = e.player;
            Team t = assigned.get(p.uuid());

            if(t != null && memberSeq(t).contains(p.uuid())){
                //session rejoin: restore their team
                p.team(t);
                emptySince.remove(t);
                return;
            }

            assignFreshTeam(p);
        });

        Events.on(PlayerLeave.class, e -> {
            invites.remove(e.player.uuid());
            markEmptyIfDeserted(assigned.get(e.player.uuid()));
        });

        Events.run(Trigger.update, () -> {
            if(!state.isGame()) return;
            if(!timer.get(upkeepIntervalTicks)) return;

            //lazily record emptiness for every tracked team
            for(Team t : members.keys()) markEmptyIfDeserted(t);

            updateReveals();
        });

        Log.info("[TeamSystem] started");
    }

    public void registerCommands(CommandHandler handler){
        handler.<Player>register("invite", "<player...>", "Invite a player to your team.", (args, player) -> {
            Player target = findPlayer(args[0]);
            if(target == null){
                player.sendMessage("[scarlet]No player named [white]" + args[0] + "[scarlet] found.");
                return;
            }
            if(target == player){
                player.sendMessage("[scarlet]You can't invite yourself.");
                return;
            }
            if(assigned.get(target.uuid()) == assigned.get(player.uuid()) && assigned.get(player.uuid()) != null){
                player.sendMessage("[scarlet]That player is already on your team.");
                return;
            }

            Invite existing = invites.get(target.uuid());
            if(existing != null && existing.inviterUuid.equals(player.uuid())
                && Time.millis() < existing.expiresAt){
                player.sendMessage("[scarlet]You already have a pending invite to that player.");
                return;
            }

            Invite inv = new Invite();
            inv.inviterUuid = player.uuid();
            inv.inviterName = player.name;
            inv.expiresAt = Time.millis() + inviteExpiryMillis;
            invites.put(target.uuid(), inv);

            player.sendMessage("[accent]Invite sent to [white]" + target.name + "[accent].");

            //no popup: a chat message the target reviews on THEIR terms via /view
            target.sendMessage("[accent]" + player.name + "[accent] invited you to their team.\n"
                + "Type [white]/view[] to review it. Expires in 60 seconds.");
        });

        handler.<Player>register("view", "Review your pending team invite.", (args, player) -> {
            Invite inv = invites.get(player.uuid());

            if(inv == null){
                player.sendMessage("[scarlet]You have no pending invite.");
                return;
            }

            if(Time.millis() > inv.expiresAt){
                invites.remove(player.uuid());
                player.sendMessage("[scarlet]That invite expired.");
                return;
            }

            //player-initiated: they typed /view, so this menu can't ambush a click
            Call.menu(player.con, menuInvite, "[accent]Team invite",
                inv.inviterName + "[white] invited you to their team.\n\n"
                + "[lightgray]Joining converts ALL your buildings to their team.[]",
                new String[][]{{"[lime]Accept"}, {"[scarlet]Decline"}, {"[gray]Decide later"}});
        });

        handler.<Player>register("leave-team", "Leave your current team (you wont keep ownership over buildings).", (args, player) -> {
            Team old = assigned.get(player.uuid());
            if(old == null || memberSeq(old).size <= 1){
                player.sendMessage("[scarlet]You are not in a team with anyone.");
                return;
            }

            //find the new team BEFORE tearing anything down, so we can abort cleanly
            Team fresh = pickTeam();
            if(fresh == null){
                player.sendMessage(bugMessage);
                return;
            }

            depart(player, old, "left the team");
            putOnTeam(player, fresh);
            player.sendMessage("[accent]You left the team."
                + "[accent].");
        });
    }

    // ================================================================ assignment

    /** Puts a player on the shared sharded team (join-menu choice). */
    public void joinSharded(Player p){
        putOnTeam(p, Team.sharded);
    }

    void assignFreshTeam(Player p){
        Team t = pickTeam();
        if(t == null){
            p.sendMessage(bugMessage);
            return;
        }
        putOnTeam(p, t);
    }

    /** Random unused team id > 10; recycling fallbacks if the pool is dry. */
    @Nullable Team pickTeam(){
        //---- pass 0: truly unused teams, random pick ----
        Seq<Team> unused = new Seq<>();
        for(int id = minTeamId; id < Team.all.length; id++){
            Team t = Team.all[id];
            if(!isUsed(t)) unused.add(t);
        }
        if(!unused.isEmpty()) return unused.random();

        //---- pass 1: used, no connected players, no units; longest-empty first ----
        Team best = null;
        long bestSince = Long.MAX_VALUE;
        for(int id = minTeamId; id < Team.all.length; id++){
            Team t = Team.all[id];
            if(hasConnectedPlayers(t)) continue;
            if(t.data().unitCount > 0) continue;
            long since = emptySince.get(t, Time.millis());
            if(since < bestSince){
                bestSince = since;
                best = t;
            }
        }
        if(best != null){
            recycle(best);
            return best;
        }

        //---- pass 2: used, no connected players (units allowed); longest-empty ----
        best = null;
        bestSince = Long.MAX_VALUE;
        for(int id = minTeamId; id < Team.all.length; id++){
            Team t = Team.all[id];
            if(hasConnectedPlayers(t)) continue;
            long since = emptySince.get(t, Time.millis());
            if(since < bestSince){
                bestSince = since;
                best = t;
            }
        }
        if(best != null){
            recycle(best);
            return best;
        }

        return null;
    }

    boolean isUsed(Team t){
        Seq<String> m = members.get(t);
        if(m != null && m.size > 0) return true;
        if(t.data().unitCount > 0) return true;
        if(t.data().buildings != null && t.data().buildings.size > 0) return true;
        return hasConnectedPlayers(t);
    }

    boolean hasConnectedPlayers(Team t){
        return Groups.player.contains(p -> p.con != null && p.con.isConnected() && assigned.get(p.uuid()) == t);
    }

    /** Wipe a team before handing it to a new player. */
    void recycle(Team t){
        //purge stale uuid->team entries so a rejoiner gets a fresh assignment
        Seq<String> stale = new Seq<>();
        for(ObjectMap.Entry<String, Team> e : assigned){
            if(e.value == t) stale.add(e.key);
        }
        for(String uuid : stale) assigned.remove(uuid);

        members.remove(t);
        leaders.remove(t);
        emptySince.remove(t);

        //abandoned buildings become derelict (scenery/cover), leftover units vanish
        Seq<Building> builds = new Seq<>();
        for(Building b : Groups.build) if(b.team == t) builds.add(b);
        for(Building b : builds) changeBuildingTeam(b, Team.derelict);

        Seq<Unit> units = new Seq<>();
        for(Unit u : Groups.unit) if(u.team == t) units.add(u);
        for(Unit u : units){
            Call.unitDestroy(u.id);
            u.remove();
        }
    }

    void putOnTeam(Player p, Team t){
        String uuid = p.uuid();

        //bookkeeping exit from the old team, if any
        Team old = assigned.get(uuid);
        if(old != null && old != t){
            memberSeq(old).remove(uuid);
            fixLeader(old);
        }

        assigned.put(uuid, t);
        Seq<String> m = memberSeq(t);
        if(!m.contains(uuid)) m.add(uuid);
        emptySince.remove(t);

        p.team(t);

        //FT stations are re-teamed per-viewer; make sure this player's already-
        //streamed stations reflect their new team immediately
        ChunkStreamer.resendFastTravelStationsForPlayer(p);

        //re-team the owned unit too - including one stored inside a payload block,
        //which is alive but not in Groups.unit
        Unit owned = PlayerUnitSystem.ownedUnit(p);
        if(owned != null && !owned.dead()) owned.team(t);
    }

    // ================================================================ invites

    void accept(Player joiner, Invite inv){
        if(Time.millis() > inv.expiresAt){
            joiner.sendMessage("[scarlet]That invite expired.");
            return;
        }

        Player inviter = Groups.player.find(p -> inv.inviterUuid.equals(p.uuid()));
        Team dest = assigned.get(inv.inviterUuid);
        if(inviter == null || inviter.con == null || !inviter.con.isConnected() || dest == null){
            joiner.sendMessage("[scarlet]The inviter is no longer available.");
            return;
        }

        Team old = assigned.get(joiner.uuid());
        if(old == dest){
            joiner.sendMessage("[scarlet]You are already on that team.");
            return;
        }

        if(old != null){
            if(memberSeq(old).size > 1){
                //leaving a multi-player team to join another: normal leave semantics,
                //the bigger part keeps every building, leaver is tracked for 5 minutes
                depart(joiner, old, "left the team to join another one");
            }else{
                //solo team merging in: EVERYTHING they own converts to the new team
                Seq<Building> builds = new Seq<>();
                for(Building b : Groups.build) if(b.team == old) builds.add(b);
                for(Building b : builds) changeBuildingTeam(b, dest);

                for(Unit u : Groups.unit) if(u.team == old) u.team(dest);

                markEmptyIfDeserted(old);
            }
        }

        putOnTeam(joiner, dest);

        //first successful invite crowns the inviter as team leader
        if(leaders.get(dest) == null) leaders.put(dest, inv.inviterUuid);

        broadcastToTeam(dest, "[accent]" + joiner.name + "[accent] joined the team!");
    }

    void notifyInviter(Invite inv, String msg){
        Player p = Groups.player.find(pl -> inv.inviterUuid.equals(pl.uuid()));
        if(p != null) p.sendMessage(msg);
    }

    // ================================================================ leaving

    /** Remove a player from a multi-member team: notify, fix leadership, start the reveal. */
    void depart(Player leaver, Team team, String verb){
        String uuid = leaver.uuid();

        memberSeq(team).remove(uuid);
        fixLeader(team);

        broadcastToTeam(team, "[scarlet]" + leaver.name + "[scarlet] " + verb
            + "![accent]Their position will be revealed to this team every 30 seconds for 5 minutes.");

        Reveal r = new Reveal();
        r.uuid = uuid;
        r.name = leaver.name;
        r.toTeam = team;
        r.until = Time.millis() + revealDurationMillis;
        r.lastSent = 0; //first ping goes out on the next upkeep tick
        reveals.add(r);
    }

    /** Leadership: first-invite creator; if gone, the earliest-joined remaining member. */
    void fixLeader(Team team){
        Seq<String> m = memberSeq(team);
        String leader = leaders.get(team);
        if(leader != null && m.contains(leader)) return;

        if(m.size > 0){
            leaders.put(team, m.first());
            Player p = Groups.player.find(pl -> m.first().equals(pl.uuid()));
            if(p != null && m.size > 1) p.sendMessage("[accent]You are now the team leader.");
        }else{
            leaders.remove(team);
        }
    }

    // ================================================================ reveal pings

    void updateReveals(){
        long now = Time.millis();

        for(int i = reveals.size - 1; i >= 0; i--){
            Reveal r = reveals.get(i);

            if(now >= r.until){
                reveals.remove(i);
                continue;
            }
            if(now - r.lastSent < revealIntervalMillis) continue;
            r.lastSent = now;

            Player leaver = Groups.player.find(p -> r.uuid.equals(p.uuid()));
            String where;

            if(leaver == null || leaver.con == null || !leaver.con.isConnected()){
                where = "[gray](offline)";
            }else{
                Vec2 pos = PlayerUnitSystem.effectivePosition(leaver, Tmp.v1);
                where = pos == null ? "[gray](no position)"
                    : "[white]" + (int)(pos.x / tilesize) + ", " + (int)(pos.y / tilesize);
            }

            int left = (int)((r.until - now) / 1000);
            broadcastToTeam(r.toTeam, "[scarlet]Deserter [white]" + r.name
                + "[scarlet] is at " + where + " [gray](" + left + "s of tracking left)");
        }
    }

    // ================================================================ helpers

    /** Team change + network resync (vanilla never networks building team changes). */
    static void changeBuildingTeam(Building b, Team t){
        if(b == null || !b.isValid() || b.team == t) return;
        b.changeTeam(t);
        ChunkStreamer.resendBuilding(b);
    }

    void markEmptyIfDeserted(@Nullable Team t){
        if(t == null || emptySince.containsKey(t)) return;
        if(!hasConnectedPlayers(t)) emptySince.put(t, Time.millis());
    }

    Seq<String> memberSeq(Team t){
        Seq<String> m = members.get(t);
        if(m == null) members.put(t, m = new Seq<>());
        return m;
    }

    void broadcastToTeam(Team t, String key, Object... args){
        for(String uuid : memberSeq(t)){
            Player p = Groups.player.find(pl -> uuid.equals(pl.uuid()));
            if(p != null) Lang.send(p, key, args);
        }
    }

    @Nullable Player findPlayer(String name){
        String needle = Strings.stripColors(name).toLowerCase();
        Player exact = Groups.player.find(p -> Strings.stripColors(p.name).equalsIgnoreCase(needle));
        if(exact != null) return exact;
        return Groups.player.find(p -> Strings.stripColors(p.name).toLowerCase().contains(needle));
    }
}