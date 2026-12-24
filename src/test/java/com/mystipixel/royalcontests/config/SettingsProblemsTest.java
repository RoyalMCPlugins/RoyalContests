package com.mystipixel.royalcontests.config;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SettingsProblemsTest {

    private static YamlConfiguration yaml(String text) throws Exception {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.loadFromString(text);
        return yaml;
    }

    @Test
    void theShippedConfigHasNone() throws Exception {
        try (var in = getClass().getClassLoader().getResourceAsStream("config.yml")) {
            assertEquals(List.of(), Settings.problems(yaml(new String(in.readAllBytes())), true));
            assertEquals(List.of(), Settings.problems(yaml(""), true));
        }
    }

    @Test
    void typosAreNamed() throws Exception {
        List<String> problems = Settings.problems(yaml("""
                schedule:
                  mode: intervall
                  interval: soon
                display:
                  type: BOSS_BAR
                  boss-bar:
                    color: orange
                requirements:
                  - placeholder: "%level%"
                    min: "10"
                  - placeholder: "%level%"
                    min: ten
                """), true);
        assertEquals(4, problems.size(), problems.toString());
        assertTrue(problems.get(0).contains("schedule.mode: 'intervall'"));
        assertTrue(problems.get(1).contains("orange"));
        assertTrue(problems.get(2).contains("schedule.interval: 'soon'"));
        assertTrue(problems.get(3).contains("entry 2"));
    }

    @Test
    void settingsThatNeedPlaceholderApiSaySo() throws Exception {
        List<String> problems = Settings.problems(yaml("""
                scoring:
                  mode: placeholder
                requirements:
                  - placeholder: "%level%"
                    min: 10
                """), false);
        assertEquals(2, problems.size(), problems.toString());
    }
}
