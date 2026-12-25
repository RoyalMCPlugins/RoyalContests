package com.mystipixel.royalcontests.contest;

import com.mystipixel.royalcontests.storage.Database;
import com.mystipixel.royalcontests.storage.SharedStore;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.stream.Collectors;

/**
 * This server's side of the contests it shares with others: once a second it tells the database what was scored
 * here and hears what was scored elsewhere. Main thread only.
 */
public final class SharedContests {

    // after the database failed to answer; asking holds up everything else that waits for it
    private static final long PAUSE = 5_000L;
    private static final long FAILURE_AGAIN = 60_000L;
    private static final long GOOD_TRIP = 250L;
    // other files on another server are normal while staff reload one after the other
    private static final long FILES_MAY_DIFFER = 120_000L;

    private final Plugin plugin;
    private final SharedStore store;
    // new at each start, so scores from before a restart are another server's
    private final String server = UUID.randomUUID().toString();
    private final Supplier<String> files;
    private Consumer<SharedStore.View> listener;
    private SharedStore.View view;
    private long offset;
    private long bestTrip = Long.MAX_VALUE;
    private boolean asking;
    private boolean askAgain;
    private boolean down;
    private long pausedUntil;
    private long failureLogged;
    private Map<String, String> differing = Map.of();
    private long differingSince;
    private Map<String, String> warnedOf = Map.of();

    /**
     * @param keeper keeps results the database refuses
     * @param files  names the content of the files all servers must have in common
     */
    public SharedContests(Plugin plugin, Database database, SharedStore.Keeper keeper, Supplier<String> files) throws SQLException {
        this.plugin = plugin;
        this.files = files;
        String address = Bukkit.getIp().isEmpty() ? "port " : Bukkit.getIp() + ":";
        this.store = new SharedStore(database, server, address + Bukkit.getPort(), keeper);
        store.open();
    }

    String server() {
        return server;
    }

    SharedStore store() {
        return store;
    }

    /** What to add to this server's clock to get the one all servers share. */
    long offset() {
        return offset;
    }

    /** How things stood a moment ago; null before the database first answered. */
    SharedStore.View view() {
        return view;
    }

    /** Whether the database answered last time. */
    boolean reachable() {
        return view != null && !down;
    }

    void listen(Consumer<SharedStore.View> listener) {
        this.listener = listener;
    }

    /**
     * Exchange scores, unless that is under way.
     *
     * @param contest the one this server is in, or null
     * @param closed  its time is up and nothing more is scored here
     */
    void sync(Contest contest, boolean closed, SharedStore.Finisher finisher,
              java.util.function.ToIntFunction<String> bracketRank, boolean dropUnseen) {
        if (asking || System.currentTimeMillis() < pausedUntil) {
            return;
        }
        asking = true;
        SharedStore.Update update = update(contest, closed);
        store.sync(update, files.get(), finisher, bracketRank, dropUnseen).whenComplete((now, error) -> onMain(() -> {
            asking = false;
            if (error != null) {
                failed(error);
                return;
            }
            if (down) {
                down = false;
                plugin.getLogger().info("The database answers again; the shared contests go on.");
            }
            if (contest != null) {
                contest.stored(update.scores());
            }
            // a slow answer says little about the time, but on a slow line it is all there is
            if (now.trip() <= Math.max(GOOD_TRIP, bestTrip)) {
                offset = now.offset();
                bestTrip = Math.min(bestTrip, now.trip());
            }
            if (now.failure() != null && System.currentTimeMillis() - failureLogged > FAILURE_AGAIN) {
                failureLogged = System.currentTimeMillis();
                plugin.getLogger().log(Level.SEVERE, "The results of the shared contest couldn't be stored. It is"
                        + " tried again; after a few tries they are kept in a file. /royalcontests cancel drops the contest", now.failure());
            }
            view = now;
            compareFiles(now.peers());
            listener.accept(now);
        }));
    }

    /** Whether something changed while the last answer was on its way. Asking clears it. */
    boolean shouldAskAgain() {
        boolean again = askAgain;
        askAgain = false;
        return again;
    }

    /** What is on its way may be out of date already. */
    void askSoon() {
        askAgain = asking;
    }

    private SharedStore.Update update(Contest contest, boolean closed) {
        return contest == null ? new SharedStore.Update(null, List.of(), false)
                : new SharedStore.Update(contest.id(), contest.unstored(server), closed);
    }

    /** The server stops: hand over the last scores. The contest goes on elsewhere, or when a server is back. */
    void leave(Contest contest) {
        store.leave(update(contest, false));
    }

    private void failed(Throwable error) {
        pausedUntil = System.currentTimeMillis() + PAUSE;
        if (!down) {
            down = true;
            Throwable cause = error.getCause() == null ? error : error.getCause();
            plugin.getLogger().warning("The database doesn't answer, so this server doesn't hear of the shared contests: "
                    + cause.getMessage() + ". What is scored here is kept and stored once it answers again.");
        }
    }

    private void compareFiles(List<SharedStore.Peer> peers) {
        String own = files.get();
        Map<String, String> other = peers.stream().filter(peer -> !peer.files().equals(own))
                .collect(Collectors.toMap(SharedStore.Peer::name, SharedStore.Peer::files, (a, b) -> a, TreeMap::new));
        long now = System.currentTimeMillis();
        if (!other.equals(differing)) {
            differing = other;
            differingSince = now;
        } else if (!other.isEmpty() && !other.equals(warnedOf) && now - differingSince > FILES_MAY_DIFFER) {
            warnedOf = other;
            plugin.getLogger().warning("The servers that share contests have different settings: " + String.join(", ",
                    other.keySet()) + ". Give them all the same crops.yml, events.yml and brackets.yml, and the same schedule,"
                    + " lock-in, minimum-score and scoring settings in config.yml. Otherwise times and brackets differ from"
                    + " server to server.");
        }
    }

    /** The answer, on the main thread. */
    <T> CompletableFuture<T> main(CompletableFuture<T> from) {
        CompletableFuture<T> out = new CompletableFuture<>();
        from.whenComplete((value, error) -> onMain(() -> {
            if (error != null) {
                out.completeExceptionally(error);
            } else {
                out.complete(value);
            }
        }));
        return out;
    }

    private void onMain(Runnable task) {
        if (plugin.isEnabled()) {
            Bukkit.getScheduler().runTask(plugin, task);
        }
    }
}
