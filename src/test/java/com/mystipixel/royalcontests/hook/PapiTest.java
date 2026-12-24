package com.mystipixel.royalcontests.hook;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PapiTest {

    private static final String PLACEHOLDER = "%aurora_collections_farming_wheat_count_raw%";

    @Test
    void readsResolvedNumbers() {
        assertEquals(1250.0, Papi.readNumber(PLACEHOLDER, "1,250"));
        assertEquals(0.0, Papi.readNumber(PLACEHOLDER, "0"));
    }

    @Test
    void readsTheFirstNumberOnly() {
        assertEquals(12.0, Papi.parseNumber("12 / 50"));
        assertEquals(5.0, Papi.parseNumber("\u00a76Level 5"));
        assertEquals(5.0, Papi.parseNumber("&#12ab34Level 5"));
        assertEquals(12.0, Papi.parseNumber("Level 12"));
        assertEquals(1200.0, Papi.parseNumber("1.2k"));
        assertEquals(2_500_000.0, Papi.parseNumber("2.5M coins"));
        assertEquals(1_500_000.0, Papi.parseNumber("1.5m"));
        assertEquals(30.0, Papi.parseNumber("30m"));
        assertEquals(10.0, Papi.parseNumber("10m 5s"));
        assertEquals(1250.0, Papi.parseNumber("1 250"));
        assertEquals(100_000.0, Papi.parseNumber("1,00,000"));
        assertEquals(12_000_000.0, Papi.parseNumber("1.2E7"));
        assertEquals(5.0, Papi.parseNumber("5 melons"));
        assertEquals(5.0, Papi.parseNumber("5kg"));
        assertEquals(1_250_000.5, Papi.parseNumber("1,250,000.5"));
        assertEquals(-3.0, Papi.parseNumber("-3"));
        assertEquals(7.0, Papi.parseNumber("wheat-7"));
        assertEquals(1234567.0, Papi.parseNumber("1234567"));
        assertTrue(Double.isNaN(Papi.parseNumber("")));
        assertTrue(Double.isNaN(Papi.parseNumber("-")));
    }

    @Test
    void unresolvedIsNotANumber() {
        assertTrue(Double.isNaN(Papi.readNumber(PLACEHOLDER, PLACEHOLDER)));
        assertTrue(Double.isNaN(Papi.readNumber(PLACEHOLDER, null)));
        assertTrue(Double.isNaN(Papi.readNumber(PLACEHOLDER, "")));
        assertTrue(Double.isNaN(Papi.readNumber(PLACEHOLDER, "  ")));
        assertTrue(Double.isNaN(Papi.readNumber(PLACEHOLDER, "%statistic_mine_block:WHEAT_2%")));
        assertTrue(Double.isNaN(Papi.readNumber(PLACEHOLDER, "loading")));
    }
}
