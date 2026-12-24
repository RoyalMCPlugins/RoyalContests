package com.mystipixel.royalcontests.hook;

import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;

import java.lang.reflect.Method;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * Listens for RoyalSkyblock's {@code ProfileSwitchEvent} by class name, so RoyalContests needs no build
 * dependency on it. A switch swaps the player's eco data, collections included, for the other
 * profile's, so placeholder scoring must not count the difference as farming.
 */
public final class ProfileSwitches implements Listener {

    private static final String EVENT = "com.mystipixel.royalskyblock.api.ProfileSwitchEvent";

    private ProfileSwitches() {
    }

    /** Call {@code onSwitch} with the player's id after each switch. Returns false without RoyalSkyblock. */
    public static boolean hook(Plugin owner, PluginManager plugins, Logger logger, Consumer<UUID> onSwitch) {
        Plugin skyblock = plugins.getPlugin("RoyalSkyblock");
        if (skyblock == null || !skyblock.isEnabled()) {
            return false;
        }
        Class<? extends Event> type;
        Method getPlayer;
        try {
            type = Class.forName(EVENT, true, skyblock.getClass().getClassLoader()).asSubclass(Event.class);
            getPlayer = type.getMethod("getPlayer");
        } catch (ReflectiveOperationException | ClassCastException | LinkageError missing) {
            logger.warning("RoyalSkyblock is installed but has no ProfileSwitchEvent; placeholder scores can't "
                    + "follow profile switches. Update RoyalSkyblock, or set scoring.max-placeholder-gain.");
            return false;
        }
        plugins.registerEvent(type, new ProfileSwitches(), EventPriority.MONITOR, (listener, event) -> {
            if (!type.isInstance(event)) {
                return;
            }
            try {
                if (getPlayer.invoke(event) instanceof Player player) {
                    onSwitch.accept(player.getUniqueId());
                }
            } catch (ReflectiveOperationException failed) {
                logger.warning("Could not read a RoyalSkyblock profile switch: " + failed);
            }
        }, owner, false);
        return true;
    }
}
