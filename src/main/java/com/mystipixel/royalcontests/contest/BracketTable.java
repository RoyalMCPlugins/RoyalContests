package com.mystipixel.royalcontests.contest;

import com.mystipixel.royalcommon.config.BadYamlException;
import com.mystipixel.royalcontests.config.YamlFile;
import com.mystipixel.royalcontests.medal.Medals;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The reward brackets, best first, from {@code brackets.yml}.
 *
 * <p>File order is ladder order: the first bracket a player reaches is theirs.
 */
public final class BracketTable {

    private final YamlFile file;
    private final java.util.logging.Logger logger;
    // replaced whole on a reload, never changed: the database worker reads it too
    private volatile List<Bracket> brackets = List.of();

    public BracketTable(Plugin plugin) throws BadYamlException {
        this.file = new YamlFile(plugin, "brackets.yml", false);
        this.logger = plugin.getLogger();
        load();
    }

    /** Read the file again; when it can't be read, the last good copy stays in use. */
    public void reload() {
        file.reload();
        load();
    }

    public YamlFile file() {
        return file;
    }

    private void load() {
        List<Bracket> brackets = new ArrayList<>();
        ConfigurationSection root = file.yaml().getConfigurationSection("brackets");
        if (root == null) {
            this.brackets = List.of();
            return;
        }
        for (String id : root.getKeys(false)) {
            ConfigurationSection b = root.getConfigurationSection(id);
            if (b == null) {
                continue;
            }
            if (id.length() > com.mystipixel.royalcontests.storage.Database.MAX_BRACKET_ID) {
                logger.warning("brackets." + id + ": the id is longer than "
                        + com.mystipixel.royalcontests.storage.Database.MAX_BRACKET_ID
                        + " characters, which MySQL storage can't hold; results with it would be refused. Shorten it.");
            }
            brackets.add(new Bracket(id.toLowerCase(Locale.ROOT),
                    b.getString("display-name", id),
                    b.getDouble("top-percent", 0),
                    b.getInt("top-positions", 0),
                    Math.max(0, b.getInt("min-participants", 0)),
                    b.getStringList("commands"),
                    b.getStringList("messages"),
                    medals(id, b)));
        }
        this.brackets = List.copyOf(brackets);
    }

    private Medals medals(String id, ConfigurationSection bracket) {
        try {
            return Medals.read(bracket, "medals");
        } catch (IllegalArgumentException wrong) {
            logger.warning("brackets.yml: " + id + ": " + wrong.getMessage() + "; the bracket gives no medals.");
            return Medals.NONE;
        }
    }

    public List<Bracket> all() {
        return brackets;
    }

    public Bracket get(String id) {
        for (Bracket bracket : brackets) {
            if (bracket.id().equalsIgnoreCase(id)) {
                return bracket;
            }
        }
        return null;
    }

    /** A bracket's place in the ladder, 0 being best; unknown ids rank below every real one. */
    public int rank(String id) {
        return rank(brackets, id);
    }

    /** {@link #rank(String)} in a ladder of its own, such as a finished contest's. */
    public static int rank(List<Bracket> brackets, String id) {
        for (int i = 0; i < brackets.size(); i++) {
            if (brackets.get(i).id().equalsIgnoreCase(id)) {
                return i;
            }
        }
        return Integer.MAX_VALUE;
    }
}
