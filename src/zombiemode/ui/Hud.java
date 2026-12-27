package zombiemode.ui;

import arc.*;
import arc.util.*;
import mindustry.*;
import mindustry.game.EventType.*;
import mindustry.gen.*;

import zombiemode.core.*;
import zombiemode.core.CruxLevels;

/**
 * Bottom-center HUD, refreshed for all players.
 * Line 1: time until next crux upgrade + current crux level.
 * Line 2: placeholder line owned by other classes via setBottomLine().
 */
public class Hud{

    public float refreshInterval = 1f; // seconds

    private final Crux crux;
    private final Interval timer = new Interval(1);

    public Hud(Crux crux){
        this.crux = crux;
    }

    public void start(){
        Events.run(Trigger.update, () -> {
            if(!Vars.state.isGame() || Groups.player.isEmpty()) return;

            if(timer.get(0, refreshInterval * 60f)){
                show();
            }
        });
    }

    private void show(){
        float remaining = crux.timeToNextUpgrade();

        String upgradeText = remaining < 0
            ? "[scarlet]MAX[]"
            : "[orange]" + formatTime(remaining) + "[]";

        String top = "[lightgray]Crux upgrade in[] " + upgradeText
            + " [lightgray]|[] [accent]Level " + crux.level() + "/" + CruxLevels.maxLevel() + "[]";

        Call.infoPopup(top + "\n" + StormSystem.hudStatus(),
            refreshInterval + 0.05f, Align.bottom, 0, 0, 0, 0);
    }

    static String formatTime(float seconds){
        int total = (int)seconds;
        return String.format("%02d:%02d", total / 60, total % 60);
    }
}