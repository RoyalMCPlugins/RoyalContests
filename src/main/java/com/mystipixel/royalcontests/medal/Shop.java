package com.mystipixel.royalcontests.medal;

import com.mystipixel.royalcommon.config.BadYamlException;
import com.mystipixel.royalcontests.config.YamlFile;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

/** What medals buy, from {@code shop.yml}. Off until {@code enabled} is true. */
public final class Shop {

    /** Longest item id the MySQL column holds. */
    private static final int MAX_ID = 64;

    /**
     * One thing for sale.
     *
     * @param section where its name, material and lore are
     * @param limit   how often a player (a profile, with RoyalSkyblock) can buy it; 0 is no limit
     */
    public record Item(String id, String name, ConfigurationSection section, Medals price, int limit,
                       List<String> commands, List<String> messages) {
    }

    private final YamlFile file;
    private final Logger logger;
    private List<Item> items = List.of();

    public Shop(Plugin plugin) throws BadYamlException {
        this.file = new YamlFile(plugin, "shop.yml", false);
        this.logger = plugin.getLogger();
        load();
    }

    public void reload() {
        file.reload();
        load();
    }

    public YamlFile file() {
        return file;
    }

    private void load() {
        List<Item> out = new ArrayList<>();
        ConfigurationSection root = file.yaml().getConfigurationSection("items");
        for (String id : root == null ? List.<String>of() : new ArrayList<>(root.getKeys(false))) {
            ConfigurationSection item = root.getConfigurationSection(id);
            if (item == null) {
                continue;
            }
            Medals price = Medals.read(item.getConfigurationSection("price"));
            List<String> commands = item.getStringList("commands");
            // a mistyped price must never make something free
            if (price.isNone() || commands.isEmpty() || id.length() > MAX_ID) {
                logger.warning("shop.yml: items." + id + (price.isNone() ? ": has no price in gold, silver or bronze"
                        : commands.isEmpty() ? ": has no commands" : ": the id is longer than " + MAX_ID + " characters")
                        + "; not for sale.");
                continue;
            }
            out.add(new Item(id, item.getString("name", id), item, price, Math.max(0, item.getInt("limit")),
                    commands, item.getStringList("messages")));
        }
        items = List.copyOf(out);
    }

    /** Whether there is a shop: it is switched on and sells something. */
    public boolean isOpen() {
        return file.yaml().getBoolean("enabled", false) && !items.isEmpty();
    }

    public List<Item> items() {
        return items;
    }
}
