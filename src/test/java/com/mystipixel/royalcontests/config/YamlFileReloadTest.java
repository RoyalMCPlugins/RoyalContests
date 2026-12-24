package com.mystipixel.royalcontests.config;

import com.mystipixel.royalcommon.config.BadYamlException;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class YamlFileReloadTest {

    // a plugin with a data folder and no bundled files
    private static Plugin plugin(Path folder) {
        return (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(), new Class<?>[]{Plugin.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getDataFolder" -> folder.toFile();
                    case "getResource" -> null;
                    case "getLogger" -> Logger.getLogger("test");
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    @Test
    void aTypoOnReloadKeepsTheLastGoodCopy(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("brackets-test.yml");
        Files.writeString(file, "brackets:\n  gold:\n    top-positions: 3\n");
        YamlFile yaml = new YamlFile(plugin(dir), "brackets-test.yml", false);
        assertEquals(3, yaml.yaml().getInt("brackets.gold.top-positions"));

        Files.writeString(file, "brackets:\n  gold:\n    top-positions: [3\n");
        assertFalse(yaml.reload());
        assertEquals(3, yaml.yaml().getInt("brackets.gold.top-positions"));
        assertTrue(yaml.problem().contains("brackets-test.yml"));

        Files.writeString(file, "brackets:\n  gold:\n    top-positions: 4\n");
        assertTrue(yaml.reload());
        assertEquals(4, yaml.yaml().getInt("brackets.gold.top-positions"));
        assertNull(yaml.problem());
    }

    @Test
    void aTypoAtStartupStopsThePluginButNotForTextFiles(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("config-test.yml");
        Files.writeString(file, "storage: [mysql\n");
        assertThrows(BadYamlException.class, () -> new YamlFile(plugin(dir), "config-test.yml", true));
        assertEquals("storage: [mysql\n", Files.readString(file), "the admin's file is never rewritten");

        YamlFile text = YamlFile.text(plugin(dir), "config-test.yml");
        assertTrue(text.problem().contains("config-test.yml"));
        Files.writeString(file, "storage: mysql\n");
        assertTrue(text.reload());
        assertEquals("mysql", text.yaml().getString("storage"));
    }
}
