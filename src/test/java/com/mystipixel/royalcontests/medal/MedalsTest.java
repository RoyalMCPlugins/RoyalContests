package com.mystipixel.royalcontests.medal;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MedalsTest {

    private static Medals read(String yaml) throws Exception {
        YamlConfiguration parsed = new YamlConfiguration();
        parsed.loadFromString(yaml);
        return Medals.read(parsed, "price");
    }

    @Test
    void aTypoIsAnErrorAndNotADiscount() throws Exception {
        assertEquals(new Medals(3, 0, 1), read("price: {gold: 3, bronze: 1}"));
        assertEquals(Medals.NONE, read("name: x"));
        for (String wrong : List.of("price: {bronze: 1, sliver: 9}", "price: {gold: '3', bronze: 1}",
                "price: {gold: -1}", "price: 5")) {
            assertThrows(IllegalArgumentException.class, () -> read(wrong), wrong);
        }
    }

    @Test
    void medalsSurviveBeingStoredWithAReward() {
        assertEquals(new Medals(3, 0, 1), Medals.in(List.of("say hi", new Medals(3, 0, 1).action())));
        assertEquals(Medals.NONE, Medals.in(List.of("say hi")));
    }
}
