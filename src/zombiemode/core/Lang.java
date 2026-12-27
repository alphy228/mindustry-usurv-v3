package zombiemode.core;

import arc.files.*;
import arc.struct.*;
import arc.util.*;
import mindustry.gen.*;

import static mindustry.Vars.*;

/**
 * Locale system.
 *
 * Scans the locale/ folder (inside the server's data directory) for
 * *lang*.txt files - i.e. any .txt whose filename carries a locale code:
 *
 *   locale/en.txt
 *   locale/ru.txt
 *   locale/zh_CN.txt
 *   locale/bundle_en.txt      (prefixed names work too: the code is taken
 *   locale/messages_ru.txt     from the last '_'-separated token, or the
 *                              last two tokens when they form lang_REGION)
 *
 * File format (UTF-8), one entry per line:
 *
 *   # comment
 *   key = value with spaces allowed
 *   multi.line = first\nsecond
 *   greeting = hello @, you are on team #@
 *
 * '@' placeholders are Arc-style (Strings.format), matching the rest of
 * the codebase. '\n' and '\t' escapes are expanded.
 *
 * Resolution order for a player whose client reports locale "zh_CN":
 *   zh_CN -> zh -> fallback ("en") -> "???key???"
 *
 * The player's locale comes from their connection (con.locale), which the
 * client sends in its ConnectPacket. Nothing needs to be configured
 * per-player; it just works.
 *
 * API (all static, usable from any system):
 *   Lang.get(player, "key", args...)
 *   Lang.send(player, "key", args...)      //sendMessage shorthand
 *   Lang.get("ru", "key", args...)         //explicit locale
 *   Lang.reload()                          //hot re-scan of locale/
 */
public class Lang{

    /** Used when the player's locale (and its language prefix) has no entry. */
    public static String fallback = "en";

    /** locale code -> key -> value */
    static final ObjectMap<String, StringMap> bundles = new ObjectMap<>();
    /** raw connection locale -> resolved bundle chain, so lookups don't re-derive it */
    static final ObjectMap<String, Seq<StringMap>> chains = new ObjectMap<>();

    static Fi folder;

    // ---------------------------------------------------------------- loading

    /** Call once at plugin init. Safe to call again any time (hot reload). */
    public static void load(){
        folder = dataDirectory.child("locale");
        bundles.clear();
        chains.clear();

        if(!folder.exists()){
            folder.mkdirs();
            writeTemplate(folder.child("en.txt"));
            Log.info("[Lang] created @ with a template en.txt - fill it in.", folder.path());
        }

        for(Fi file : folder.list()){
            if(file.isDirectory() || !file.extEquals("txt")) continue;

            String code = codeFromFilename(file.nameWithoutExtension());
            if(code == null){
                Log.warn("[Lang] '@' has no recognizable locale code in its name, skipped.", file.name());
                continue;
            }

            StringMap bundle = bundles.get(code);
            if(bundle == null) bundles.put(code, bundle = new StringMap());

            int before = bundle.size;
            parse(file, bundle);
            Log.info("[Lang] @ -> locale '@' (@ keys)", file.name(), code, bundle.size - before);
        }

        if(bundles.isEmpty()){
            Log.warn("[Lang] no locale files loaded; every Lang.get will return raw keys.");
        }else if(!bundles.containsKey(fallback)){
            Log.warn("[Lang] fallback locale '@' missing (loaded: @).", fallback, bundles.keys().toSeq());
        }
    }

    /** Hot reload; wire this to a server console command. */
    public static void reload(){
        load();
    }

    /**
     * Extract the locale code from a filename stem.
     *   "en"            -> "en"
     *   "zh_CN"         -> "zh_cn"
     *   "bundle_en"     -> "en"
     *   "messages_zh_CN"-> "zh_cn"
     * Rule: if the last token is a 2-3 letter word, it's a language - unless the
     * token before it is one too AND the last is 2 letters (region), in which case
     * both are taken. Otherwise null.
     */
    static @Nullable String codeFromFilename(String stem){
        String[] parts = stem.toLowerCase().split("_");

        if(parts.length == 1){
            return isLangToken(parts[0]) ? parts[0] : null;
        }

        String last = parts[parts.length - 1];
        String prev = parts[parts.length - 2];

        //lang_REGION pair, e.g. zh_cn
        if(isLangToken(prev) && last.length() == 2 && last.chars().allMatch(Character::isLetter)){
            return prev + "_" + last;
        }
        //plain suffix, e.g. bundle_en
        if(isLangToken(last)) return last;

        return null;
    }

    static boolean isLangToken(String s){
        return s.length() >= 2 && s.length() <= 3 && s.chars().allMatch(Character::isLetter);
    }

    static void parse(Fi file, StringMap into){
        String[] lines;
        try{
            lines = file.readString("UTF-8").split("\r?\n");
        }catch(Throwable t){
            Log.err("[Lang] can't read @: @", file.name(), t.getMessage());
            return;
        }

        for(int i = 0; i < lines.length; i++){
            String line = lines[i];
            if(line.isBlank() || line.trim().startsWith("#")) continue;

            int eq = line.indexOf('=');
            if(eq <= 0){
                Log.warn("[Lang] @:@ has no '=', skipped.", file.name(), i + 1);
                continue;
            }

            String key = line.substring(0, eq).trim();
            String val = line.substring(eq + 1).trim()
                .replace("\\n", "\n")
                .replace("\\t", "\t");

            into.put(key, val);
        }
    }

    // ---------------------------------------------------------------- lookup

    /** Localized string for a player (locale read from their connection). */
    public static String get(Player player, String key, Object... args){
        return get(localeOf(player), key, args);
    }

    /** Localized string for an explicit locale code. */
    public static String get(String locale, String key, Object... args){
        for(StringMap bundle : chain(locale)){
            String val = bundle.get(key);
            if(val != null) return args.length == 0 ? val : Strings.format(val, args);
        }
        return "???" + key + "???";
    }

    /** sendMessage shorthand. */
    public static void send(Player player, String key, Object... args){
        if(player == null || player.con == null || !player.con.isConnected()) return;
        player.sendMessage(get(player, key, args));
    }

    /** Localized broadcast: every connected player gets the message in THEIR language. */
    public static void broadcast(String key, Object... args){
        for(Player p : Groups.player) send(p, key, args);
    }

    static String localeOf(Player player){
        if(player == null || player.locale == null || player.locale.isBlank()) return fallback;
        return player.locale;
    }
    
    /** Bundle chain for a raw locale string: exact -> language prefix -> fallback. Cached. */
    static Seq<StringMap> chain(String rawLocale){
        String norm = (rawLocale == null || rawLocale.isBlank()) ? fallback : rawLocale.trim().toLowerCase();

        Seq<StringMap> chain = chains.get(norm);
        if(chain != null) return chain;

        chain = new Seq<>(3);

        StringMap exact = bundles.get(norm);
        if(exact != null) chain.add(exact);

        int us = norm.indexOf('_');
        if(us > 0){
            StringMap prefix = bundles.get(norm.substring(0, us));
            if(prefix != null && !chain.contains(prefix)) chain.add(prefix);
        }

        StringMap fb = bundles.get(fallback);
        if(fb != null && !chain.contains(fb)) chain.add(fb);

        chains.put(norm, chain);
        return chain;
    }

    // ---------------------------------------------------------------- template

    static void writeTemplate(Fi file){
        file.writeString("""
            # locale/en.txt - English strings
            # format: key = value    ('@' = placeholder, '\\n' = newline, '#' = comment)

            welcome = Welcome to the server!
            unit.spawned = You spawned as @. Good luck.
            unit.destroyed = Your unit was destroyed! /respawn unlocks in @ seconds.
            respawn.offer = Type /respawn to pick a new unit.
            exit.offer = You are in a @. Type /exit to climb out.
            team.assigned = You are on team #@.
            team.invite.sent = Invite sent to @.
            team.invite.received = @ invited you to their team.
            team.joined = @ joined the team!
            team.left = @ left the team! All buildings stay with the team.
            team.leader = You are now the team leader.
            team.deserter = Deserter @ is at @, @ (tracking: @s left)
            team.error = what the fuck is going on i cant find a team for you, you probably should bug report this
            """, false, "UTF-8");
    }
}