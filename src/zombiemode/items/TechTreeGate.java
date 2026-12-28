package zombiemode.items;

import arc.util.Nullable;
import mindustry.Vars;
import mindustry.game.Rules;
import mindustry.gen.Player;

/**
 * Clean seam for the future Tech Tree port.
 * While no tech tree is installed, {@link #UNLOCKED} treats all craftable shop items
 * as unlocked and passes {@code Vars.state.rules} through unmodified.
 */
public interface TechTreeGate {
    TechTreeGate UNLOCKED = new TechTreeGate() {};

    default void syncCatalogResearch(ShopConfigIO.Catalog catalog) {}

    default boolean isShopItemResearched(@Nullable Player player, String itemId) {
        return true;
    }

    default Rules buildPlayerRules(Player player) {
        return Vars.state != null && Vars.state.rules != null ? Vars.state.rules : new Rules();
    }

    default void openMenu(Player player) {
        if (player != null) {
            player.sendMessage("[lightgray]Tech tree is not installed yet.[]");
        }
    }

    default void onPlayerWiped(@Nullable Player player) {}
}
