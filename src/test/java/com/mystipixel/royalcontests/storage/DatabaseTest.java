package com.mystipixel.royalcontests.storage;

import com.mystipixel.royalcontests.config.Settings;
import com.mystipixel.royalcontests.contest.Boost;
import com.mystipixel.royalcontests.contest.Contest;
import com.mystipixel.royalcontests.contest.ContestEvent;
import com.mystipixel.royalcontests.contest.Rules;
import com.mystipixel.royalcontests.medal.Medals;
import com.mystipixel.royalcontests.storage.Records.PendingReward;
import com.mystipixel.royalcontests.storage.Records.Result;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DatabaseTest {

    @TempDir
    Path dir;
    private Database database;
    private final UUID player = UUID.randomUUID();

    static Plugin plugin(File dataFolder) {
        Logger logger = Logger.getLogger("DatabaseTest");
        return (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(), new Class<?>[]{Plugin.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getLogger" -> logger;
                    case "getDataFolder" -> dataFolder;
                    case "isEnabled" -> true;
                    case "getName" -> "RoyalContests";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "plugin";
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    @BeforeEach
    void open() throws Exception {
        database = new Database(plugin(dir.toFile()));
        database.open(mysql());
    }

    // set ROYALCONTESTS_TEST_MYSQL to host:port of an empty MySQL (root, no password) to test against it
    private static YamlConfiguration mysql() throws Exception {
        String address = System.getenv("ROYALCONTESTS_TEST_MYSQL");
        if (address == null) {
            return null;
        }
        try (var c = java.sql.DriverManager.getConnection("jdbc:mysql://" + address
                + "/?useSSL=false&allowPublicKeyRetrieval=true", "root", ""); var s = c.createStatement()) {
            s.executeUpdate("DROP DATABASE IF EXISTS royalcontests_test");
            s.executeUpdate("CREATE DATABASE royalcontests_test");
        }
        YamlConfiguration storage = new YamlConfiguration();
        storage.set("type", "mysql");
        storage.set("mysql.host", address.split(":")[0]);
        storage.set("mysql.port", Integer.parseInt(address.split(":")[1]));
        storage.set("mysql.database", "royalcontests_test");
        storage.set("mysql.username", "root");
        storage.set("mysql.password", "");
        return storage;
    }

    @AfterEach
    void close() {
        database.close();
    }

    private Database.Placing placing(String contestId, UUID who, String bracket) {
        return placing(contestId, who, bracket, null);
    }

    private Database.Placing placing(String contestId, UUID who, String bracket, UUID profile) {
        Result result = new Result(contestId, "summer", "wheat", who, "Steve", 500, 1, 3, bracket, 1_000L);
        PendingReward reward = bracket == null ? null : new PendingReward(-1, who, "Steve", "&6Summer",
                "wheat", 500, 500, bracket, "&6Gold", 1, 3, List.of("say %player% won", "[message] hi"), 1_000L, profile);
        return new Database.Placing(result, reward);
    }

    private int recordOne() {
        List<Database.Recorded> recorded = database.record(List.of(placing("summer@1", player, "gold")), id -> 0).join();
        return recorded.get(0).rewardId();
    }

    @Test
    void aClaimHoldsTheRewardUntilPaidOrPutBack() {
        int id = recordOne();
        assertTrue(database.claim(id, player).join());
        assertFalse(database.claim(id, player).join(), "a reward being paid can't be taken twice");
        assertEquals(0, database.pending(player).join().size(), "a reward being paid isn't offered");

        assertTrue(database.unclaim(id, player).join());
        assertEquals(1, database.pending(player).join().size(), "put back, it can be claimed again");

        assertTrue(database.claim(id, player).join());
        assertTrue(database.paid(id, player, null, Medals.NONE).join());
        assertFalse(database.unclaim(id, player).join(), "a paid reward is never put back");
        assertEquals(0, database.pending(player).join().size());
        assertEquals(0, database.stuck().join().size());
    }

    @Test
    void aClaimCutOffMidwayIsListedForStaff() {
        int id = recordOne();
        assertTrue(database.claim(id, player).join());
        List<Database.StuckReward> stuck = database.stuck().join();
        assertEquals(1, stuck.size());
        assertEquals(id, stuck.get(0).id());

        assertTrue(database.settleStuck(id, true).join());
        assertEquals(1, database.pending(player).join().size());
        assertFalse(database.settleStuck(id, true).join(), "only stuck rewards are settled");

        assertTrue(database.claim(id, player).join());
        assertTrue(database.settleStuck(id, false).join());
        assertEquals(0, database.pending(player).join().size());
        assertEquals(0, database.stuck().join().size());
    }

    @Test
    void anotherPlayerCannotClaim() {
        int id = recordOne();
        assertFalse(database.claim(id, UUID.randomUUID()).join());
    }

    @Test
    void aContestAlreadySavedIsNotSavedTwice() {
        List<Database.Placing> rows = List.of(placing("summer@2", player, "gold"));
        database.record(rows, id -> 0).join();
        List<Database.Recorded> again = database.record(rows, id -> 0, true, true).join();
        assertEquals(-1, again.get(0).rewardId());
        assertEquals(1, database.pending(player).join().size(), "one reward, not two");
        assertEquals(1, database.stats(player).join().get(0).contests(), "stats counted once");
    }

    @Test
    void unsavedResultsRoundTrip() {
        UnsavedResults unsaved = new UnsavedResults(dir.toFile(), Logger.getLogger("DatabaseTest"));
        UUID other = UUID.randomUUID();
        List<Database.Placing> rows = List.of(placing("summer@3", player, "gold"), placing("summer@3", other, null));
        File file = unsaved.write(rows);
        assertNotNull(file);

        List<UnsavedResults.Saved> read = unsaved.readAll();
        assertEquals(1, read.size());
        List<Database.Placing> back = read.get(0).placings();
        assertEquals(rows.get(0).result(), back.get(0).result());
        assertEquals(rows.get(1).result(), back.get(1).result());
        PendingReward reward = back.get(0).reward();
        assertEquals(rows.get(0).reward().actions(), reward.actions());
        assertEquals("&6Gold", reward.bracketDisplay());
        assertEquals("&6Summer", reward.eventName());
        assertEquals(null, back.get(1).reward());

        database.record(back, id -> 0, true, true).join();
        assertEquals(1, database.pending(player).join().size());
    }

    @Test
    void theSameContestIdFromAnotherServerIsNotADuplicate() {
        database.record(List.of(placing("summer@4", player, "gold")), id -> 0).join();
        Result here = placing("summer@4", player, "gold").result();
        Result there = new Result(here.contestId(), here.event(), here.crop(), here.player(), here.playerName(),
                here.score(), here.position(), here.total(), here.bracket(), here.finishedAt() + 5);
        database.record(List.of(new Database.Placing(there, null)), id -> 0, true, true).join();
        assertEquals(2, database.stats(player).join().get(0).contests());
    }

    @Test
    void theRunningContestRoundTrips() {
        ContestEvent event = new ContestEvent("jacobs", "&eJacob", List.of("wheat", "carrot"), 1, 60_000, 5_000,
                List.of("garden_*"), 2);
        RunningContest.Saved saved = new RunningContest.Saved(event, List.of("wheat"), List.of("garden_*"), 1_000L,
                Long.MIN_VALUE, List.of(new RunningContest.Entry(player, "Steve", "wheat", 321, true, UUID.randomUUID())),
                new Boost(1.5, 2), Set.of(UUID.randomUUID()));
        RunningContest running = new RunningContest(dir.toFile(), Logger.getLogger("DatabaseTest"));
        assertEquals(null, running.load());
        running.save(saved);
        running.save(saved);
        running.onFiles(() -> null).join();
        assertEquals(saved, new RunningContest(dir.toFile(), Logger.getLogger("DatabaseTest")).load());

        Rules rules = new Rules(Settings.Scoring.BLOCKS, "", 0, 0, false, false, true, 1, List.of(), List.of(), Map.of(),
                saved.boost());
        Contest contest = Contest.restore(saved, rules);
        assertEquals(321, contest.entry(player, "wheat").score());
        assertEquals("wheat", contest.lockedCrop(player));
        assertEquals(saved, contest.save());

        running.clear();
        running.close();
        assertEquals(null, running.load());
        assertEquals(0, dir.toFile().listFiles((d, name) -> name.startsWith("running-contest")).length);
    }

    @Test
    void rewardsFollowTheirProfile() {
        UUID coop = UUID.randomUUID();
        UUID solo = UUID.randomUUID();
        UUID mate = UUID.randomUUID();
        int firstId = database.record(List.of(placing("summer@5", player, "gold", coop),
                placing("summer@6", player, "gold", null)), id -> 0).join().get(0).rewardId();
        Map<UUID, Integer> expected = new java.util.HashMap<>();
        expected.put(coop, 1);
        expected.put(null, 1);
        assertEquals(expected, database.pendingCounts(player).join());

        assertEquals(1, database.moveRewards(player, coop, player, solo).join());
        assertEquals(0, database.moveRewards(player, coop, player, solo).join(), "safe to repeat");
        assertEquals(1, database.moveRewards(player, solo, mate, solo).join());
        assertEquals(solo, database.pending(mate).join().get(0).profile());
        assertEquals(mate, database.pending(mate).join().get(0).player());

        assertEquals(List.of(firstId), database.loseRewards(mate, solo).join());
        assertEquals(0, database.pending(mate).join().size());
        assertEquals(1, database.pending(player).join().size(), "the one on no profile is untouched");

        assertTrue(database.settleStuck(firstId, true).join(), "staff can give a lost reward back");
        assertEquals(null, database.pending(mate).join().get(0).profile(), "on any profile, as its own is gone");
    }

    @Test
    void anOlderDatabaseGainsTheProfileColumn() throws Exception {
        database.close();
        File folder = new File(dir.toFile(), "old");
        assertTrue(folder.mkdirs());
        try (var c = java.sql.DriverManager.getConnection("jdbc:sqlite:" + new File(folder, "data.db"));
             var s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE pending_rewards (id INTEGER PRIMARY KEY AUTOINCREMENT, uuid VARCHAR(36) NOT NULL, "
                    + "player_name VARCHAR(64) NOT NULL, event_name TEXT NOT NULL, crop VARCHAR(64) NOT NULL, score BIGINT, "
                    + "personal_best BIGINT, bracket VARCHAR(32) NOT NULL, bracket_display TEXT NOT NULL, position INT, "
                    + "total_participants INT, commands TEXT NOT NULL, timestamp BIGINT NOT NULL, claimed INT DEFAULT 0)");
            s.executeUpdate("INSERT INTO pending_rewards (uuid, player_name, event_name, crop, bracket, bracket_display, "
                    + "commands, timestamp) VALUES ('" + player + "', 'Steve', 'x', 'wheat', 'gold', 'Gold', 'say hi', 1)");
        }
        for (int start = 0; start < 2; start++) {
            database = new Database(plugin(folder));
            database.open(null);
            assertEquals(null, database.pending(player).join().get(0).profile());
            if (start == 0) {
                database.close();
            }
        }
    }

    private PendingReward purchase(UUID profile) {
        return new PendingReward(-1, player, "Steve", "Shop", "", 0, 0, RewardService.SHOP, "Hoe", 0, 0,
                List.of("say hoe"), 1_000L, profile);
    }

    @Test
    void medalsNeverGoBelowZero() {
        assertTrue(database.changeMedals(player, null, new Medals(1, 2, 0)).join());
        assertFalse(database.changeMedals(player, null, new Medals(-1, -1, -1)).join(), "all of the price or nothing");
        assertEquals(new Medals(1, 2, 0), database.medals(player).join().get(null));
        assertTrue(database.changeMedals(player, null, new Medals(-1, -1, 0)).join());
        assertEquals(new Medals(0, 1, 0), database.medals(player).join().get(null));
    }

    @Test
    void aClaimAddsItsMedalsOnce() {
        int id = recordOne();
        assertFalse(database.paid(id, player, null, new Medals(1, 0, 0)).join(), "not taken yet");
        assertTrue(database.claim(id, player).join());
        assertTrue(database.paid(id, player, null, new Medals(1, 0, 0)).join());
        assertFalse(database.paid(id, player, null, new Medals(1, 0, 0)).join());
        assertEquals(new Medals(1, 0, 0), database.medals(player).join().get(null));
    }

    @Test
    void aPurchaseTakesItsPriceAndWaitsAsAReward() {
        Medals price = new Medals(1, 0, 0);
        assertEquals(Database.TOO_FEW_MEDALS, database.buy(purchase(null), "hoe", price, 1).join());
        database.changeMedals(player, null, new Medals(3, 0, 0)).join();
        int id = database.buy(purchase(null), "hoe", price, 1).join();
        assertEquals(id, database.pending(player).join().get(0).id());
        assertEquals(Database.LIMIT_REACHED, database.buy(purchase(null), "hoe", price, 1).join());
        assertEquals(new Medals(2, 0, 0), database.medals(player).join().get(null), "a refused purchase costs nothing");
        assertTrue(database.buy(purchase(null), "hoe", price, 0).join() > 0, "0 is no limit");
        assertEquals(Map.of("hoe", 2), database.purchases(player, null).join());
        assertEquals(2, database.pending(player).join().size());
    }

    @Test
    void medalsFollowTheirProfile() {
        UUID coop = UUID.randomUUID();
        UUID solo = UUID.randomUUID();
        UUID mate = UUID.randomUUID();
        database.changeMedals(player, coop, new Medals(2, 1, 0)).join();
        database.changeMedals(player, solo, new Medals(1, 0, 0)).join();
        database.buy(purchase(coop), "hoe", new Medals(1, 0, 0), 1).join();
        for (int repeat = 0; repeat < 2; repeat++) {
            database.moveMedals(player, coop, player, solo).join();
        }
        assertEquals(Map.of(solo, new Medals(2, 1, 0)), database.medals(player).join());
        assertEquals(Map.of("hoe", 1), database.purchases(player, solo).join(), "a limit isn't dodged by moving");

        database.moveMedals(player, solo, mate, solo).join();
        assertEquals(Map.of(), database.medals(player).join());
        assertEquals(new Medals(2, 1, 0), database.medals(mate).join().get(solo));
        assertEquals(Map.of(), database.purchases(mate, solo).join());
        assertEquals(new Medals(2, 1, 0), database.loseMedals(mate, solo).join());
        assertEquals(Map.of(), database.medals(mate).join());
    }

    @Test
    void historyIsNewestFirstAndCanBeCut() {
        for (int day = 1; day <= 3; day++) {
            Result result = new Result("summer@" + day, "summer", "wheat", player, "Steve", 100 * day, 0, 3, null, day);
            database.record(List.of(new Database.Placing(result, null)), id -> 0).join();
        }
        assertEquals(List.of(300L, 200L), database.history(player, 2).join().stream().map(Result::score).toList());
        assertEquals(2, database.pruneHistory(3).join());
        assertEquals(1, database.history(player, 10).join().size());
        assertEquals(300, database.stats(player).join().get(0).personalBest(), "bests stay");
    }

    @Test
    void onlyAClaimedRewardIsGivenAgain() {
        int id = recordOne();
        assertEquals(-1, database.reissue(id).join(), "still waiting");
        database.claim(id, player).join();
        database.paid(id, player, null, Medals.NONE).join();
        int fresh = database.reissue(id).join();
        assertTrue(fresh > id);
        PendingReward again = database.pending(player).join().get(0);
        assertEquals(fresh, again.id());
        assertEquals(List.of("say %player% won", "[message] hi"), again.actions());
        assertEquals(List.of(Database.UNCLAIMED, Database.CLAIMED),
                database.rewardsOf("sTeVe", 10).join().stream().map(Database.RewardLine::state).toList());
    }

    @Test
    void aRewardThatTurnsUpAfterAMoveFollowsIt() {
        UUID coop = UUID.randomUUID();
        UUID solo = UUID.randomUUID();
        UUID mate = UUID.randomUUID();
        // claimed at the moment the player is paid out to their other profile
        int racing = database.record(List.of(placing("summer@5", player, "gold", coop)), id -> 0).join().get(0).rewardId();
        database.claim(racing, player).join();
        database.moveRewards(player, coop, player, solo).join();
        database.unclaim(racing, player).join();
        assertEquals(solo, database.pending(player).join().get(0).profile());

        // a contest that was still running, and then the next profile is claimed by a coop member
        database.record(List.of(placing("summer@6", player, "gold", coop)), id -> 0).join();
        database.moveRewards(player, solo, mate, solo).join();
        database.record(List.of(placing("summer@7", player, "gold", coop)), id -> 0).join();
        assertEquals(0, database.pending(player).join().size());
        assertEquals(3, database.pending(mate).join().size());

        // gone for good, until the player is on it again
        database.loseRewards(player, coop).join();
        database.record(List.of(placing("summer@8", player, "gold", coop)), id -> 0).join();
        assertEquals(0, database.pending(player).join().size());
        assertEquals(Database.LOST, database.rewardsOf("Steve", 1).join().get(0).state());
        database.forgetMove(player, coop).join();
        database.record(List.of(placing("summer@9", player, "gold", coop)), id -> 0).join();
        assertEquals(coop, database.pending(player).join().get(0).profile());
    }

    @Test
    void settlingARewardAsPaidAddsItsMedals() {
        Result result = placing("summer@1", player, "gold").result();
        PendingReward reward = new PendingReward(-1, player, "Steve", "x", "wheat", 1, 1, "gold", "Gold", 1, 1,
                List.of("say hi", new Medals(2, 0, 1).action()), 1_000L, null);
        int id = database.record(List.of(new Database.Placing(result, reward)), i -> 0).join().get(0).rewardId();
        assertFalse(database.settleStuck(id, false).join(), "not stuck");
        database.claim(id, player).join();
        assertTrue(database.settleStuck(id, false).join());
        assertFalse(database.settleStuck(id, false).join());
        assertEquals(new Medals(2, 0, 1), database.medals(player).join().get(null));
    }

    @Test
    void whatStaffSettleFollowsItsProfileToo() {
        UUID coop = UUID.randomUUID();
        UUID solo = UUID.randomUUID();
        Result result = placing("summer@1", player, "gold").result();
        PendingReward reward = new PendingReward(-1, player, "Steve", "x", "wheat", 1, 1, "gold", "Gold", 1, 1,
                List.of(new Medals(1, 0, 0).action()), 1_000L, coop);
        Database.Placing placing = new Database.Placing(result, reward);
        int paid = database.record(List.of(placing), i -> 0).join().get(0).rewardId();
        int given = database.record(List.of(placing), i -> 0).join().get(0).rewardId();
        database.claim(paid, player).join();
        database.claim(given, player).join();
        database.moveRewards(player, coop, player, solo).join();
        assertTrue(database.settleStuck(paid, false).join());
        assertEquals(Map.of(solo, new Medals(1, 0, 0)), database.medals(player).join());

        database.loseRewards(player, solo).join();
        assertTrue(database.settleStuck(given, true).join());
        assertEquals(null, database.pending(player).join().get(0).profile(), "claimable, as staff were told");
        assertTrue(database.reissue(paid).join() > 0);
        assertEquals(2, database.pending(player).join().size());
        database.refund(() -> List.of(new Database.MedalChange(player, coop, new Medals(5, 0, 0))));
        assertEquals(Map.of(solo, new Medals(1, 0, 0)), database.medals(player).join(), "gone with the profile");
    }
}
