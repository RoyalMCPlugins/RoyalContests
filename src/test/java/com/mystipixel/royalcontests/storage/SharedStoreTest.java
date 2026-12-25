package com.mystipixel.royalcontests.storage;

import com.mystipixel.royalcontests.contest.SharedScores;
import com.mystipixel.royalcontests.contest.SharedScores.Score;
import com.mystipixel.royalcontests.storage.Records.PendingReward;
import com.mystipixel.royalcontests.storage.Records.Result;
import com.mystipixel.royalcontests.storage.SharedStore.Origin;
import com.mystipixel.royalcontests.storage.SharedStore.Update;
import com.mystipixel.royalcontests.storage.SharedStore.View;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Two servers on one database. */
class SharedStoreTest {

    private static final String ID = "summer@1";

    @TempDir
    Path dir;
    private Database firstDatabase;
    private Database secondDatabase;
    private SharedStore first;
    private SharedStore second;
    private final List<List<Database.Placing>> kept = new ArrayList<>();
    private final UUID player = UUID.randomUUID();

    @BeforeEach
    void open() throws Exception {
        var storage = DatabaseTest.mysql();
        firstDatabase = new Database(DatabaseTest.plugin(dir.toFile()));
        firstDatabase.open(storage);
        secondDatabase = new Database(DatabaseTest.plugin(dir.toFile()));
        secondDatabase.open(storage);
        first = new SharedStore(firstDatabase, "first", "port 1", placings -> {
            kept.add(placings);
            return new File("kept.yml");
        });
        first.open();
        second = new SharedStore(secondDatabase, "second", "port 2", placings -> null);
        second.open();
    }

    @AfterEach
    void close() {
        firstDatabase.close();
        secondDatabase.close();
    }

    private View sync(SharedStore store, String contest, boolean closed, Score... scores) {
        return store.sync(new Update(contest, List.of(scores), closed), "files", this::placings, id -> 0, false).join();
    }

    private List<Database.Placing> placings(List<Score> scores, List<SharedScores.Out> outs, long finishedAt) {
        return SharedScores.merge(scores, outs, true).stream().map(e -> new Database.Placing(
                new Result(ID, "summer", e.crop(), e.player(), e.name(), e.score(), 1, 1, "gold", finishedAt),
                new PendingReward(-1, e.player(), e.name(), "Summer", e.crop(), e.score(), e.score(), "gold", "Gold", 1, 1,
                        List.of("say hi"), finishedAt, e.profile()))).toList();
    }

    private Score score(String server, long score) {
        return new Score(server, player, "Steve", "wheat", null, 5, score);
    }

    private long now() {
        return System.currentTimeMillis();
    }

    private boolean begin(SharedStore store, Origin origin, long length, long revision) {
        return store.begin(ID, "header", origin, now(), now() + length, revision).join();
    }

    @Test
    void onlyOneServerStartsAContest() {
        long revision = sync(first, null, false).schedule().revision();
        List<CompletableFuture<Boolean>> tries = new ArrayList<>();
        for (SharedStore store : List.of(first, second)) {
            tries.add(store.begin("summer@" + tries.size(), "header", Origin.INTERVAL, now(), now() + 60_000, revision));
        }
        assertEquals(1, tries.stream().filter(CompletableFuture::join).count());
        assertEquals(sync(first, null, false).open(), sync(second, null, false).open());
    }

    @Test
    void aPlanFromBeforeTheScheduleMovedOnIsRefused() {
        long revision = sync(first, null, false).schedule().revision();
        assertTrue(begin(first, Origin.INTERVAL, 60_000, revision));
        assertTrue(first.cancel(ID).join());
        assertFalse(second.cancel(ID).join(), "it is cancelled already");
        assertFalse(begin(second, Origin.INTERVAL, 60_000, revision));
        assertTrue(begin(second, Origin.MANUAL, 60_000, -1), "staff may start one at any time");
    }

    @Test
    void scoresOfBothServersEndUpInOneResult() {
        begin(first, Origin.INTERVAL, 60_000, -1);
        sync(first, ID, false, score("first", 30));
        sync(first, ID, false, score("first", 40));
        assertEquals(List.of(score("first", 40)), sync(second, ID, false).scores(), "stored twice, counted once");
        sync(second, ID, false, score("second", 2));
        assertTrue(second.stop(ID).join());

        View waiting = sync(first, ID, true);
        assertEquals(SharedStore.OPEN, waiting.mine().state(), "the other server's last scores are still to come");
        View ended = sync(second, ID, true, score("second", 3));
        assertEquals(SharedStore.ENDED, ended.mine().state());
        assertNull(ended.open());
        assertEquals(43, ended.outcome().get(0).result().score());

        View told = sync(first, ID, true);
        assertEquals(ended.outcome(), told.outcome(), "both announce the same");
        assertEquals(1, firstDatabase.pending(player).join().size(), "one reward");
        assertEquals(told.outcome().get(0).recorded().rewardId(), firstDatabase.pending(player).join().get(0).id());
        assertTrue(told.outcome().get(0).recorded().newBest());
        assertEquals(1, firstDatabase.history(player, 10).join().size());
        assertTrue(told.schedule().lastSlot() > 0, "the slot is used up");
    }

    @Test
    void bothEndingItAtOncePaysOnce() {
        for (int round = 0; round < 10; round++) {
            begin(first, Origin.BREAK, 0, -1);
            sync(first, ID, false, score("first", 30));
            var a = first.sync(new Update(ID, List.of(), true), "files", this::placings, id -> 0, false);
            var b = second.sync(new Update(ID, List.of(), true), "files", this::placings, id -> 0, false);
            a.join();
            b.join();
            assertEquals(SharedStore.ENDED, sync(first, ID, true).mine().state());
            assertEquals(round + 1, firstDatabase.pending(player).join().size());
        }
        assertEquals(10, sync(first, null, false).schedule().breakIndex());
    }

    @Test
    void aServerThatLeftIsNotWaitedForAndItsScoresCount() {
        begin(first, Origin.INTERVAL, 0, -1);
        sync(second, ID, false, score("second", 5));
        second.leave(new Update(ID, List.of(score("second", 9)), false)).join();
        assertEquals(9, sync(first, ID, true).outcome().get(0).result().score());
    }

    @Test
    void aContestNobodySawEndIsDroppedOnRequest() {
        begin(first, Origin.INTERVAL, -5_000, -1);
        View view = second.sync(new Update(ID, List.of(), true), "files", this::placings, id -> 0, true).join();
        assertEquals(SharedStore.CANCELLED, view.mine().state());
    }

    @Test
    void takingAPlayerOutIsSeenEverywhere() {
        begin(first, Origin.INTERVAL, 60_000, -1);
        assertTrue(first.toggleOut(ID, player, "Steve").join());
        assertTrue(sync(second, ID, false).outs().get(0).out());
        assertFalse(second.toggleOut(ID, player, "Steve").join());
        assertFalse(sync(first, ID, false).outs().get(0).out());
    }

    @Test
    void anEntryFollowsItsProfileAndStaysThere() {
        UUID from = UUID.randomUUID();
        UUID to = UUID.randomUUID();
        begin(first, Origin.INTERVAL, 60_000, -1);
        sync(first, ID, false, new Score("first", player, "Steve", "wheat", from, 5, 30));
        first.moved(ID, player, from, to).join();
        sync(first, ID, false, new Score("first", player, "Steve", "wheat", from, 5, 31));
        assertEquals(new Score("first", player, "Steve", "wheat", to, 5, 31), sync(second, ID, false).scores().get(0));
        sync(first, ID, false, new Score("first", player, "Steve", "wheat", from, 6, 1));
        assertEquals(from, sync(second, ID, false).scores().get(0).profile(), "a new entry brings its own profile");
    }

    @Test
    void aServerThatWentSilentIsWaitedFor() throws Exception {
        begin(first, Origin.INTERVAL, 60_000, -1);
        sync(second, ID, false, score("second", 5));
        try (var c = firstDatabase.connection(); var s = c.createStatement()) {
            // as after half a minute without the database
            s.executeUpdate("UPDATE shared_servers SET seen_at = seen_at - 30000");
            s.executeUpdate("UPDATE shared_contests SET created_at = created_at - 60000, end_at = end_at - 70000");
        }
        assertEquals(SharedStore.OPEN, sync(first, ID, true).mine().state());
        assertEquals(17, sync(second, ID, true, score("second", 17)).outcome().get(0).result().score());
    }

    @Test
    void resultsTheDatabaseRefusesDontBlockTheNextContest() {
        begin(first, Origin.INTERVAL, 0, -1);
        sync(first, ID, false, score("first", 5));
        first.leave(new Update(ID, List.of(), false)).join();
        View view = refuse(second);
        assertEquals(SharedStore.OPEN, view.mine().state(), "it couldn't be kept in a file either");
        second.leave(new Update(ID, List.of(), false)).join();
        view = refuse(first);
        assertEquals(SharedStore.ENDED, view.mine().state());
        assertEquals(-1, view.outcome().get(0).recorded().rewardId());
        assertEquals(0, firstDatabase.pending(player).join().size());
        assertEquals(1, kept.size(), "one file, however often it was tried");
        long ended = kept.get(0).get(0).result().finishedAt();
        assertEquals(ended, view.outcome().get(0).result().finishedAt());
        assertTrue(begin(second, Origin.MANUAL, 60_000, -1));
    }

    @Test
    void resultsAlreadySavedFromAFileAreNotPaidAgain() throws Exception {
        begin(first, Origin.INTERVAL, 0, -1);
        first.leave(new Update(ID, List.of(score("first", 5)), false)).join();
        try (var c = firstDatabase.connection(); var s = c.createStatement()) {
            s.executeUpdate("UPDATE shared_contests SET settling_since = 1234");
        }
        firstDatabase.record(placings(List.of(score("first", 5)), List.of(), 1234), id -> 0, true, true).join();
        assertEquals(SharedStore.ENDED, sync(second, ID, true).mine().state());
        assertEquals(1, firstDatabase.pending(player).join().size());
    }

    private View refuse(SharedStore store) {
        View view = null;
        for (int i = 0; i < 5; i++) {
            view = store.sync(new Update(ID, List.of(), true), "files", this::placings, id -> {
                throw new IllegalStateException("refused");
            }, false).join();
            assertNotNull(view.failure());
        }
        return view;
    }

    @Test
    void skippingMovesTheScheduleForAll() {
        var schedule = sync(first, null, false).schedule();
        assertTrue(first.skip(schedule, 77, 3, 5).join());
        assertFalse(second.skip(schedule, 99, 4, 6).join(), "planned on the old one");
        assertEquals(77, sync(second, null, false).schedule().lastSlot());
        assertNotNull(sync(second, null, false).peers());
    }
}
