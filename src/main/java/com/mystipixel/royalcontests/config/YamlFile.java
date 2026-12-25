package com.mystipixel.royalcontests.config;

import com.mystipixel.royalcommon.config.MissingKeys;
import com.mystipixel.royalcommon.config.BadYamlException;
import com.mystipixel.royalcommon.config.ConfigFile;
import com.mystipixel.royalcommon.config.Yaml;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * One editable YAML file in the plugin folder, on royal-common's {@link ConfigFile}.
 *
 * <p>Fixed-shape files (config, messages, menus) use the shipped copy as defaults, so a new setting never
 * reads blank. List files (crops, events, brackets) don't, or an entry the admin deleted would come back.
 *
 * <p>A file that fails to parse is never overwritten, and on a reload the last good copy stays in use. At
 * startup a broken file stops the plugin, since the shipped one would mean another database, another
 * schedule or other rewards. Only text files ({@link #text}) run on the shipped copy until they are fixed.
 */
public class YamlFile {

    private final Plugin plugin;
    private final ConfigFile file;
    // the shipped copy, while a broken text file has never been read; null otherwise
    private YamlConfiguration shipped;
    private String problem;

    /** @throws BadYamlException when the admin's file does not parse; the plugin must not start then */
    public YamlFile(Plugin plugin, String name, boolean withDefaults) throws BadYamlException {
        this.plugin = plugin;
        this.file = ConfigFile.of(plugin, name).defaultsFromJar(withDefaults).build();
        file.load();
    }

    /** For files of text only: a broken one is reported, and the shipped copy used until it is fixed. */
    protected YamlFile(Plugin plugin, String name) {
        this.plugin = plugin;
        this.file = ConfigFile.of(plugin, name).build();
        try {
            file.load();
        } catch (BadYamlException broken) {
            problem = broken.getMessage();
            plugin.getLogger().severe(problem + ". The shipped copy is in use until it is fixed.");
            shipped = bundled();
        }
    }

    public static YamlFile text(Plugin plugin, String name) {
        return new YamlFile(plugin, name);
    }

    /**
     * Adds settings that are newer than the admin's file to it, with their comments. At startup only.
     *
     * @param leftOut settings that are never added, because a file without them means something
     */
    protected void addNewSettings(String... leftOut) {
        MissingKeys.in(file).leaveOut(leftOut).applyAndLog();
    }

    /** Read the file again. False when it could not be read; the copy from before stays in use. */
    public boolean reload() {
        ConfigFile.Reload result = file.reload();
        problem = result.problem();
        if (result.ok()) {
            shipped = null;
        }
        return result.ok();
    }

    /** What was wrong with the file the last time it was read, on one line, or null. */
    public String problem() {
        return problem;
    }

    public YamlConfiguration yaml() {
        return shipped != null ? shipped : file.yaml();
    }

    public String name() {
        return file.name();
    }

    private YamlConfiguration bundled() {
        try (InputStream in = plugin.getResource(file.name())) {
            return in == null ? new YamlConfiguration()
                    : Yaml.parse(new InputStreamReader(in, StandardCharsets.UTF_8), file.name());
        } catch (IOException | BadYamlException unreadable) {
            return new YamlConfiguration();
        }
    }
}
