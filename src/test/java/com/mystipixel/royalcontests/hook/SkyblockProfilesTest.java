package com.mystipixel.royalcontests.hook;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SkyblockProfilesTest {

    private final UUID main = UUID.randomUUID();
    private final UUID ironman = UUID.randomUUID();

    @Test
    void aRewardIsOnlyForTheProfileItWasEarnedOn() {
        assertTrue(SkyblockProfiles.canReceive(true, main, main));
        assertFalse(SkyblockProfiles.canReceive(true, ironman, main));
        assertTrue(SkyblockProfiles.canReceive(true, ironman, null), "from before profiles were stored");
    }

    @Test
    void nothingWhileAProfileIsLoading() {
        assertFalse(SkyblockProfiles.canReceive(true, null, main));
        assertFalse(SkyblockProfiles.canReceive(true, null, null));
    }

    @Test
    void withoutRoyalSkyblockEverythingIsThePlayers() {
        assertTrue(SkyblockProfiles.canReceive(false, null, null));
        assertTrue(SkyblockProfiles.canReceive(false, null, main));
    }
}
