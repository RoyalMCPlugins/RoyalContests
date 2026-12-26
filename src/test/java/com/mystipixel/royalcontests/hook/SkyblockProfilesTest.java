package com.mystipixel.royalcontests.hook;

import com.mystipixel.royalcommon.profile.ProfileScope;
import com.mystipixel.royalcommon.profile.ProfileScope.Outcome;
import com.mystipixel.royalcommon.profile.Skyblock.State;
import com.mystipixel.royalcommon.profile.testing.PretendSkyblock;
import com.mystipixel.royalcommon.storage.MainQueue;
import com.mystipixel.royalcontests.medal.Medals;
import com.mystipixel.royalcontests.storage.Database;
import com.mystipixel.royalcontests.storage.DatabaseTestAccess;
import com.mystipixel.royalcontests.storage.Records.PendingReward;
import com.mystipixel.royalcontests.storage.Records.Result;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

// the real helper and a real SQLite database under a pretended RoyalSkyblock; the test thread is the main thread
class SkyblockProfilesTest {

    private static final Logger LOG = Logger.getLogger("SkyblockProfilesTest");

    @TempDir
    Path dir;
    private final UUID player = UUID.randomUUID();
    private final UUID mate = UUID.randomUUID();
    private final List<String> told = new ArrayList<>();
    private File folder;
    private Database database;
    private MainQueue main;
    private SkyblockProfiles profiles;
    private int contest;

    @BeforeEach
    void folder() throws Exception {
        folder = Files.createDirectories(dir.resolve("plugins/RoyalContests")).toFile();
    }

    @AfterEach
    void close() {
        if (database != null) {
            profiles.stop();
            database.close();
        }
    }

    // one start of the server; what the last one didn't finish is not finished here either
    private PretendSkyblock boot(PretendSkyblock skyblock) throws Exception {
        close();
        database = new Database(DatabaseTestAccess.plugin(folder));
        database.open(null);
        main = new MainQueue(task -> { }, LOG);
        profiles = new SkyblockProfiles();
        profiles.start(ProfileScope.builder(folder, LOG).skyblock(skyblock).mainThread(main), database, id -> 0, "one", LOG,
                new SkyblockProfiles.Changes() {
                    @Override
                    public CompletableFuture<?> arrived(UUID who, UUID profile) {
                        return profile == null ? CompletableFuture.completedFuture(null) : database.forgetMove(who, profile);
                    }

                    @Override
                    public void moved(UUID who, UUID from, UUID toPlayer, UUID to) {
                        told.add("moved");
                    }

                    @Override
                    public void lost(UUID who) {
                        told.add("lost");
                    }

                    @Override
                    public void oldThingsWait(UUID who) {
                        told.add("wait");
                    }

                    @Override
                    public void oldThingsMoved(UUID who, boolean here) {
                        told.add(here ? "moved here" : "moved elsewhere");
                    }
                });
        settle(skyblock);
        return skyblock;
    }

    private void settle(PretendSkyblock skyblock) {
        for (int i = 0; i < 10; i++) {
            database.onWorker(() -> { }).join();
            skyblock.settle();
            main.drain();
        }
    }

    private <T> T answer(PretendSkyblock skyblock, CompletableFuture<T> future) {
        for (int i = 0; i < 100 && !future.isDone(); i++) {
            settle(skyblock);
        }
        return future.getNow(null);
    }

    // a contest result with a reward, on a profile
    private int earn(UUID who, UUID profile) {
        String id = "summer@" + ++contest;
        Result result = new Result(id, "summer", "wheat", who, "Steve", 100, 1, 1, "gold", contest, profile);
        return database.record(List.of(new Database.Placing(result, new PendingReward(-1, who, "Steve", "Summer", "wheat", 100,
                100, "gold", "Gold", 1, 1, List.of("say hi"), contest, profile))), rank -> 0).join().get(0).rewardId();
    }

    private List<UUID> rewards(UUID who) {
        return database.pending(who).join().stream().map(PendingReward::profile).toList();
    }

    private int contests(UUID who, UUID profile) {
        var stats = database.stats(who).join().get(profile);
        return stats == null ? 0 : stats.get("wheat").contests();
    }

    @Test
    void withoutRoyalSkyblockEverythingIsThePlayers() throws Exception {
        PretendSkyblock none = boot(new PretendSkyblock(State.ABSENT));
        none.joinWithoutProfile(player);
        assertFalse(profiles.used());
        assertNull(profiles.notNow(player));
        assertNull(profiles.active(player));
        assertTrue(profiles.canReceive(player, null));
        assertFalse(profiles.canReceive(player, UUID.randomUUID()));
        earn(player, null);
        boot(none);
        assertEquals(java.util.Collections.singletonList(null), rewards(player));
        assertEquals(1, contests(player, null));
        assertEquals(List.of(), told);
    }

    @Test
    void aRewardIsOnlyForTheProfileItWasEarnedOn() throws Exception {
        PretendSkyblock skyblock = boot(new PretendSkyblock());
        UUID main = skyblock.create(player, "normal");
        UUID ironman = skyblock.create(player, "ironman");
        skyblock.startJoining(player);
        assertEquals("profile-loading", profiles.notNow(player));
        assertFalse(profiles.canReceive(player, main));
        assertFalse(profiles.canReceive(player, Database.ANY_PROFILE));
        skyblock.join(player, main);
        settle(skyblock);
        assertNull(profiles.notNow(player));
        assertTrue(profiles.canReceive(player, main));
        assertTrue(profiles.canReceive(player, Database.ANY_PROFILE));
        assertFalse(profiles.canReceive(player, null), "that waits to be moved");
        assertTrue(skyblock.switchTo(player, ironman));
        settle(skyblock);
        assertFalse(profiles.canReceive(player, main));
        assertEquals("Profile " + 0, answer(skyblock, profiles.names(player)).getOrDefault(UUID.randomUUID(), "Profile 0"));
        assertEquals(Set.of(main, ironman), answer(skyblock, profiles.names(player)).keySet());
    }

    @Test
    void whatWasThereBeforeGoesToTheOldestProfileOnce() throws Exception {
        PretendSkyblock skyblock = boot(new PretendSkyblock(State.ABSENT));
        earn(player, null);
        int stuck = earn(player, null);
        database.claim(stuck, player, null).join();
        database.changeMedals(player, null, new Medals(3, 0, 0)).join();

        skyblock.setState(State.RUNNING);
        boot(skyblock);
        UUID ironman = skyblock.create(player, "ironman");
        UUID oldest = skyblock.create(player, "normal");
        skyblock.join(player, ironman);
        settle(skyblock);
        assertEquals(List.of("moved elsewhere"), told);
        for (int start = 0; start < 2; start++) {
            assertEquals(List.of(oldest), rewards(player));
            assertEquals(Map.of(oldest, new Medals(3, 0, 0)), database.medals(player).join());
            assertEquals(2, contests(player, oldest));
            assertEquals(0, contests(player, null));
            boot(skyblock);
            skyblock.quit(player);
            skyblock.join(player, oldest);
            settle(skyblock);
        }
        // the crash that left it half claimed was before RoyalSkyblock
        assertTrue(database.settleStuck(stuck, true).join());
        assertEquals(List.of(oldest, oldest), rewards(player));
        assertEquals(List.of(), answer(skyblock, profiles.scope().oldData(10)));
    }

    @Test
    void anUpdateMovesTheRecordsOfAServerThatHadProfilesAlready() throws Exception {
        PretendSkyblock skyblock = new PretendSkyblock();
        UUID main = skyblock.create(player, "normal");
        // as 2026.52.1 left it: rewards and medals per profile, records per player
        boot(new PretendSkyblock(State.ABSENT));
        earn(player, null);
        database.changeMedals(player, main, new Medals(1, 0, 0)).join();
        profiles.stop();
        DatabaseTestAccess.run(database, "DROP TABLE royalcontests_profile_state");
        Files.deleteIfExists(folder.toPath().resolve("royalskyblock-seen.yml"));

        boot(skyblock);
        skyblock.join(player, main);
        settle(skyblock);
        assertEquals(1, contests(player, main));
        assertEquals(List.of(main), rewards(player));
    }

    @Test
    void onlyAnIronmanProfileMeansWaiting() throws Exception {
        PretendSkyblock skyblock = boot(new PretendSkyblock(State.ABSENT));
        earn(player, null);
        skyblock.setState(State.RUNNING);
        boot(skyblock);
        UUID ironman = skyblock.create(player, "ironman");
        skyblock.join(player, ironman);
        settle(skyblock);
        assertEquals(List.of("wait"), told);
        assertFalse(profiles.canReceive(player, null));
        UUID normal = skyblock.create(player, "normal");
        skyblock.switchTo(player, normal);
        settle(skyblock);
        assertEquals(List.of(normal), rewards(player));
        assertEquals(List.of("wait", "moved here"), told);
    }

    @Test
    void closedWhileRoyalSkyblockIsMissing() throws Exception {
        PretendSkyblock skyblock = boot(new PretendSkyblock());
        UUID main = skyblock.create(player, "normal");
        skyblock.join(player, main);
        settle(skyblock);
        assertNull(profiles.notNow(player));
        earn(player, main);

        PretendSkyblock gone = boot(new PretendSkyblock(State.ABSENT));
        gone.joinWithoutProfile(player);
        assertTrue(profiles.used());
        assertEquals("profile-closed", profiles.notNow(player));
        assertFalse(profiles.canReceive(player, main));
        assertFalse(profiles.canReceive(player, null));

        // staff say it was removed for good
        assertTrue(profiles.scope().confirmRemoval("Console"));
        boot(gone);
        assertFalse(profiles.used());
        assertNull(profiles.notNow(player));
        assertFalse(profiles.canReceive(player, main), "until it is handed back");
        assertEquals(Set.of(main), database.profilesOf(player).join());
        assertEquals(Outcome.MOVED, answer(gone, profiles.scope().handBack(player, main)));
        assertEquals(Outcome.NOTHING_THERE, answer(gone, profiles.scope().handBack(player, main)));
        assertEquals(java.util.Collections.singletonList(null), rewards(player));
        assertEquals(1, contests(player, null));
    }

    @Test
    void aFormerCoopMembersThingsChangeHandsOnce() throws Exception {
        PretendSkyblock skyblock = boot(new PretendSkyblock());
        UUID coop = skyblock.create(mate, "normal");
        UUID solo = skyblock.create(player, "normal");
        skyblock.addMember(coop, player);
        skyblock.join(player, coop);
        skyblock.join(mate, coop);
        settle(skyblock);
        earn(player, coop);
        int claiming = earn(player, coop);
        database.changeMedals(player, coop, new Medals(2, 0, 0)).join();
        // the claim's answer comes after they were kicked
        assertTrue(database.claim(claiming, player, coop).join());
        skyblock.kick(coop, player, solo);
        assertEquals("profile-loading", profiles.notNow(player), "until their things are there");
        assertTrue(database.unclaim(claiming, player).join());
        settle(skyblock);
        assertNull(profiles.notNow(player));
        assertEquals(List.of(solo, solo), rewards(player));
        assertEquals(Map.of(solo, new Medals(2, 0, 0)), database.medals(player).join());
        assertEquals(List.of("moved"), told);
        boot(skyblock);
        assertEquals(List.of(solo, solo), rewards(player));

        // gone with the profile
        skyblock.quit(player);
        skyblock.delete(solo);
        settle(skyblock);
        assertEquals(List.of(), rewards(player));
        assertEquals(Map.of(), database.medals(player).join());
    }

    @Test
    void aMoveCutOffByACrashIsFinishedAtTheNextStart() throws Exception {
        PretendSkyblock skyblock = boot(new PretendSkyblock());
        UUID coop = skyblock.create(mate, "normal");
        skyblock.addMember(coop, player);
        skyblock.join(player, coop);
        skyblock.join(mate, coop);
        settle(skyblock);
        earn(player, coop);
        database.changeMedals(player, coop, new Medals(1, 0, 0)).join();
        skyblock.quit(player);
        skyblock.removeMember(coop, player, true);
        settle(skyblock);
        // the database can't be used when it is claimed, and the server stops
        DatabaseTestAccess.run(database, "ALTER TABLE medals RENAME TO medals_away");
        skyblock.claim(coop, player, mate);
        settle(skyblock);
        assertEquals(List.of(coop), rewards(player), "all of it or nothing");
        DatabaseTestAccess.run(database, "ALTER TABLE medals_away RENAME TO medals");
        for (int start = 0; start < 2; start++) {
            boot(skyblock);
            assertEquals(List.of(), rewards(player));
            assertEquals(List.of(coop), rewards(mate));
            assertEquals(Map.of(coop, new Medals(1, 0, 0)), database.medals(mate).join());
            assertEquals(0, contests(mate, coop), "their record is not the mate's");
        }
    }

    @Test
    void nothingIsEarnedOnAProfileBeforeItIsStoredThatTheyAreBack() throws Exception {
        PretendSkyblock skyblock = boot(new PretendSkyblock());
        UUID coop = skyblock.create(mate, "normal");
        UUID solo = skyblock.create(player, "normal");
        skyblock.addMember(coop, player);
        skyblock.join(player, coop);
        settle(skyblock);
        skyblock.kick(coop, player, solo);
        settle(skyblock);
        DatabaseTestAccess.run(database, "ALTER TABLE profile_moves RENAME TO moves_away");
        skyblock.addMember(coop, player);
        assertTrue(skyblock.switchTo(player, coop));
        settle(skyblock);
        assertEquals("profile-loading", profiles.notNow(player));
        assertNull(profiles.active(player));
        assertFalse(profiles.isOn(player, coop));
        DatabaseTestAccess.run(database, "ALTER TABLE moves_away RENAME TO profile_moves");
        Thread.sleep(3_100);
        profiles.notNow(player);
        settle(skyblock);
        assertNull(profiles.notNow(player));
        earn(player, coop);
        assertEquals(List.of(coop), rewards(player));
        assertEquals(1, contests(player, coop));

        // left once more: now it does go along
        skyblock.kick(coop, player, solo);
        settle(skyblock);
        earn(player, coop);
        assertEquals(List.of(solo, solo), rewards(player));
    }

    @Test
    void aContestFromBeforeThatIsStoredLateIsMovedToo() throws Exception {
        PretendSkyblock skyblock = boot(new PretendSkyblock());
        UUID main = skyblock.create(player, "normal");
        skyblock.join(player, main);
        settle(skyblock);
        earn(player, null);
        UUID other = skyblock.create(mate, "normal");
        earn(mate, null);
        boot(skyblock);
        skyblock.quit(player);
        skyblock.join(player, main);
        skyblock.join(mate, other);
        settle(skyblock);
        assertEquals(List.of(main), rewards(player));
        assertEquals(1, contests(player, main));
        assertEquals(List.of(other), rewards(mate), "still moved by itself");
    }
}
