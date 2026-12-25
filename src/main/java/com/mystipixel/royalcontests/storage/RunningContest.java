package com.mystipixel.royalcontests.storage;

import com.mystipixel.royalcommon.config.BadYamlException;
import com.mystipixel.royalcommon.config.DataFile;
import com.mystipixel.royalcontests.contest.Boost;
import com.mystipixel.royalcontests.contest.ContestEvent;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * The contest under way, kept in {@code running-contest.yml} so a crash doesn't lose everyone's scores. It
 * is written every half minute while a contest runs and gone once the results are safe.
 */
public final class RunningContest {

    /**
     * One player's entry. {@code locked} when it is the only crop they may compete in; {@code profile} is the
     * RoyalSkyblock profile they compete on, or null.
     */
    public record Entry(UUID player, String name, String crop, long score, boolean locked, UUID profile) {
    }

    /** A contest as it was last saved. */
    public record Saved(ContestEvent event, List<String> crops, List<String> worlds, long startAt, long slot,
                        List<Entry> entries, Boost boost, Set<UUID> disqualified) {
    }

    private final DataFile file;
    private final Logger logger;
    // a thread of its own, so a database that doesn't answer holds up neither a save nor the final delete
    private final ExecutorService files = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "RoyalContests-Files");
        thread.setDaemon(true);
        return thread;
    });
    private boolean warned;

    public RunningContest(File dataFolder, Logger logger) {
        this.file = DataFile.of(dataFolder, "running-contest.yml");
        this.logger = logger;
    }

    /** Write this state in the background. */
    public void save(Saved contest) {
        YamlConfiguration yaml = write(contest);
        files.execute(() -> {
            try {
                file.save(yaml);
            } catch (IOException failed) {
                if (!warned) {
                    warned = true;
                    logger.warning("Could not save the running contest to " + file.file().getName()
                            + "; a crash would lose its scores: " + failed.getMessage());
                }
            }
        });
    }

    /** Forget the contest, in the background, after any save still waiting. */
    public void clear() {
        try {
            files.execute(this::delete);
        } catch (RejectedExecutionException closed) {
            delete();   // the server is stopping, and nothing else writes the file any more
        }
    }

    /** Run something on the thread these files are written on, after what is already waiting. */
    public <T> CompletableFuture<T> onFiles(Supplier<T> task) {
        return CompletableFuture.supplyAsync(task, files);
    }

    /** Finish what is waiting, on shutdown. Before the database closes: saving results starts here. */
    public void close() {
        files.shutdown();
        try {
            if (!files.awaitTermination(5, TimeUnit.SECONDS)) {
                logger.warning("The running contest was still being written at shutdown.");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void delete() {
        delete(file.file());
        delete(file.backup());
    }

    private void delete(File old) {
        if (old.exists() && !old.delete()) {
            logger.warning("Could not delete " + old + "; delete it by hand, or its contest is paid out again.");
        }
    }

    /** The contest a crash cut off, or null. A file that can't be read is moved aside for staff. */
    public Saved load() {
        try {
            return read(file.load());
        } catch (BadYamlException | RuntimeException broken) {
            File aside = new File(file.file().getParentFile(), "running-contest.broken-" + System.currentTimeMillis() + ".yml");
            boolean moved = file.file().renameTo(aside);
            logger.severe("The contest that was running when the server stopped could not be read: " + broken.getMessage()
                    + (moved ? ". It is kept in " + aside.getName() + "." : "."));
            return null;
        }
    }

    public static YamlConfiguration write(Saved contest) {
        YamlConfiguration yaml = new YamlConfiguration();
        ContestEvent event = contest.event();
        yaml.set("event.id", event.id());
        yaml.set("event.display-name", event.displayName());
        yaml.set("event.crops", event.crops());
        yaml.set("event.random-crops", event.randomCrops());
        yaml.set("event.duration-ms", event.durationMillis());
        yaml.set("event.countdown-ms", event.countdownMillis());
        yaml.set("event.worlds", event.worlds());
        yaml.set("event.weight", event.weight());
        yaml.set("crops", contest.crops());
        yaml.set("worlds", contest.worlds());
        yaml.set("start-at", contest.startAt());
        yaml.set("slot", contest.slot());
        yaml.set("boost.brackets", contest.boost().brackets());
        yaml.set("boost.medals", contest.boost().medals());
        yaml.set("disqualified", contest.disqualified().stream().map(UUID::toString).toList());
        int i = 0;
        for (Entry entry : contest.entries()) {
            ConfigurationSection row = yaml.createSection("entries." + i++);
            row.set("uuid", entry.player().toString());
            row.set("name", entry.name());
            row.set("crop", entry.crop());
            row.set("score", entry.score());
            row.set("locked", entry.locked());
            row.set("profile", entry.profile() == null ? null : entry.profile().toString());
        }
        return yaml;
    }

    /** Read back what {@link #write} made. */
    public static Saved read(String yaml) throws InvalidConfigurationException {
        YamlConfiguration read = new YamlConfiguration();
        read.loadFromString(yaml);
        return read(read);
    }

    static Saved read(YamlConfiguration yaml) {
        if (!yaml.contains("event.id")) {
            return null;
        }
        ContestEvent event = new ContestEvent(yaml.getString("event.id"), yaml.getString("event.display-name"),
                yaml.getStringList("event.crops"), yaml.getInt("event.random-crops"), yaml.getLong("event.duration-ms"),
                yaml.getLong("event.countdown-ms"), yaml.getStringList("event.worlds"), yaml.getInt("event.weight"));
        List<Entry> entries = new ArrayList<>();
        ConfigurationSection rows = yaml.getConfigurationSection("entries");
        if (rows != null) {
            for (String key : rows.getKeys(false)) {
                ConfigurationSection row = rows.getConfigurationSection(key);
                if (row != null) {
                    entries.add(new Entry(UUID.fromString(row.getString("uuid", "")), row.getString("name", "?"),
                            row.getString("crop"), row.getLong("score"), row.getBoolean("locked"),
                            row.getString("profile") == null ? null : UUID.fromString(row.getString("profile"))));
                }
            }
        }
        Set<UUID> disqualified = new HashSet<>();
        yaml.getStringList("disqualified").forEach(id -> disqualified.add(UUID.fromString(id)));
        return new Saved(event, yaml.getStringList("crops"), yaml.getStringList("worlds"), yaml.getLong("start-at"),
                yaml.getLong("slot"), entries,
                new Boost(yaml.getDouble("boost.brackets", 1), yaml.getDouble("boost.medals", 1)), disqualified);
    }
}
