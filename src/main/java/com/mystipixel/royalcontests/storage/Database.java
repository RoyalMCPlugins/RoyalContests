package com.mystipixel.royalcontests.storage;

import com.mystipixel.royalcommon.storage.DatabaseSettings;
import com.mystipixel.royalcontests.medal.Medals;
import com.mystipixel.royalcontests.storage.Records.Leader;
import com.mystipixel.royalcontests.storage.Records.PendingReward;
import com.mystipixel.royalcontests.storage.Records.PlayerStats;
import com.mystipixel.royalcontests.storage.Records.Result;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.plugin.Plugin;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * SQLite or MySQL, through one connection pool and one worker thread, never on the server thread.
 *
 * <p>One worker because SQLite allows one writer anyway, and a single queue means a claim can never
 * overtake the write that created its reward. {@code player_stats} and {@code pending_rewards} match
 * JacobsContest's tables, so an existing database carries over.
 */
public final class Database {

    /** {@code pending_rewards.claimed}: waiting to be claimed. */
    public static final int UNCLAIMED = 0;
    /** {@code pending_rewards.claimed}: claimed and paid. */
    public static final int CLAIMED = 1;
    /**
     * {@code pending_rewards.claimed}: taken for a claim whose commands have not run yet. A clean claim
     * leaves this state within a tick; a row still here after a restart was cut off mid-claim.
     */
    public static final int PAYING = 2;
    /**
     * {@code pending_rewards.claimed}: lost with the RoyalSkyblock profile it was earned on. Kept, so staff can
     * give it back.
     */
    public static final int LOST = 3;
    /** {@link #buy}: nothing was bought, the player has too few medals. */
    public static final int TOO_FEW_MEDALS = -1;
    /** {@link #buy}: nothing was bought, the player has had as many as they may. */
    public static final int LIMIT_REACHED = -2;
    /** Longest id the MySQL columns hold: brackets, then events and crops. */
    public static final int MAX_BRACKET_ID = 32;
    public static final int MAX_EVENT_OR_CROP_ID = 64;

    /** SQLState of a transaction MySQL gave up for another one. */
    private static final String DEADLOCK = "40001";
    /** MariaDB's error for a row another transaction changed since this one first read. */
    private static final int CHANGED_SINCE_READ = 1020;
    // a failed results write is tried this many times, waiting this long before each retry
    private static final long[] RECORD_RETRY_DELAYS = {0L, 1_000L, 3_000L};

    private final Plugin plugin;
    private final Logger logger;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "RoyalContests-Database");
        thread.setDaemon(true);
        return thread;
    });
    private com.mystipixel.royalcommon.storage.Database opened;
    private DataSource pool;
    private boolean mysql;

    public Database(Plugin plugin) {
        this.plugin = plugin;
        this.logger = plugin.getLogger();
    }

    /** Connect and create the tables. Runs on the calling thread: the plugin cannot work without it. */
    public void open(ConfigurationSection config) throws SQLException {
        DatabaseSettings storage = DatabaseSettings.from(config)
                .poolName("RoyalContests")
                .sqliteFile("data.db")
                .mysqlDatabase("royalcontests")
                .mysqlProperties("useSSL=false&allowPublicKeyRetrieval=true")
                .mysqlPoolSize(4)
                .mysqlMinPoolSize(2)
                .build();
        this.mysql = storage.isMysql();
        this.opened = com.mystipixel.royalcommon.storage.Database.open(storage, plugin.getDataFolder(), logger);
        this.pool = opened.dataSource();
        try {
            createTables();
        } catch (SQLException failed) {
            opened.close();
            throw failed;
        }
    }

    private void createTables() throws SQLException {
        String autoId = mysql ? "INT AUTO_INCREMENT PRIMARY KEY" : "INTEGER PRIMARY KEY AUTOINCREMENT";
        String text = mysql ? "VARCHAR(128)" : "TEXT";
        try (Connection c = pool.getConnection(); Statement s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE IF NOT EXISTS player_stats ("
                    + "uuid VARCHAR(36) NOT NULL, crop VARCHAR(64) NOT NULL, "
                    + "personal_best BIGINT DEFAULT 0, total_harvested BIGINT DEFAULT 0, "
                    + "contests_participated INT DEFAULT 0, best_bracket VARCHAR(32) DEFAULT 'NONE', "
                    + "PRIMARY KEY (uuid, crop))");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS pending_rewards ("
                    + "id " + autoId + ", uuid VARCHAR(36) NOT NULL, player_name VARCHAR(64) NOT NULL, "
                    + "event_name " + text + " NOT NULL, crop VARCHAR(64) NOT NULL, score BIGINT DEFAULT 0, "
                    + "personal_best BIGINT DEFAULT 0, bracket VARCHAR(32) NOT NULL, "
                    + "bracket_display " + text + " NOT NULL, position INT DEFAULT 0, "
                    + "total_participants INT DEFAULT 0, commands TEXT NOT NULL, timestamp BIGINT NOT NULL, "
                    + "claimed INT DEFAULT 0, profile VARCHAR(36))");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS contest_results ("
                    + "id " + autoId + ", contest_id VARCHAR(96) NOT NULL, event VARCHAR(64) NOT NULL, "
                    + "crop VARCHAR(64) NOT NULL, uuid VARCHAR(36) NOT NULL, player_name VARCHAR(64) NOT NULL, "
                    + "score BIGINT NOT NULL, position INT NOT NULL, participants INT NOT NULL, "
                    + "bracket VARCHAR(32), finished_at BIGINT NOT NULL)");
            addColumn(s, "pending_rewards", "profile", "VARCHAR(36)");
            // where a player's things on a profile went when they left it; to_profile is null when they were lost
            s.executeUpdate("CREATE TABLE IF NOT EXISTS profile_moves ("
                    + "uuid VARCHAR(36) NOT NULL, profile VARCHAR(36) NOT NULL, to_uuid VARCHAR(36), "
                    + "to_profile VARCHAR(36), PRIMARY KEY (uuid, profile))");
            // profile is '' without RoyalSkyblock
            s.executeUpdate("CREATE TABLE IF NOT EXISTS medals ("
                    + "uuid VARCHAR(36) NOT NULL, profile VARCHAR(36) NOT NULL, gold INT NOT NULL DEFAULT 0, "
                    + "silver INT NOT NULL DEFAULT 0, bronze INT NOT NULL DEFAULT 0, PRIMARY KEY (uuid, profile))");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS medal_purchases ("
                    + "uuid VARCHAR(36) NOT NULL, profile VARCHAR(36) NOT NULL, item VARCHAR(64) NOT NULL, "
                    + "bought INT NOT NULL DEFAULT 0, PRIMARY KEY (uuid, profile, item))");
            // leaderboards sort player_stats by crop and best, and look up each leader's latest name by uuid
            if (!mysql) {
                s.executeUpdate("CREATE INDEX IF NOT EXISTS idx_rewards_uuid ON pending_rewards(uuid, claimed)");
                s.executeUpdate("CREATE INDEX IF NOT EXISTS idx_results_uuid_time ON contest_results(uuid, finished_at)");
                s.executeUpdate("CREATE INDEX IF NOT EXISTS idx_stats_crop_best ON player_stats(crop, personal_best)");
                s.executeUpdate("DROP INDEX IF EXISTS idx_results_uuid");
            } else {
                createIndexQuietly(s, "CREATE INDEX idx_rewards_uuid ON pending_rewards(uuid, claimed)");
                createIndexQuietly(s, "CREATE INDEX idx_results_uuid_time ON contest_results(uuid, finished_at)");
                createIndexQuietly(s, "CREATE INDEX idx_stats_crop_best ON player_stats(crop, personal_best)");
                createIndexQuietly(s, "DROP INDEX idx_results_uuid ON contest_results");
                widenDisplayColumns(c, s);
            }
        }
    }

    // a nullable column, so an older version of the plugin still works with the table
    private static void addColumn(Statement s, String table, String column, String type) throws SQLException {
        if (hasColumn(s, table, column)) {
            return;
        }
        try {
            s.executeUpdate("ALTER TABLE " + table + " ADD COLUMN " + column + " " + type);
        } catch (SQLException failed) {
            // another server on the same database may have added it just now
            if (!hasColumn(s, table, column)) {
                throw failed;
            }
        }
    }

    private static boolean hasColumn(Statement s, String table, String column) throws SQLException {
        try (ResultSet rs = s.executeQuery("SELECT * FROM " + table + " WHERE 1 = 0")) {
            for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                if (rs.getMetaData().getColumnName(i).equalsIgnoreCase(column)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Event and bracket display names hold colour codes, nine characters a letter for hex colours, so
     * VARCHAR(128) refused long ones and the whole contest's results with them. TEXT has no such limit.
     */
    private void widenDisplayColumns(Connection c, Statement s) {
        try (PreparedStatement ps = c.prepareStatement("SELECT COLUMN_NAME, DATA_TYPE FROM information_schema.COLUMNS "
                + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'pending_rewards' "
                + "AND COLUMN_NAME IN ('event_name', 'bracket_display')")) {
            List<String> narrow = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (!rs.getString("DATA_TYPE").toLowerCase(java.util.Locale.ROOT).endsWith("text")) {
                        narrow.add(rs.getString("COLUMN_NAME"));
                    }
                }
            }
            if (narrow.isEmpty()) {
                return;
            }
            List<String> changes = new ArrayList<>();
            for (String column : narrow) {
                changes.add("MODIFY " + column + " TEXT NOT NULL");
            }
            s.executeUpdate("ALTER TABLE pending_rewards " + String.join(", ", changes));
            logger.info("Widened pending_rewards." + String.join(" and pending_rewards.", narrow)
                    + " to TEXT, so long coloured names fit.");
        } catch (SQLException failed) {
            // a user without ALTER rights still runs as before; only very long names are refused
            logger.warning("Could not widen pending_rewards.event_name and bracket_display to TEXT (" + failed.getMessage()
                    + "). Event and bracket names over 128 characters, colour codes included, will fail to save"
                    + " until you run: ALTER TABLE pending_rewards MODIFY event_name TEXT NOT NULL,"
                    + " MODIFY bracket_display TEXT NOT NULL");
        }
    }

    // MySQL has no CREATE INDEX IF NOT EXISTS; an index that exists already is fine
    private static void createIndexQuietly(Statement s, String sql) {
        try {
            s.executeUpdate(sql);
        } catch (SQLException exists) {
        }
    }

    /** Finish queued work, then close. Waits up to ten seconds so a shutdown does not lose results. */
    public void close() {
        worker.shutdown();
        try {
            if (!worker.awaitTermination(10, TimeUnit.SECONDS)) {
                worker.shutdownNow();
                if (!worker.awaitTermination(5, TimeUnit.SECONDS)) {
                    logger.warning("Database work was still queued at shutdown and has been abandoned.");
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        if (opened != null) {
            opened.close();
        }
    }

    interface Query<T> {
        T run(Connection connection) throws SQLException;
    }

    /** Whether other servers can use the same data. */
    public boolean isMysql() {
        return mysql;
    }

    Connection connection() throws SQLException {
        return pool.getConnection();
    }

    /** Like {@link #submit}, for what is asked again and again: whoever asks says what went wrong. */
    <T> CompletableFuture<T> quietly(Query<T> query) {
        return CompletableFuture.supplyAsync(() -> {
            try (Connection connection = pool.getConnection()) {
                return query.run(connection);
            } catch (SQLException failed) {
                throw new IllegalStateException(failed.getMessage(), failed);
            }
        }, worker);
    }

    <T> CompletableFuture<T> submit(String what, Query<T> query) {
        return CompletableFuture.supplyAsync(() -> {
            try (Connection connection = pool.getConnection()) {
                return query.run(connection);
            } catch (SQLException failed) {
                logger.log(Level.SEVERE, "Database: " + what + " failed", failed);
                throw new IllegalStateException(failed);
            }
        }, worker);
    }

    /** What {@link #record} did: whether it was a personal best, and the reward's id if one was saved. */
    public record Recorded(boolean newBest, int rewardId) {
    }

    /** A placing to record, with its reward or null. */
    public record Placing(Result result, PendingReward reward) {
    }

    /**
     * Record a finished contest's placings, fold each into the player's stats and save the rewards, as
     * one queued task and one transaction: during shutdown a follow-up task would arrive after
     * {@link #close} and the rewards would be lost. Results come back in the same order.
     *
     * @param bracketRank orders bracket ids, lower being better, to keep each player's best
     */
    public CompletableFuture<List<Recorded>> record(List<Placing> placings, ToIntFunction<String> bracketRank) {
        return record(placings, bracketRank, false, true);
    }

    /**
     * @param maybeSaved true when an earlier try may have landed (a re-import of saved results): if the
     *                   contest's results are already stored, nothing is written twice
     * @param retry      false for one try only, as during a shutdown, which waits for the queue only so long
     */
    public CompletableFuture<List<Recorded>> record(List<Placing> placings, ToIntFunction<String> bracketRank,
                                                    boolean maybeSaved, boolean retry) {
        return CompletableFuture.supplyAsync(
                () -> recordWithRetries(placings, bracketRank, maybeSaved, retry ? RECORD_RETRY_DELAYS.length : 1), worker);
    }

    /**
     * Try the results transaction a few times, on the worker. Waiting here holds up other database
     * work for a few seconds, which is better than losing a contest to a connection that dropped once.
     * Throws once every attempt failed; the caller keeps the placings.
     */
    private List<Recorded> recordWithRetries(List<Placing> placings, ToIntFunction<String> bracketRank,
                                             boolean maybeSaved, int attempts) {
        SQLException last = null;
        for (int attempt = 0; attempt < attempts; attempt++) {
            if (RECORD_RETRY_DELAYS[attempt] > 0) {
                try {
                    Thread.sleep(RECORD_RETRY_DELAYS[attempt]);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            try (Connection c = pool.getConnection()) {
                // a commit whose reply was lost looks like a failure; never write a contest twice
                if ((maybeSaved || attempt > 0) && alreadyRecorded(c, placings)) {
                    logger.info("Contest " + placings.get(0).result().contestId()
                            + " was already saved; not saving it again.");
                    List<Recorded> none = new ArrayList<>(placings.size());
                    for (int i = 0; i < placings.size(); i++) {
                        none.add(new Recorded(false, -1));
                    }
                    return none;
                }
                return recordOnce(c, placings, bracketRank);
            } catch (SQLException failed) {
                last = failed;
                logger.log(Level.WARNING, "Database: recording contest results failed (attempt "
                        + (attempt + 1) + " of " + attempts + ")", failed);
            }
        }
        throw new IllegalStateException("recording contest results failed", last);
    }

    private static boolean alreadyRecorded(Connection c, List<Placing> placings) throws SQLException {
        if (placings.isEmpty()) {
            return false;
        }
        Result first = placings.get(0).result();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT 1 FROM contest_results WHERE contest_id = ? AND uuid = ? AND crop = ? AND finished_at = ?")) {
            ps.setString(1, first.contestId());
            ps.setString(2, first.player().toString());
            ps.setString(3, first.crop());
            // servers that share a database run contests with the same id
            ps.setLong(4, first.finishedAt());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private List<Recorded> recordOnce(Connection c, List<Placing> placings, ToIntFunction<String> bracketRank)
            throws SQLException {
        return transaction(c, () -> {
            List<Recorded> out = new ArrayList<>(placings.size());
            for (Placing placing : placings) {
                out.add(record(c, placing.result(), placing.reward(), bracketRank));
            }
            return out;
        });
    }

    interface Work<T> {
        T run() throws SQLException;
    }

    /** All of it or nothing. {@link Undone} takes it all back without being an error. */
    static <T> T transaction(Connection c, Work<T> work) throws SQLException {
        for (int attempt = 1; ; attempt++) {
            try {
                return transactionOnce(c, work);
            } catch (SQLException failed) {
                // MySQL undid it in favour of another server's; it is meant to be run again
                if (attempt == 3 || !DEADLOCK.equals(failed.getSQLState()) && failed.getErrorCode() != CHANGED_SINCE_READ) {
                    throw failed;
                }
            }
        }
    }

    private static <T> T transactionOnce(Connection c, Work<T> work) throws SQLException {
        c.setAutoCommit(false);
        try {
            T out = work.run();
            c.commit();
            return out;
        } catch (SQLException | RuntimeException failed) {
            c.rollback();
            throw failed;
        } finally {
            c.setAutoCommit(true);
        }
    }

    private static final class Undone extends RuntimeException {
        private final int why;

        Undone(int why) {
            super(null, null, false, false);
            this.why = why;
        }
    }

    /** Run a task on the database worker, after everything already queued. */
    public CompletableFuture<Void> onWorker(Runnable task) {
        return CompletableFuture.runAsync(task, worker);
    }

    Recorded record(Connection c, Result result, PendingReward reward, ToIntFunction<String> bracketRank)
            throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO contest_results (contest_id, event, "
                + "crop, uuid, player_name, score, position, participants, bracket, finished_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, result.contestId());
            ps.setString(2, result.event());
            ps.setString(3, result.crop());
            ps.setString(4, result.player().toString());
            ps.setString(5, result.playerName());
            ps.setLong(6, result.score());
            ps.setInt(7, result.position());
            ps.setInt(8, result.total());
            ps.setString(9, result.bracket());
            ps.setLong(10, result.finishedAt());
            ps.executeUpdate();
        }
        PlayerStats old = readStats(c, result.player(), result.crop());
        boolean newBest = result.score() > old.personalBest();
        String best = old.bestBracket();
        if (result.bracket() != null
                && bracketRank.applyAsInt(result.bracket()) < bracketRank.applyAsInt(best)) {
            best = result.bracket();
        }
        try (PreparedStatement ps = c.prepareStatement(mysql
                ? "INSERT INTO player_stats (uuid, crop, personal_best, total_harvested, contests_participated, "
                + "best_bracket) VALUES (?, ?, ?, ?, ?, ?) ON DUPLICATE KEY UPDATE personal_best = VALUES(personal_best), "
                + "total_harvested = VALUES(total_harvested), contests_participated = VALUES(contests_participated), "
                + "best_bracket = VALUES(best_bracket)"
                : "INSERT INTO player_stats (uuid, crop, personal_best, total_harvested, contests_participated, "
                + "best_bracket) VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(uuid, crop) DO UPDATE SET "
                + "personal_best = excluded.personal_best, total_harvested = excluded.total_harvested, "
                + "contests_participated = excluded.contests_participated, best_bracket = excluded.best_bracket")) {
            ps.setString(1, result.player().toString());
            ps.setString(2, result.crop());
            ps.setLong(3, Math.max(old.personalBest(), result.score()));
            ps.setLong(4, old.totalHarvested() + result.score());
            ps.setInt(5, old.contests() + 1);
            ps.setString(6, best == null ? "NONE" : best);
            ps.executeUpdate();
        }
        int rewardId = reward == null ? -1 : insertReward(c, reward);
        return new Recorded(newBest, rewardId);
    }

    private static PlayerStats readStats(Connection c, UUID player, String crop) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT * FROM player_stats WHERE uuid = ? AND crop = ?")) {
            ps.setString(1, player.toString());
            ps.setString(2, crop);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return stats(rs, player);
                }
            }
        }
        return new PlayerStats(player, crop, 0, 0, 0, "NONE");
    }

    private static PlayerStats stats(ResultSet rs, UUID player) throws SQLException {
        return new PlayerStats(player, rs.getString("crop"), rs.getLong("personal_best"),
                rs.getLong("total_harvested"), rs.getInt("contests_participated"), rs.getString("best_bracket"));
    }

    /** A player's latest results, newest first. */
    public CompletableFuture<List<Result>> history(UUID player, int limit) {
        return submit("loading contest history", c -> {
            List<Result> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT * FROM contest_results WHERE uuid = ? ORDER BY finished_at DESC, id DESC LIMIT ?")) {
                ps.setString(1, player.toString());
                ps.setInt(2, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(new Result(rs.getString("contest_id"), rs.getString("event"), rs.getString("crop"), player,
                                rs.getString("player_name"), rs.getLong("score"), rs.getInt("position"),
                                rs.getInt("participants"), rs.getString("bracket"), rs.getLong("finished_at")));
                    }
                }
            }
            return out;
        });
    }

    /** Forget results older than this. Personal bests and rewards are kept elsewhere. */
    public CompletableFuture<Integer> pruneHistory(long before) {
        return submit("dropping old contest results", c -> {
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM contest_results WHERE finished_at < ?")) {
                ps.setLong(1, before);
                return ps.executeUpdate();
            }
        });
    }

    public CompletableFuture<List<PlayerStats>> stats(UUID player) {
        return submit("loading stats", c -> {
            List<PlayerStats> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT * FROM player_stats WHERE uuid = ?")) {
                ps.setString(1, player.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(stats(rs, player));
                    }
                }
            }
            return out;
        });
    }

    /** A crop's all-time best scores, one per player. */
    public CompletableFuture<List<Leader>> leaderboard(String crop, int limit) {
        return submit("loading a leaderboard", c -> {
            List<Leader> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT s.uuid, s.personal_best, "
                    + "(SELECT r.player_name FROM contest_results r WHERE r.uuid = s.uuid ORDER BY r.finished_at DESC LIMIT 1) AS name "
                    + "FROM player_stats s WHERE s.crop = ? AND s.personal_best > 0 "
                    + "ORDER BY s.personal_best DESC LIMIT ?")) {
                ps.setString(1, crop);
                ps.setInt(2, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String name = rs.getString("name");
                        out.add(new Leader(UUID.fromString(rs.getString("uuid")), name == null ? "?" : name,
                                rs.getLong("personal_best")));
                    }
                }
            }
            return out;
        });
    }

    private static int insertReward(Connection c, PendingReward reward) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO pending_rewards (uuid, player_name, "
                + "event_name, crop, score, personal_best, bracket, bracket_display, position, "
                + "total_participants, commands, timestamp, claimed, profile) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?)",
                Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, reward.player().toString());
            ps.setString(2, reward.playerName());
            ps.setString(3, reward.eventName());
            ps.setString(4, reward.crop());
            ps.setLong(5, reward.score());
            ps.setLong(6, reward.personalBest());
            ps.setString(7, reward.bracket());
            ps.setString(8, reward.bracketDisplay());
            ps.setInt(9, reward.position());
            ps.setInt(10, reward.total());
            ps.setString(11, String.join("||", reward.actions()));
            ps.setLong(12, reward.timestamp());
            ps.setString(13, reward.profile() == null ? null : reward.profile().toString());
            ps.executeUpdate();
            int id;
            try (ResultSet keys = ps.getGeneratedKeys()) {
                id = keys.next() ? keys.getInt(1) : -1;
            }
            followMoves(c, id);
            return id;
        }
    }

    public CompletableFuture<List<PendingReward>> pending(UUID player) {
        return submit("loading rewards", c -> {
            List<PendingReward> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT * FROM pending_rewards WHERE uuid = ? AND claimed = 0 ORDER BY timestamp DESC")) {
                ps.setString(1, player.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(new PendingReward(rs.getInt("id"), player, rs.getString("player_name"),
                                rs.getString("event_name"), rs.getString("crop"), rs.getLong("score"),
                                rs.getLong("personal_best"), rs.getString("bracket"),
                                rs.getString("bracket_display"), rs.getInt("position"),
                                rs.getInt("total_participants"), actions(rs.getString("commands")), rs.getLong("timestamp"),
                                uuid(rs.getString("profile"))));
                    }
                }
            }
            return out;
        });
    }

    private static List<String> actions(String raw) {
        return raw == null || raw.isEmpty() ? List.of() : Arrays.asList(raw.split("\\|\\|"));
    }

    private static UUID uuid(String raw) {
        return raw == null || raw.isEmpty() ? null : UUID.fromString(raw);
    }

    /** How many rewards a player has waiting, per profile; the null key is for those on no profile. */
    public CompletableFuture<Map<UUID, Integer>> pendingCounts(UUID player) {
        return submit("counting rewards", c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT profile, COUNT(*) AS waiting FROM pending_rewards WHERE uuid = ? AND claimed = 0 GROUP BY profile")) {
                ps.setString(1, player.toString());
                Map<UUID, Integer> out = new HashMap<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.put(uuid(rs.getString("profile")), rs.getInt("waiting"));
                    }
                }
                return out;
            }
        });
    }

    private static String key(UUID profile) {
        return profile == null ? "" : profile.toString();
    }

    /** A player's medals, per profile; the null key is for those on no profile. */
    public CompletableFuture<Map<UUID, Medals>> medals(UUID player) {
        return submit("loading medals", c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT * FROM medals WHERE uuid = ?")) {
                ps.setString(1, player.toString());
                Map<UUID, Medals> out = new HashMap<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.put(uuid(rs.getString("profile")),
                                new Medals(rs.getInt("gold"), rs.getInt("silver"), rs.getInt("bronze")));
                    }
                }
                return out;
            }
        });
    }

    /** Add medals, or take them with negative amounts: all of them, or none when one would go below zero. */
    public CompletableFuture<Boolean> changeMedals(UUID player, UUID profile, Medals by) {
        return submit("changing medals", c -> transaction(c, () -> changeMedals(c, player, profile, by)));
    }

    // one conditional update, so two servers can't spend the same medal
    private boolean changeMedals(Connection c, UUID player, UUID profile, Medals by) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement((mysql ? "INSERT IGNORE" : "INSERT OR IGNORE")
                + " INTO medals (uuid, profile) VALUES (?, ?)")) {
            ps.setString(1, player.toString());
            ps.setString(2, key(profile));
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("UPDATE medals SET gold = gold + ?, silver = silver + ?, "
                + "bronze = bronze + ? WHERE uuid = ? AND profile = ? AND gold + ? >= 0 AND silver + ? >= 0 AND bronze + ? >= 0")) {
            ps.setInt(1, by.gold());
            ps.setInt(2, by.silver());
            ps.setInt(3, by.bronze());
            ps.setString(4, player.toString());
            ps.setString(5, key(profile));
            ps.setInt(6, by.gold());
            ps.setInt(7, by.silver());
            ps.setInt(8, by.bronze());
            return ps.executeUpdate() == 1;
        }
    }

    /**
     * Take the price and store the purchase as a reward to claim, in one transaction.
     *
     * @param limit how many of the item the player may ever buy on this profile; 0 for no limit
     * @return the reward's id, or {@link #TOO_FEW_MEDALS} or {@link #LIMIT_REACHED}
     */
    public CompletableFuture<Integer> buy(PendingReward purchase, String item, Medals price, int limit) {
        return submit("buying from the medal shop", c -> {
            try {
                return transaction(c, () -> {
                    if (!changeMedals(c, purchase.player(), purchase.profile(), price.negated())) {
                        throw new Undone(TOO_FEW_MEDALS);
                    }
                    addPurchases(c, purchase.player(), purchase.profile(), item, 0);
                    try (PreparedStatement ps = c.prepareStatement("UPDATE medal_purchases SET bought = bought + 1 "
                            + "WHERE uuid = ? AND profile = ? AND item = ? AND (? = 0 OR bought < ?)")) {
                        ps.setString(1, purchase.player().toString());
                        ps.setString(2, key(purchase.profile()));
                        ps.setString(3, item);
                        ps.setInt(4, limit);
                        ps.setInt(5, limit);
                        if (ps.executeUpdate() != 1) {
                            throw new Undone(LIMIT_REACHED);
                        }
                    }
                    return insertReward(c, purchase);
                });
            } catch (Undone undone) {
                return undone.why;
            }
        });
    }

    private void addPurchases(Connection c, UUID player, UUID profile, String item, int count) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO medal_purchases (uuid, profile, item, bought) "
                + "VALUES (?, ?, ?, ?) " + (mysql ? "ON DUPLICATE KEY UPDATE bought = bought + VALUES(bought)"
                : "ON CONFLICT(uuid, profile, item) DO UPDATE SET bought = bought + excluded.bought"))) {
            ps.setString(1, player.toString());
            ps.setString(2, key(profile));
            ps.setString(3, item);
            ps.setInt(4, count);
            ps.executeUpdate();
        }
    }

    /** How often a player has bought each shop item on this profile. */
    public CompletableFuture<Map<String, Integer>> purchases(UUID player, UUID profile) {
        return submit("loading medal shop purchases", c -> purchases(c, player, profile));
    }

    private static Map<String, Integer> purchases(Connection c, UUID player, UUID profile) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT item, bought FROM medal_purchases WHERE uuid = ? AND profile = ?")) {
            ps.setString(1, player.toString());
            ps.setString(2, key(profile));
            Map<String, Integer> out = new HashMap<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.put(rs.getString("item"), rs.getInt("bought"));
                }
            }
            return out;
        }
    }

    /**
     * Medals follow their profile like rewards do. What was bought counts on the new profile only when it is
     * the same player's: their limits stay theirs. Safe to repeat.
     */
    public CompletableFuture<Void> moveMedals(UUID player, UUID from, UUID toPlayer, UUID to) {
        return submit("moving medals to another profile", c -> transaction(c, () -> {
            Medals had = takeAll(c, player, from);
            if (!had.isNone()) {
                changeMedals(c, toPlayer, to, had);
            }
            if (player.equals(toPlayer)) {
                for (Map.Entry<String, Integer> bought : purchases(c, player, from).entrySet()) {
                    addPurchases(c, player, to, bought.getKey(), bought.getValue());
                }
            }
            forgetPurchases(c, player, from);
            return null;
        }));
    }

    /** The profile is gone, and its medals with it. Returns how many there were. */
    public CompletableFuture<Medals> loseMedals(UUID player, UUID profile) {
        return submit("dropping a profile's medals", c -> transaction(c, () -> {
            forgetPurchases(c, player, profile);
            return takeAll(c, player, profile);
        }));
    }

    private Medals takeAll(Connection c, UUID player, UUID profile) throws SQLException {
        Medals had = Medals.NONE;
        try (PreparedStatement ps = c.prepareStatement("SELECT gold, silver, bronze FROM medals WHERE uuid = ? "
                + "AND profile = ?" + (mysql ? " FOR UPDATE" : ""))) {
            ps.setString(1, player.toString());
            ps.setString(2, key(profile));
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    had = new Medals(rs.getInt("gold"), rs.getInt("silver"), rs.getInt("bronze"));
                }
            }
        }
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM medals WHERE uuid = ? AND profile = ?")) {
            ps.setString(1, player.toString());
            ps.setString(2, key(profile));
            ps.executeUpdate();
        }
        return had;
    }

    private static void forgetPurchases(Connection c, UUID player, UUID profile) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM medal_purchases WHERE uuid = ? AND profile = ?")) {
            ps.setString(1, player.toString());
            ps.setString(2, key(profile));
            ps.executeUpdate();
        }
    }

    /**
     * Give the rewards a player has waiting on one profile to a player on another: a coop member who left and
     * was paid out, or one whose things were claimed by the coop. Safe to repeat.
     */
    public CompletableFuture<Integer> moveRewards(UUID player, UUID from, UUID toPlayer, UUID to) {
        return submit("moving rewards to another profile", c -> transaction(c, () -> {
            forgetMove(c, toPlayer, to);
            rememberMove(c, player, from, toPlayer, to);
            try (PreparedStatement ps = c.prepareStatement("UPDATE pending_rewards SET uuid = ?, profile = ? "
                    + "WHERE uuid = ? AND profile = ? AND claimed = ?")) {
                ps.setString(1, toPlayer.toString());
                ps.setString(2, to.toString());
                ps.setString(3, player.toString());
                ps.setString(4, from.toString());
                ps.setInt(5, UNCLAIMED);
                return ps.executeUpdate();
            }
        }));
    }

    /**
     * A move is remembered, because a reward can turn up afterwards that still names the old profile: a contest
     * that was running, a claim that is put back, a stuck reward staff restore.
     */
    private static void rememberMove(Connection c, UUID player, UUID from, UUID toPlayer, UUID to) throws SQLException {
        forgetMove(c, player, from);
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO profile_moves (uuid, profile, to_uuid, to_profile) VALUES (?, ?, ?, ?)")) {
            ps.setString(1, player.toString());
            ps.setString(2, from.toString());
            ps.setString(3, toPlayer == null ? null : toPlayer.toString());
            ps.setString(4, to == null ? null : to.toString());
            ps.executeUpdate();
        }
    }

    private static void forgetMove(Connection c, UUID player, UUID profile) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM profile_moves WHERE uuid = ? AND profile = ?")) {
            ps.setString(1, player.toString());
            ps.setString(2, profile.toString());
            ps.executeUpdate();
        }
    }

    /** The player is on this profile (again), so what they earn on it stays there. */
    public CompletableFuture<Void> forgetMove(UUID player, UUID profile) {
        return submit("noting a player's profile", c -> {
            forgetMove(c, player, profile);
            return null;
        });
    }

    /** Whose something is; {@code lost} when it went with its profile. */
    private record Owner(UUID player, UUID profile, boolean lost) {
    }

    /** Where a player's things on a profile are now. */
    private static Owner ownerNow(Connection c, UUID player, UUID profile) throws SQLException {
        Owner owner = new Owner(player, profile, false);
        // each step leads to a profile that was in use later; the limit only guards against damaged data
        for (int step = 0; step < 20 && owner.profile() != null; step++) {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT to_uuid, to_profile FROM profile_moves WHERE uuid = ? AND profile = ?")) {
                ps.setString(1, owner.player().toString());
                ps.setString(2, owner.profile().toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        return owner;
                    }
                    UUID to = uuid(rs.getString("to_profile"));
                    if (to == null) {
                        return new Owner(owner.player(), owner.profile(), true);
                    }
                    owner = new Owner(uuid(rs.getString("to_uuid")), to, false);
                }
            }
        }
        return owner;
    }

    // an unclaimed reward goes where the rest of its profile's things went
    private static void followMoves(Connection c, int id) throws SQLException {
        Owner named;
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT uuid, profile FROM pending_rewards WHERE id = ? AND claimed = ?")) {
            ps.setInt(1, id);
            ps.setInt(2, UNCLAIMED);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return;
                }
                named = new Owner(uuid(rs.getString("uuid")), uuid(rs.getString("profile")), false);
            }
        }
        Owner now = ownerNow(c, named.player(), named.profile());
        if (now.equals(named)) {
            return;
        }
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE pending_rewards SET uuid = ?, profile = ?, claimed = ? WHERE id = ?")) {
            ps.setString(1, now.player().toString());
            ps.setString(2, now.profile().toString());
            ps.setInt(3, now.lost() ? LOST : UNCLAIMED);
            ps.setInt(4, id);
            ps.executeUpdate();
        }
    }

    // staff gave it back knowingly: with its profile gone, it can be claimed on any
    private static void freeIfLost(Connection c, int id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE pending_rewards SET claimed = ?, profile = NULL WHERE id = ? AND claimed = ?")) {
            ps.setInt(1, UNCLAIMED);
            ps.setInt(2, id);
            ps.setInt(3, LOST);
            ps.executeUpdate();
        }
    }

    // medals owed for something that began on a profile which may have been left since
    private void addMedals(Connection c, UUID player, UUID profile, Medals medals) throws SQLException {
        Owner now = ownerNow(c, player, profile);
        if (!now.lost()) {
            changeMedals(c, now.player(), now.profile(), medals);
        }
    }

    /** The profile a player's rewards were earned on is gone, and they with it. Returns their ids. */
    public CompletableFuture<List<Integer>> loseRewards(UUID player, UUID profile) {
        return submit("dropping a profile's rewards", c -> transaction(c, () -> {
            rememberMove(c, player, profile, null, null);
            List<Integer> ids = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT id FROM pending_rewards WHERE uuid = ? AND profile = ? AND claimed = ?")) {
                ps.setString(1, player.toString());
                ps.setString(2, profile.toString());
                ps.setInt(3, UNCLAIMED);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        ids.add(rs.getInt("id"));
                    }
                }
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE pending_rewards SET claimed = ? WHERE uuid = ? AND profile = ? AND claimed = ?")) {
                ps.setInt(1, LOST);
                ps.setString(2, player.toString());
                ps.setString(3, profile.toString());
                ps.setInt(4, UNCLAIMED);
                ps.executeUpdate();
            }
            return ids;
        }));
    }

    /**
     * Take a reward for a claim, if it is still unclaimed and belongs to this player: it moves to
     * {@link #PAYING} until {@link #paid} or {@link #unclaim}. Returns true only for the one call that
     * took it; this atomic update is the whole defence against double-claiming.
     */
    public CompletableFuture<Boolean> claim(int id, UUID player) {
        return move("claiming a reward", id, player, UNCLAIMED, PAYING);
    }

    /**
     * A taken reward's commands have run: it is claimed for good, and its medals are added in the same
     * transaction. True if it was being paid.
     */
    public CompletableFuture<Boolean> paid(int id, UUID player, UUID profile, Medals medals) {
        return submit("finishing a claim", c -> transaction(c, () -> {
            boolean done = move(c, id, player, PAYING, CLAIMED);
            if (done && !medals.isNone()) {
                changeMedals(c, player, profile, medals);
            }
            return done;
        }));
    }

    /** Put a taken reward back, when its commands did not run. True if it was being paid. */
    public CompletableFuture<Boolean> unclaim(int id, UUID player) {
        return submit("putting back a reward", c -> transaction(c, () -> unclaim(c, id, player)));
    }

    private static boolean unclaim(Connection c, int id, UUID player) throws SQLException {
        boolean done = move(c, id, player, PAYING, UNCLAIMED);
        if (done) {
            followMoves(c, id);
        }
        return done;
    }

    /**
     * Put back claims in one task, so a shutdown, which takes no new tasks, can't come between them.
     *
     * @param taken asked on the worker, once the claims queued before have answered
     */
    public void unclaimAll(Map<Integer, UUID> claims, Predicate<Integer> taken) {
        submit("putting back rewards", c -> {
            for (Map.Entry<Integer, UUID> claim : claims.entrySet()) {
                if (taken.test(claim.getKey())) {
                    unclaim(c, claim.getKey(), claim.getValue());
                }
            }
            return null;
        });
    }

    /** Give medals back in one task. {@code owed} is asked on the worker, after what is already queued. */
    public void refund(Supplier<List<MedalChange>> owed) {
        submit("giving medals back", c -> {
            for (MedalChange change : owed.get()) {
                addMedals(c, change.player(), change.profile(), change.by());
            }
            return null;
        });
    }

    /** Medals to add to a player's balance on a profile. */
    public record MedalChange(UUID player, UUID profile, Medals by) {
    }

    private CompletableFuture<Boolean> move(String what, int id, UUID player, int from, int to) {
        return submit(what, c -> move(c, id, player, from, to));
    }

    private static boolean move(Connection c, int id, UUID player, int from, int to) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE pending_rewards SET claimed = ? WHERE id = ? AND uuid = ? AND claimed = ?")) {
            ps.setInt(1, to);
            ps.setInt(2, id);
            ps.setString(3, player.toString());
            ps.setInt(4, from);
            return ps.executeUpdate() == 1;
        }
    }

    /** A reward cut off mid-claim by a crash: staff decide whether it was paid. */
    public record StuckReward(int id, UUID player, String playerName, String bracket, String eventName, long timestamp) {
    }

    /** Rewards left in {@link #PAYING}, oldest first. */
    public CompletableFuture<List<StuckReward>> stuck() {
        return submit("listing stuck rewards", c -> {
            List<StuckReward> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT id, uuid, player_name, bracket, event_name, "
                    + "timestamp FROM pending_rewards WHERE claimed = ? ORDER BY id")) {
                ps.setInt(1, PAYING);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(new StuckReward(rs.getInt("id"), UUID.fromString(rs.getString("uuid")),
                                rs.getString("player_name"), rs.getString("bracket"), rs.getString("event_name"),
                                rs.getLong("timestamp")));
                    }
                }
            }
            return out;
        });
    }

    /** A stored reward as staff see it; {@code state} is {@link #UNCLAIMED}, {@link #PAYING}, ... */
    public record RewardLine(int id, String playerName, String bracket, String eventName, long timestamp, int state) {
    }

    /** The latest rewards earned under a name, newest first. */
    public CompletableFuture<List<RewardLine>> rewardsOf(String playerName, int limit) {
        return submit("listing a player's rewards", c -> {
            List<RewardLine> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT id, player_name, bracket_display, event_name, timestamp, "
                    + "claimed FROM pending_rewards WHERE LOWER(player_name) = LOWER(?) ORDER BY id DESC LIMIT ?")) {
                ps.setString(1, playerName);
                ps.setInt(2, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(new RewardLine(rs.getInt("id"), rs.getString("player_name"), rs.getString("bracket_display"),
                                rs.getString("event_name"), rs.getLong("timestamp"), rs.getInt("claimed")));
                    }
                }
            }
            return out;
        });
    }

    /** Give a claimed reward once more, as a new one to claim. The new reward's id, or -1 if it isn't a claimed one. */
    public CompletableFuture<Integer> reissue(int id) {
        return submit("giving a reward again", c -> {
            String columns = "uuid, player_name, event_name, crop, score, personal_best, bracket, bracket_display, position, "
                    + "total_participants, commands, timestamp, profile";
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO pending_rewards (" + columns + ", claimed) SELECT "
                    + columns + ", " + UNCLAIMED + " FROM pending_rewards WHERE id = ? AND claimed = " + CLAIMED,
                    Statement.RETURN_GENERATED_KEYS)) {
                ps.setInt(1, id);
                if (ps.executeUpdate() != 1) {
                    return -1;
                }
                int fresh;
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    fresh = keys.next() ? keys.getInt(1) : -1;
                }
                followMoves(c, fresh);
                freeIfLost(c, fresh);
                return fresh;
            }
        });
    }

    /**
     * Settle a stuck reward by staff: back to claimable, or marked paid. A reward lost with its profile can be
     * given back too; it is then claimable on any profile. True if there was something to settle.
     */
    public CompletableFuture<Boolean> settleStuck(int id, boolean giveBack) {
        return submit("settling a stuck reward", c -> transaction(c, () -> {
            Medals medals = Medals.NONE;
            UUID player = null;
            UUID profile = null;
            if (!giveBack) {
                // given, but the crash came before its medals were added
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT uuid, profile, commands FROM pending_rewards WHERE id = ? AND claimed = " + PAYING)) {
                    ps.setInt(1, id);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            player = uuid(rs.getString("uuid"));
                            profile = uuid(rs.getString("profile"));
                            medals = Medals.in(actions(rs.getString("commands")));
                        }
                    }
                }
            }
            try (PreparedStatement ps = c.prepareStatement(giveBack
                    ? "UPDATE pending_rewards SET profile = CASE WHEN claimed = " + LOST + " THEN NULL ELSE profile END, "
                    + "claimed = " + UNCLAIMED + " WHERE id = ? AND claimed IN (" + PAYING + ", " + LOST + ")"
                    : "UPDATE pending_rewards SET claimed = " + CLAIMED + " WHERE id = ? AND claimed = " + PAYING)) {
                ps.setInt(1, id);
                if (ps.executeUpdate() != 1) {
                    return false;
                }
            }
            if (giveBack) {
                followMoves(c, id);
                freeIfLost(c, id);
            } else if (!medals.isNone()) {
                addMedals(c, player, profile, medals);
            }
            return true;
        }));
    }
}
