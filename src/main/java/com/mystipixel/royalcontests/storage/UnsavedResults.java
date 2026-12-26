package com.mystipixel.royalcontests.storage;

import com.mystipixel.royalcommon.config.DataFile;
import com.mystipixel.royalcontests.storage.Records.PendingReward;
import com.mystipixel.royalcontests.storage.Records.Result;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Contest results the database refused, kept in {@code unsaved-results/} so nobody loses what they
 * earned. Each file is one contest; it is saved again at the next start and deleted once it is in.
 */
public final class UnsavedResults {

    private final File folder;
    private final Logger logger;

    public UnsavedResults(File dataFolder, Logger logger) {
        this.folder = new File(dataFolder, "unsaved-results");
        this.logger = logger;
    }

    /** One contest's placings read back from a file. */
    public record Saved(File file, List<Database.Placing> placings) {
    }

    /** Write a contest's placings to a new file. Any thread. Returns the file, or null if it failed. */
    public File write(List<Database.Placing> placings) {
        if (placings.isEmpty()) {
            return null;
        }
        YamlConfiguration yaml = new YamlConfiguration();
        for (int i = 0; i < placings.size(); i++) {
            ConfigurationSection row = yaml.createSection("placings." + i);
            Result r = placings.get(i).result();
            row.set("contest-id", r.contestId());
            row.set("event", r.event());
            row.set("crop", r.crop());
            row.set("uuid", r.player().toString());
            row.set("name", r.playerName());
            row.set("score", r.score());
            row.set("position", r.position());
            row.set("total", r.total());
            row.set("bracket", r.bracket());
            row.set("finished-at", r.finishedAt());
            row.set("profile", r.profile() == null ? null : r.profile().toString());
            PendingReward reward = placings.get(i).reward();
            if (reward != null) {
                ConfigurationSection w = row.createSection("reward");
                w.set("event-name", reward.eventName());
                w.set("bracket-display", reward.bracketDisplay());
                w.set("personal-best", reward.personalBest());
                w.set("actions", reward.actions());
                w.set("timestamp", reward.timestamp());
                w.set("profile", reward.profile() == null ? null : reward.profile().toString());
            }
        }
        String contestId = placings.get(0).result().contestId().replaceAll("[^A-Za-z0-9_.@-]", "_");
        File file = new File(folder, contestId + "-" + System.currentTimeMillis() + ".yml");
        try {
            if (!folder.isDirectory() && !folder.mkdirs()) {
                throw new IOException("could not create " + folder);
            }
            DataFile.of(folder, file.getName()).save(yaml);   // whole or not at all
            return file;
        } catch (IOException failed) {
            logger.log(Level.SEVERE, "Could not write unsaved contest results to " + file, failed);
            return null;
        }
    }

    public boolean any() {
        String[] files = folder.list((dir, name) -> name.endsWith(".yml"));
        return files != null && files.length > 0;
    }

    /** Every waiting file, oldest first. Files that can't be read are logged and left in place. */
    public List<Saved> readAll() {
        File[] files = folder.listFiles((dir, name) -> name.endsWith(".yml"));
        List<Saved> out = new ArrayList<>();
        if (files == null) {
            return out;
        }
        Arrays.sort(files, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        for (File file : files) {
            try {
                out.add(new Saved(file, read(file)));
            } catch (IOException | InvalidConfigurationException | RuntimeException broken) {
                logger.log(Level.SEVERE, "Could not read unsaved contest results in " + file
                        + "; it is left in place for staff.", broken);
            }
        }
        return out;
    }

    static List<Database.Placing> read(File file) throws IOException, InvalidConfigurationException {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.load(file);
        ConfigurationSection root = yaml.getConfigurationSection("placings");
        List<Database.Placing> out = new ArrayList<>();
        if (root == null) {
            return out;
        }
        for (String key : root.getKeys(false)) {
            ConfigurationSection row = root.getConfigurationSection(key);
            if (row == null) {
                continue;
            }
            UUID player = UUID.fromString(row.getString("uuid", ""));
            Result result = new Result(row.getString("contest-id"), row.getString("event"), row.getString("crop"),
                    player, row.getString("name"), row.getLong("score"), row.getInt("position"),
                    row.getInt("total"), row.getString("bracket"), row.getLong("finished-at"),
                    // files of 2026.52.1 and older have it only beside the reward
                    Database.uuid(row.getString("profile", row.getString("reward.profile"))));
            ConfigurationSection w = row.getConfigurationSection("reward");
            PendingReward reward = w == null ? null : new PendingReward(-1, player, result.playerName(),
                    w.getString("event-name", result.event()), result.crop(), result.score(),
                    w.getLong("personal-best", result.score()), result.bracket(),
                    w.getString("bracket-display", result.bracket()), result.position(), result.total(),
                    w.getStringList("actions"), w.getLong("timestamp", result.finishedAt()),
                    Database.uuid(w.getString("profile")));
            out.add(new Database.Placing(result, reward));
        }
        return out;
    }
}
