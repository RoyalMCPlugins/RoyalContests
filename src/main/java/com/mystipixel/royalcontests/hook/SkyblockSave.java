package com.mystipixel.royalcontests.hook;

import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Asks RoyalSkyblock to save a player's profile now, when it is installed. Its profile store owns the
 * inventory there, so the vanilla save alone doesn't keep a claimed reward through a crash. Found by
 * name, so RoyalContests needs no build dependency on it.
 */
public final class SkyblockSave {

    private static final String API = "com.mystipixel.royalskyblock.api.RoyalSkyblockApi";

    private final Logger logger;
    private Plugin hooked;
    private Method savePlayerNow;
    private boolean warned;

    public SkyblockSave(Logger logger) {
        this.logger = logger;
    }

    /** Save the player's profile now. Does nothing without RoyalSkyblock. Main thread. */
    public void save(UUID player) {
        Method method = method();
        if (method == null) {
            return;
        }
        try {
            method.invoke(null, player);
        } catch (ReflectiveOperationException | RuntimeException failed) {
            if (!warned) {
                warned = true;
                logger.log(Level.WARNING, "Could not ask RoyalSkyblock to save a player after a reward claim", failed);
            }
        }
    }

    private Method method() {
        Plugin skyblock = Bukkit.getPluginManager().getPlugin("RoyalSkyblock");
        if (skyblock == null || !skyblock.isEnabled()) {
            return null;
        }
        if (skyblock != hooked) {
            hooked = skyblock;
            savePlayerNow = null;
            try {
                Class<?> api = Class.forName(API, true, skyblock.getClass().getClassLoader());
                savePlayerNow = api.getMethod("savePlayerNow", UUID.class);
            } catch (ReflectiveOperationException | LinkageError missing) {
                logger.warning("RoyalSkyblock is installed but has no RoyalSkyblockApi.savePlayerNow; reward claims"
                        + " are saved by its own autosave only. Update RoyalSkyblock.");
            }
        }
        return savePlayerNow;
    }
}
