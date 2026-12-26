package com.mystipixel.royalcontests.hook;

import com.mystipixel.royalcommon.profile.ProfileAnswer;
import com.mystipixel.royalcommon.profile.ProfileKey;
import com.mystipixel.royalcommon.profile.ProfileListener;
import com.mystipixel.royalcommon.profile.ProfileRows;
import com.mystipixel.royalcommon.profile.ProfileScope;
import com.mystipixel.royalcommon.profile.Skyblock;
import com.mystipixel.royalcommon.profile.SkyblockProfile;
import com.mystipixel.royalcommon.storage.ServerId;
import com.mystipixel.royalcontests.storage.Database;
import com.mystipixel.royalcontests.storage.ProfileThings;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.ToIntFunction;
import java.util.logging.Logger;

/**
 * Whose entries, rewards, medals and records are whose: the profile a player is on where RoyalSkyblock runs, the
 * player everywhere else. {@link ProfileScope} decides which, and moves what belongs to a profile when coop members
 * leave or RoyalSkyblock comes or goes. While it can't tell, nothing is scored, shown, given or taken.
 */
public final class SkyblockProfiles {

    /** What RoyalContests does when a profile changes. Main thread. */
    public interface Changes {

        /**
         * The player is on this profile now and it can be used: after a join, a switch, or a move of its things. Null
         * when staff gave them back what was on a profile, after RoyalSkyblock was removed.
         *
         * @return done once it is stored that the player is back on it. Until then nothing can be earned or used there;
         *         when it fails, this is asked again.
         */
        CompletableFuture<?> arrived(UUID player, UUID profile);

        /** What {@code player} had on {@code from} now belongs to {@code toPlayer} on {@code to}. */
        void moved(UUID player, UUID from, UUID toPlayer, UUID to);

        /** What the player had on this profile is gone: it was deleted, or nobody claimed it in time. */
        void lost(UUID player);

        /** What the player had before RoyalSkyblock waits until they own a profile that isn't Ironman. */
        void oldThingsWait(UUID player);

        /** What the player had before RoyalSkyblock is on one of their profiles now, {@code here} if on the active one. */
        void oldThingsMoved(UUID player, boolean here);
    }

    /** Starts the names of the shared helper's own tables. */
    public static final String TABLE_PREFIX = "royalcontests";

    private static final long TRY_AGAIN_NANOS = 3_000_000_000L;

    // players whose arrival isn't stored yet
    private final Map<UUID, Arrival> arriving = new ConcurrentHashMap<>();
    private Changes changes;
    private ProfileScope scope;

    /**
     * Finds out whether this server has profiles, and starts listening. Nothing may be scored, given or stored before
     * this has returned; when it throws, the plugin can't run.
     */
    public void start(Plugin plugin, Database database, ToIntFunction<String> bracketRank, Changes changes)
            throws SQLException, IOException {
        start(ProfileScope.builder(plugin), database, bracketRank,
                ServerId.resolve(null, plugin.getDataFolder().toPath()), plugin.getLogger(), changes);
    }

    void start(ProfileScope.Builder builder, Database database, ToIntFunction<String> bracketRank, String serverId,
               Logger logger, Changes changes) throws SQLException, IOException {
        this.changes = changes;
        this.scope = builder.perPlayerWord("")
                .rows(new ProfileThings(database, bracketRank,
                                () -> scope.skyblock().state() == Skyblock.State.RUNNING, logger),
                        database.transactions(), database.worker(), TABLE_PREFIX, serverId)
                .listener(new FromScope()).build();
        scope.start();
        if (used()) {
            database.followOldData();
        }
    }

    /** For onDisable, before the database closes. */
    public void stop() {
        if (scope != null) {
            scope.stop();
        }
    }

    /** For staff commands. */
    public ProfileScope scope() {
        return scope;
    }

    private final class FromScope implements ProfileListener {

        @Override
        public void loaded(ProfileKey key, boolean join) {
            arrive(key.player(), Database.uuid(key.scope()));
        }

        @Override
        public void moved(ProfileKey from, ProfileKey to, ProfileRows.Why why) {
            if (to == null) {
                changes.lost(from.player());
            } else {
                changes.moved(from.player(), Database.uuid(from.scope()), to.player(), Database.uuid(to.scope()));
            }
        }

        @Override
        public void oldDataWaits(UUID player) {
            changes.oldThingsWait(player);
        }

        @Override
        public void oldDataMoved(ProfileKey to) {
            changes.oldThingsMoved(to.player(), to.scope().equals(String.valueOf(scope.skyblock().activeProfile(to.player()))));
        }
    }

    /** An arrival that is being stored, or could not be at {@code failedAt}. */
    private static final class Arrival {
        private final UUID profile;
        private volatile Long failedAt;

        Arrival(UUID profile) {
            this.profile = profile;
        }
    }

    private void arrive(UUID player, UUID profile) {
        Arrival arrival = new Arrival(profile);
        arriving.put(player, arrival);
        changes.arrived(player, profile).whenComplete((done, error) -> {
            if (error == null) {
                arriving.remove(player, arrival);
            } else {
                arrival.failedAt = System.nanoTime();
            }
        });
    }

    // Asked for only while they play here, so a late answer can't undo what happened to the profile on another server.
    private boolean stored(UUID player) {
        Arrival arrival = arriving.get(player);
        if (arrival == null) {
            return true;
        }
        Long failedAt = arrival.failedAt;
        if (failedAt != null && System.nanoTime() - failedAt > TRY_AGAIN_NANOS) {
            arrive(player, arrival.profile);
        }
        return !arriving.containsKey(player);
    }

    /** Whether things belong to profiles on this server. False without RoyalSkyblock. */
    public boolean used() {
        return !scope.isPerPlayer();
    }

    /** Why nothing of the player's can be used right now, as a key of messages.yml; null when it can. */
    public String notNow(UUID player) {
        ProfileAnswer answer = scope.now(player);
        if (answer.ready()) {
            return stored(player) ? null : "profile-loading";
        }
        return answer.reason().passing() ? "profile-loading" : "profile-closed";
    }

    /** The player's active profile; null without RoyalSkyblock, and whenever {@link #notNow} has a reason. */
    public UUID active(UUID player) {
        ProfileAnswer answer = scope.now(player);
        return answer.ready() && stored(player) ? Database.uuid(answer.key().scope()) : null;
    }

    /** Whether the player uses what belongs to this profile right now; null is what belongs to none. */
    public boolean isOn(UUID player, UUID profile) {
        ProfileAnswer answer = scope.now(player);
        return answer.ready() && stored(player) && Objects.equals(Database.uuid(answer.key().scope()), profile);
    }

    /** Whether a reward earned on this profile can be handed to the player now. */
    public boolean canReceive(UUID player, UUID earnedOn) {
        return Database.ANY_PROFILE.equals(earnedOn) ? notNow(player) == null : isOn(player, earnedOn);
    }

    /** The names of a player's profiles, by id. Empty when they can't be had; may be asked for the null id. */
    public CompletableFuture<Map<UUID, String>> names(UUID player) {
        if (!used()) {
            return CompletableFuture.completedFuture(new HashMap<>());
        }
        return scope.skyblock().profilesOf(player).handle((profiles, error) -> {
            Map<UUID, String> names = new HashMap<>();
            if (error == null) {
                for (SkyblockProfile profile : profiles) {
                    names.put(profile.id(), profile.name());
                }
            }
            return names;
        });
    }
}
