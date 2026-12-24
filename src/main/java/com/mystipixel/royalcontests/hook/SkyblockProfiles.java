package com.mystipixel.royalcontests.hook;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * RoyalSkyblock's profiles, when it is installed: which one a player is on, and what happens to them. All by
 * name, so RoyalContests needs no build dependency on it. Without RoyalSkyblock there are no profiles, and
 * everything belongs to the player.
 */
public final class SkyblockProfiles {

    private static final String API = "com.mystipixel.royalskyblock.api.";

    /** What RoyalContests does when a profile changes. Main thread. */
    public interface Changes {

        /** The player is on another profile now; also fired when they join. */
        void switched(UUID player);

        /** What {@code player} earned on {@code from} now belongs to {@code toPlayer} on {@code to}. */
        void moved(UUID player, UUID from, UUID toPlayer, UUID to);

        /** What the player earned on this profile is gone: it was deleted, or nobody claimed it in time. */
        void lost(UUID player, UUID profile);
    }

    private final Logger logger;
    private Plugin hooked;
    private Method activeProfileId;
    private Method profilesOf;
    private boolean warned;

    public SkyblockProfiles(Logger logger) {
        this.logger = logger;
    }

    /** Whether players have profiles on this server. */
    public boolean present() {
        return api() != null;
    }

    /** The player's active profile; null without RoyalSkyblock, and while a profile is loading. */
    public UUID active(UUID player) {
        Method method = api();
        if (method == null) {
            return null;
        }
        try {
            return (UUID) method.invoke(null, player);
        } catch (ReflectiveOperationException | RuntimeException failed) {
            warnOnce(failed);
            return null;
        }
    }

    /**
     * Whether something earned on {@code earnedOn} (null: before profiles were stored, or without
     * RoyalSkyblock) can be handed to the player now. Never while their profile is loading: what they
     * are given then would be overwritten.
     */
    public boolean canReceive(UUID player, UUID earnedOn) {
        return canReceive(present(), present() ? active(player) : null, earnedOn);
    }

    static boolean canReceive(boolean profiles, UUID active, UUID earnedOn) {
        return !profiles || active != null && (earnedOn == null || earnedOn.equals(active));
    }

    /** The names of a player's profiles, by id. Empty when they can't be had; may be asked for the null id. */
    public CompletableFuture<Map<UUID, String>> names(UUID player) {
        if (api() == null || profilesOf == null) {
            return CompletableFuture.completedFuture(new HashMap<>());
        }
        try {
            return ((CompletableFuture<?>) profilesOf.invoke(null, player)).handle((list, error) -> {
                Map<UUID, String> names = new HashMap<>();
                if (list instanceof List<?> profiles) {
                    for (Object profile : profiles) {
                        names.put((UUID) read(profile, "id"), String.valueOf(read(profile, "name")));
                    }
                }
                return names;
            });
        } catch (ReflectiveOperationException | RuntimeException failed) {
            warnOnce(failed);
            return CompletableFuture.completedFuture(new HashMap<>());
        }
    }

    private Method api() {
        Plugin skyblock = Bukkit.getPluginManager().getPlugin("RoyalSkyblock");
        if (skyblock == null || !skyblock.isEnabled()) {
            return null;
        }
        if (skyblock != hooked) {
            hooked = skyblock;
            activeProfileId = null;
            profilesOf = null;
            try {
                Class<?> api = Class.forName(API + "RoyalSkyblockApi", true, skyblock.getClass().getClassLoader());
                activeProfileId = api.getMethod("activeProfileId", UUID.class);
                profilesOf = api.getMethod("profilesOf", UUID.class);
            } catch (NoSuchMethodException older) {
                if (activeProfileId == null) {
                    logger.warning("This RoyalSkyblock doesn't say which profile a player is on; contest rewards"
                            + " can be claimed on any profile. Update RoyalSkyblock.");
                }
            } catch (ReflectiveOperationException | LinkageError missing) {
                logger.warning("RoyalSkyblock is installed but its API was not found; contest rewards can be"
                        + " claimed on any profile. Update RoyalSkyblock.");
            }
        }
        return activeProfileId;
    }

    /** Listen for profile changes. Call once, on enable. */
    public void listen(Plugin owner, PluginManager plugins, Changes changes) {
        Plugin skyblock = plugins.getPlugin("RoyalSkyblock");
        if (skyblock == null || !skyblock.isEnabled()) {
            return;
        }
        if (!on(owner, plugins, skyblock, "ProfileSwitchEvent",
                event -> changes.switched(((Player) read(event, "getPlayer")).getUniqueId()))) {
            logger.warning("RoyalSkyblock is installed but has no ProfileSwitchEvent; placeholder scores can't "
                    + "follow profile switches. Update RoyalSkyblock, or set scoring.max-placeholder-gain.");
        }
        // older versions lack some of these; their profiles then keep what was earned on them
        on(owner, plugins, skyblock, "CoopPayoutEvent", event -> {
            UUID player = ((Player) read(event, "getPlayer")).getUniqueId();
            changes.moved(player, (UUID) read(event, "getFromProfile"), player, (UUID) read(event, "getToProfile"));
        });
        on(owner, plugins, skyblock, "CoopForfeitClaimEvent", event -> {
            UUID profile = (UUID) read(event, "getProfileId");
            changes.moved((UUID) read(event, "getFormerMember"), profile,
                    ((Player) read(event, "getPlayer")).getUniqueId(), profile);
        });
        on(owner, plugins, skyblock, "CoopForfeitExpireEvent", event ->
                changes.lost((UUID) read(event, "getFormerMember"), (UUID) read(event, "getProfileId")));
        on(owner, plugins, skyblock, "ProfileDeleteEvent", event ->
                changes.lost((UUID) read(event, "getOwner"), (UUID) read(event, "getProfileId")));
    }

    private boolean on(Plugin owner, PluginManager plugins, Plugin skyblock, String name, Consumer<Event> action) {
        Class<? extends Event> type;
        try {
            type = Class.forName(API + name, true, skyblock.getClass().getClassLoader()).asSubclass(Event.class);
        } catch (ReflectiveOperationException | ClassCastException | LinkageError missing) {
            return false;
        }
        plugins.registerEvent(type, new Listener() { }, EventPriority.MONITOR, (listener, event) -> {
            if (type.isInstance(event)) {
                action.accept(event);
            }
        }, owner, false);
        return true;
    }

    private static Object read(Object from, String getter) {
        try {
            return from.getClass().getMethod(getter).invoke(from);
        } catch (ReflectiveOperationException changed) {
            throw new IllegalStateException("RoyalSkyblock's " + from.getClass().getSimpleName() + " has no "
                    + getter, changed);
        }
    }

    private void warnOnce(Exception failed) {
        if (!warned) {
            warned = true;
            logger.log(Level.WARNING, "Could not ask RoyalSkyblock for a player's profile", failed);
        }
    }
}
