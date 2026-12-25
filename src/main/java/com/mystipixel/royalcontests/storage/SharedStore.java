package com.mystipixel.royalcontests.storage;

import com.mystipixel.royalcontests.contest.SharedScores;
import com.mystipixel.royalcontests.contest.SharedScores.Out;
import com.mystipixel.royalcontests.contest.SharedScores.Score;
import com.mystipixel.royalcontests.storage.Database.Placing;
import com.mystipixel.royalcontests.storage.Database.Recorded;
import com.mystipixel.royalcontests.storage.Records.Result;

import java.io.File;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.ToIntFunction;

/**
 * The contest several servers run together, in the database they share.
 *
 * <p>No server is in charge. Whatever changes the schedule or a contest's state first locks the one row of
 * {@code shared_schedule}, so two servers never both start, end or pay out a contest. All times are the
 * database's, or a server's own clock set by it, since the servers' own clocks differ.
 */
public final class SharedStore {

    public static final int OPEN = 0;
    public static final int ENDED = 1;
    public static final int CANCELLED = 2;

    /** How a contest came about, which decides what it moves on in the schedule. */
    public enum Origin { MANUAL, INTERVAL, BREAK }

    /** A server not heard from for this long is taken to be gone. */
    static final long GONE_AFTER = 10_000L;
    /**
     * The longest the results wait for a server that took part and hasn't sent its last scores, from the first try
     * to work them out: after an outage of the database, every server gets this long to come back.
     */
    static final long LONGEST_WAIT = 20_000L;
    // tries to store the results before they are kept in a file instead
    private static final int TRIES = 5;
    // and how long to wait between tries after that
    private static final long REST = 30_000L;
    private static final long DAY = 86_400_000L;

    /** Where the schedule stands. {@code revision} changes with every change to it. */
    public record Schedule(long revision, long lastSlot, long breakIndex, long breakAnchor, long notBefore) {
    }

    /** A stored contest. {@code header} is its event, crops and boost. */
    public record Row(String id, String header, int state, long endAt) {
    }

    /** What a server tells the others. {@code contest} is the one it is in, or null. */
    public record Update(String contest, List<Score> scores, boolean closed) {
    }

    /** One placing of a contest that has ended, as every server announces it. */
    public record Announced(Result result, UUID profile, Recorded recorded) {
    }

    /** Another server that shares these contests. */
    public record Peer(String name, String files) {
    }

    /**
     * How things stand.
     *
     * @param offset  what to add to this server's clock to get the database's, right to within {@code trip} ms
     * @param mine    the contest this server said it is in; null if it said none, or it is gone
     * @param open    the contest that is counting down or running, or null
     * @param scores  of {@code open}
     * @param outcome of {@code mine}, when it has ended
     * @param failure why the results of {@code mine} couldn't be stored, or null
     */
    public record View(long offset, long trip, Exception failure, Schedule schedule, Row mine, Row open, List<Score> scores, List<Out> outs,
                       List<Announced> outcome, List<Peer> peers) {
    }

    /** Works out the placings from the final scores. Called on the database worker. */
    public interface Finisher {
        List<Placing> placings(List<Score> scores, List<Out> outs, long finishedAt);
    }

    /** Keeps results the database refuses in a file. */
    public interface Keeper {
        /** The file, or null if it couldn't be written. */
        File keep(List<Placing> placings);
    }

    private final Keeper keeper;
    // of the contest whose results couldn't be stored; only used on the database worker
    private String failedContest;
    private int failures;
    private long lastTry;
    private File kept;
    private final Database database;
    private final String server;
    private final String name;

    /** @param server unique to this start of this server; @param name what staff know it by */
    public SharedStore(Database database, String server, String name, Keeper keeper) {
        this.keeper = keeper;
        this.database = database;
        this.server = server;
        this.name = name;
    }

    /** Create the tables. On the calling thread, like {@link Database#open}. */
    public void open() throws SQLException {
        String text = database.isMysql() ? "MEDIUMTEXT" : "TEXT";
        try (Connection c = database.connection(); Statement s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE IF NOT EXISTS shared_schedule (id INT PRIMARY KEY, revision BIGINT NOT NULL, "
                    + "last_slot BIGINT NOT NULL, break_index BIGINT NOT NULL, break_anchor BIGINT NOT NULL, "
                    + "not_before BIGINT NOT NULL)");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS shared_contests (contest_id VARCHAR(96) PRIMARY KEY, "
                    + "header " + text + " NOT NULL, state INT NOT NULL, origin VARCHAR(16) NOT NULL, "
                    + "start_at BIGINT NOT NULL, end_at BIGINT NOT NULL, created_at BIGINT NOT NULL, settling_since BIGINT, outcome " + text + ")");
            // one row for each server a player scored on; profile is '' without RoyalSkyblock
            s.executeUpdate("CREATE TABLE IF NOT EXISTS shared_scores (contest_id VARCHAR(96) NOT NULL, "
                    + "server VARCHAR(36) NOT NULL, uuid VARCHAR(36) NOT NULL, crop VARCHAR(64) NOT NULL, "
                    + "player_name VARCHAR(64) NOT NULL, profile VARCHAR(36) NOT NULL, joined_at BIGINT NOT NULL, "
                    + "score BIGINT NOT NULL, PRIMARY KEY (contest_id, server, uuid, crop))");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS shared_outs (contest_id VARCHAR(96) NOT NULL, "
                    + "uuid VARCHAR(36) NOT NULL, player_name VARCHAR(64) NOT NULL, is_out INT NOT NULL, since BIGINT NOT NULL, "
                    + "PRIMARY KEY (contest_id, uuid))");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS shared_servers (server VARCHAR(36) PRIMARY KEY, "
                    + "name VARCHAR(128) NOT NULL, files VARCHAR(64) NOT NULL, started_at BIGINT NOT NULL, "
                    + "seen_at BIGINT NOT NULL, closed_contest VARCHAR(96))");
            long now = now(c);
            // nothing due before now runs: these servers have never run a contest together
            s.executeUpdate((database.isMysql() ? "INSERT IGNORE" : "INSERT OR IGNORE") + " INTO shared_schedule "
                    + "(id, revision, last_slot, break_index, break_anchor, not_before) VALUES (1, 0, "
                    + "-9223372036854775808, 0, " + now + ", " + now + ")");
        }
    }

    private long now(Connection c) throws SQLException {
        return now(c, database);
    }

    private static long now(Connection c, Database database) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(database.isMysql()
                ? "SELECT TIMESTAMPDIFF(MICROSECOND, '1970-01-01', UTC_TIMESTAMP(3)) DIV 1000"
                : "SELECT CAST((julianday('now') - 2440587.5) * 86400000 AS INTEGER)")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    // held until the transaction ends; every change to the schedule or a contest's state takes it first
    private static void lock(Connection c) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.executeUpdate("UPDATE shared_schedule SET revision = revision WHERE id = 1");
        }
    }

    /**
     * Store this server's scores, end the contest if it is time, and read how things stand.
     *
     * @param files      names the content of the files the servers must have in common
     * @param dropUnseen a contest whose end no server was there for is dropped, not paid out
     */
    public CompletableFuture<View> sync(Update update, String files, Finisher finisher, ToIntFunction<String> bracketRank,
                                        boolean dropUnseen) {
        return database.quietly(c -> {
            long asked = System.currentTimeMillis();
            long now = now(c);
            long answered = System.currentTimeMillis();
            Database.transaction(c, () -> {
                store(c, update);
                heartbeat(c, update, files, now);
                return null;
            });
            Exception failure = null;
            Row mine = update.contest() == null ? null : row(c, "contest_id = ?", update.contest());
            if (mine != null && mine.state() == OPEN && update.closed() && now >= mine.endAt()) {
                failure = tryToFinish(c, update.contest(), finisher, bracketRank, dropUnseen, now);
                mine = row(c, "contest_id = ?", update.contest());
            }
            Row open = mine != null && mine.state() == OPEN ? mine : row(c, "state = " + OPEN, null);
            return new View(now - (asked + answered) / 2, answered - asked, failure, schedule(c), mine, open, open == null ? List.of() : scores(c, open.id()),
                    open == null ? List.of() : outs(c, open.id()),
                    mine != null && mine.state() == ENDED ? outcome(c, mine.id()) : List.of(), peers(c, now));
        });
    }

    /** This server stops: its scores stay, and nobody waits for it. */
    public CompletableFuture<Void> leave(Update update) {
        return database.submit("leaving the shared contest", c -> Database.transaction(c, () -> {
            store(c, update);
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM shared_servers WHERE server = ?")) {
                ps.setString(1, server);
                ps.executeUpdate();
            }
            return null;
        }));
    }

    // totals, not differences: storing them twice changes nothing
    private void store(Connection c, Update update) throws SQLException {
        if (update.scores().isEmpty()) {
            return;
        }
        String columns = "INSERT INTO shared_scores (contest_id, server, uuid, crop, player_name, profile, joined_at, score) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?) ";
        // the profile of an entry already stored is changed by moved() alone
        try (PreparedStatement ps = c.prepareStatement(columns + (database.isMysql()
                ? "ON DUPLICATE KEY UPDATE profile = IF(joined_at = VALUES(joined_at), profile, VALUES(profile)), "
                + "joined_at = VALUES(joined_at), player_name = VALUES(player_name), score = VALUES(score)"
                : "ON CONFLICT(contest_id, server, uuid, crop) DO UPDATE SET "
                + "profile = CASE WHEN joined_at = excluded.joined_at THEN profile ELSE excluded.profile END, "
                + "joined_at = excluded.joined_at, player_name = excluded.player_name, score = excluded.score"))) {
            for (Score score : update.scores()) {
                ps.setString(1, update.contest());
                ps.setString(2, server);
                ps.setString(3, score.player().toString());
                ps.setString(4, score.crop());
                ps.setString(5, score.name());
                ps.setString(6, key(score.profile()));
                ps.setLong(7, score.joinedAt());
                ps.setLong(8, score.score());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private void heartbeat(Connection c, Update update, String files, long now) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO shared_servers "
                + "(server, name, files, started_at, seen_at, closed_contest) VALUES (?, ?, ?, ?, ?, ?) " + (database.isMysql()
                ? "ON DUPLICATE KEY UPDATE files = VALUES(files), seen_at = VALUES(seen_at), closed_contest = VALUES(closed_contest)"
                : "ON CONFLICT(server) DO UPDATE SET files = excluded.files, seen_at = excluded.seen_at, "
                + "closed_contest = excluded.closed_contest"))) {
            ps.setString(1, server);
            ps.setString(2, name);
            ps.setString(3, files);
            ps.setLong(4, now);
            ps.setLong(5, now);
            ps.setString(6, update.closed() ? update.contest() : null);
            ps.executeUpdate();
        }
    }

    // a failure here must not keep the servers from hearing of each other, nor hold up the contests to come
    private Exception tryToFinish(Connection c, String contest, Finisher finisher, ToIntFunction<String> bracketRank,
                                  boolean dropUnseen, long now) {
        if (!contest.equals(failedContest)) {
            failedContest = contest;
            failures = 0;
            kept = null;
        } else if (failures >= TRIES && now - lastTry < REST) {
            return null;
        }
        lastTry = now;
        try {
            long settling = settlingSince(c, contest, now);
            Database.transaction(c, () -> {
                finish(c, contest, finisher, bracketRank, dropUnseen, settling, now);
                return null;
            });
            return null;
        } catch (SQLException | RuntimeException failed) {
            if (++failures >= TRIES) {
                try {
                    Database.transaction(c, () -> {
                        keep(c, contest, finisher, now);
                        return null;
                    });
                } catch (SQLException | RuntimeException again) {
                    failed.addSuppressed(again);
                }
            }
            return failed;
        }
    }

    /**
     * The file stays even if the contest can't be closed now, or it isn't known whether it was. Results have the
     * same time of ending on every try, by which it shows that they are stored already.
     */
    private void keep(Connection c, String contest, Finisher finisher, long now) throws SQLException {
        lock(c);
        Row row = row(c, "contest_id = ?", contest);
        if (row == null || row.state() != OPEN) {
            return;
        }
        List<Placing> placings = finisher.placings(scores(c, contest), outs(c, contest), settlingSince(c, contest, now));
        if (kept == null && !placings.isEmpty()) {
            kept = keeper.keep(placings);
            if (kept == null) {
                return;
            }
        }
        close(c, contest, ENDED, write(unpaid(placings)), now);
    }

    // stored or kept some other way, so there is no reward to name
    private static List<Announced> unpaid(List<Placing> placings) {
        return placings.stream().map(placing -> new Announced(placing.result(), null, new Recorded(false, -1))).toList();
    }

    // when the results were first due; it never changes after that
    private static long settlingSince(Connection c, String contest, long now) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "UPDATE shared_contests SET settling_since = ? WHERE contest_id = ? AND settling_since IS NULL")) {
            ps.setLong(1, now);
            ps.setString(2, contest);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = c.prepareStatement("SELECT settling_since FROM shared_contests WHERE contest_id = ?")) {
            ps.setString(1, contest);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : now;
            }
        }
    }

    /** For a server that runs alone: contests still open from when it shared them, with no server left to end them. */
    public static CompletableFuture<List<String>> leftOpen(Database database) {
        return database.quietly(c -> {
            List<String> out = new ArrayList<>();
            try (ResultSet tables = c.getMetaData().getTables(c.getCatalog(), null, "shared_contests", null)) {
                if (!tables.next()) {
                    return out;
                }
            }
            try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(
                    "SELECT contest_id FROM shared_contests WHERE state = " + OPEN + " AND NOT EXISTS "
                            + "(SELECT 1 FROM shared_servers WHERE seen_at > " + (now(c, database) - GONE_AFTER) + ")")) {
                while (rs.next()) {
                    out.add(rs.getString(1));
                }
            }
            return out;
        });
    }

    private void finish(Connection c, String contest, Finisher finisher, ToIntFunction<String> bracketRank,
                        boolean dropUnseen, long settling, long now) throws SQLException {
        lock(c);
        Row row = row(c, "contest_id = ?", contest);
        if (row == null || row.state() != OPEN) {
            return;   // another server was first
        }
        // a server that stopped properly has no row; one not heard from since may still hold scores
        if (now < settling + LONGEST_WAIT && count(c, "SELECT COUNT(*) FROM shared_servers WHERE "
                + "seen_at >= (SELECT created_at FROM shared_contests WHERE contest_id = ?) "
                + "AND (closed_contest IS NULL OR closed_contest <> ?)", contest, contest) > 0) {
            return;   // a server's last scores are still to come
        }
        if (dropUnseen && count(c, "SELECT COUNT(*) FROM shared_servers WHERE seen_at > ? "
                + "AND started_at < ?", now - GONE_AFTER, row.endAt()) == 0) {
            close(c, contest, CANCELLED, null, now);
            return;
        }
        List<Placing> placings = finisher.placings(scores(c, contest), outs(c, contest), settling);
        if (Database.alreadyRecorded(c, placings)) {
            close(c, contest, ENDED, write(unpaid(placings)), now);   // from a file, see keep()
            return;
        }
        List<Announced> outcome = new ArrayList<>(placings.size());
        for (Placing placing : placings) {
            Recorded recorded = database.record(c, placing.result(), placing.reward(), bracketRank);
            outcome.add(new Announced(placing.result(), placing.reward() == null ? null : placing.reward().profile(), recorded));
        }
        close(c, contest, ENDED, write(outcome), now);
    }

    private static int count(Connection c, String sql, Object... values) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) {
                ps.setObject(i + 1, values[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    // and the schedule moves on
    private static void close(Connection c, String contest, int state, String outcome, long now) throws SQLException {
        Origin origin;
        long startAt;
        try (PreparedStatement ps = c.prepareStatement("SELECT origin, start_at FROM shared_contests WHERE contest_id = ?")) {
            ps.setString(1, contest);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                origin = Origin.valueOf(rs.getString("origin"));
                startAt = rs.getLong("start_at");
            }
        }
        try (PreparedStatement ps = c.prepareStatement("UPDATE shared_contests SET state = ?, outcome = ? WHERE contest_id = ?")) {
            ps.setInt(1, state);
            ps.setString(2, outcome);
            ps.setString(3, contest);
            ps.executeUpdate();
        }
        Schedule was = schedule(c);
        write(c, origin == Origin.INTERVAL ? Math.max(was.lastSlot(), startAt) : was.lastSlot(),
                was.breakIndex() + (origin == Origin.BREAK ? 1 : 0), now);
    }

    private static void write(Connection c, long lastSlot, long breakIndex, long breakAnchor) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("UPDATE shared_schedule SET revision = revision + 1, last_slot = ?, "
                + "break_index = ?, break_anchor = ? WHERE id = 1")) {
            ps.setLong(1, lastSlot);
            ps.setLong(2, breakIndex);
            ps.setLong(3, breakAnchor);
            ps.executeUpdate();
        }
    }

    /**
     * Start a contest's countdown, unless there is one already.
     *
     * @param revision the schedule it was planned on; it starts only if that hasn't changed. Negative for any
     * @return whether this server started it
     */
    public CompletableFuture<Boolean> begin(String contest, String header, Origin origin, long startAt, long endAt, long revision) {
        return database.submit("starting a shared contest", c -> Database.transaction(c, () -> {
            lock(c);
            if (revision >= 0 && schedule(c).revision() != revision || row(c, "state = " + OPEN, null) != null) {
                return false;
            }
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM shared_contests WHERE end_at < ? OR contest_id = ?")) {
                ps.setLong(1, now(c) - DAY);
                ps.setString(2, contest);
                ps.executeUpdate();
            }
            try (Statement s = c.createStatement()) {
                s.executeUpdate("DELETE FROM shared_scores");
                s.executeUpdate("DELETE FROM shared_outs");
                s.executeUpdate("DELETE FROM shared_servers WHERE seen_at < " + (now(c) - DAY));
            }
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO shared_contests "
                    + "(contest_id, header, state, origin, start_at, end_at, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
                ps.setLong(7, now(c));
                ps.setString(1, contest);
                ps.setString(2, header);
                ps.setInt(3, OPEN);
                ps.setString(4, origin.name());
                ps.setLong(5, startAt);
                ps.setLong(6, endAt);
                ps.executeUpdate();
            }
            return true;
        }));
    }

    /** End a running contest now; the results follow once every server has sent its scores. */
    public CompletableFuture<Boolean> stop(String contest) {
        return database.submit("ending the shared contest", c -> Database.transaction(c, () -> {
            lock(c);
            long now = now(c);
            try (PreparedStatement ps = c.prepareStatement("UPDATE shared_contests SET end_at = ? WHERE contest_id = ? "
                    + "AND state = " + OPEN + " AND end_at > ?")) {
                ps.setLong(1, now);
                ps.setString(2, contest);
                ps.setLong(3, now);
                return ps.executeUpdate() == 1;
            }
        }));
    }

    public CompletableFuture<Boolean> cancel(String contest) {
        return database.submit("cancelling the shared contest", c -> Database.transaction(c, () -> {
            lock(c);
            Row row = row(c, "contest_id = ?", contest);
            if (row == null || row.state() != OPEN) {
                return false;
            }
            close(c, contest, CANCELLED, null, now(c));
            return true;
        }));
    }

    /** Move the schedule on past a contest that is left out. False when it has changed since {@code planned}. */
    public CompletableFuture<Boolean> skip(Schedule planned, long lastSlot, long breakIndex, long breakAnchor) {
        return database.submit("skipping a shared contest", c -> Database.transaction(c, () -> {
            lock(c);
            if (schedule(c).revision() != planned.revision()) {
                return false;
            }
            write(c, lastSlot, breakIndex, breakAnchor);
            return true;
        }));
    }

    /** Take a player out of the contest, or let them join it again from zero. True when they are out now. */
    public CompletableFuture<Boolean> toggleOut(String contest, UUID player, String name) {
        return database.submit("disqualifying a player", c -> Database.transaction(c, () -> {
            lock(c);
            boolean out = outs(c, contest).stream().noneMatch(o -> o.player().equals(player) && o.out());
            try (PreparedStatement ps = c.prepareStatement("DELETE FROM shared_outs WHERE contest_id = ? AND uuid = ?")) {
                ps.setString(1, contest);
                ps.setString(2, player.toString());
                ps.executeUpdate();
            }
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO shared_outs (contest_id, uuid, player_name, is_out, since) "
                    + "VALUES (?, ?, ?, ?, ?)")) {
                ps.setString(1, contest);
                ps.setString(2, player.toString());
                ps.setString(3, name);
                ps.setInt(4, out ? 1 : 0);
                ps.setLong(5, now(c));
                ps.executeUpdate();
            }
            return out;
        }));
    }

    /** A player's entries on a profile go with them to another one, on every server. */
    public CompletableFuture<Integer> moved(String contest, UUID player, UUID from, UUID to) {
        return database.submit("moving a contest entry to another profile", c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE shared_scores SET profile = ? WHERE contest_id = ? AND uuid = ? AND profile = ?")) {
                ps.setString(1, key(to));
                ps.setString(2, contest);
                ps.setString(3, player.toString());
                ps.setString(4, key(from));
                return ps.executeUpdate();
            }
        });
    }

    private static Schedule schedule(Connection c) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT * FROM shared_schedule WHERE id = 1")) {
            if (!rs.next()) {
                throw new SQLException("shared_schedule is empty; restart the server to set it up again");
            }
            return new Schedule(rs.getLong("revision"), rs.getLong("last_slot"), rs.getLong("break_index"),
                    rs.getLong("break_anchor"), rs.getLong("not_before"));
        }
    }

    private static Row row(Connection c, String where, String value) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT contest_id, header, state, end_at FROM shared_contests WHERE " + where)) {
            if (value != null) {
                ps.setString(1, value);
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? new Row(rs.getString("contest_id"), rs.getString("header"), rs.getInt("state"),
                        rs.getLong("end_at")) : null;
            }
        }
    }

    private static List<Score> scores(Connection c, String contest) throws SQLException {
        List<Score> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT * FROM shared_scores WHERE contest_id = ?")) {
            ps.setString(1, contest);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Score(rs.getString("server"), UUID.fromString(rs.getString("uuid")), rs.getString("player_name"),
                            rs.getString("crop"), uuid(rs.getString("profile")), rs.getLong("joined_at"), rs.getLong("score")));
                }
            }
        }
        return out;
    }

    private static List<Out> outs(Connection c, String contest) throws SQLException {
        List<Out> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT * FROM shared_outs WHERE contest_id = ?")) {
            ps.setString(1, contest);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Out(UUID.fromString(rs.getString("uuid")), rs.getString("player_name"), rs.getInt("is_out") == 1, rs.getLong("since")));
                }
            }
        }
        return out;
    }

    private List<Peer> peers(Connection c, long now) throws SQLException {
        List<Peer> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT name, files FROM shared_servers WHERE server <> ? AND seen_at > ?")) {
            ps.setString(1, server);
            ps.setLong(2, now - GONE_AFTER);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new Peer(rs.getString("name"), rs.getString("files")));
                }
            }
        }
        return out;
    }

    private static List<Announced> outcome(Connection c, String contest) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT outcome FROM shared_contests WHERE contest_id = ?")) {
            ps.setString(1, contest);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? read(rs.getString("outcome")) : List.of();
            }
        }
    }

    // one line a placing, its values apart by tabs
    static String write(List<Announced> outcome) {
        StringBuilder out = new StringBuilder();
        for (Announced a : outcome) {
            Result r = a.result();
            out.append(String.join("\t", r.contestId(), r.event(), r.crop(), r.player().toString(),
                    r.playerName().replaceAll("[\t\n]", " "), String.valueOf(r.score()), String.valueOf(r.position()),
                    String.valueOf(r.total()), r.bracket() == null ? "" : r.bracket(), String.valueOf(r.finishedAt()),
                    key(a.profile()), String.valueOf(a.recorded().newBest()), String.valueOf(a.recorded().rewardId()))).append('\n');
        }
        return out.toString();
    }

    static List<Announced> read(String raw) {
        List<Announced> out = new ArrayList<>();
        for (String line : raw == null ? List.<String>of() : raw.lines().toList()) {
            String[] v = line.split("\t", -1);
            out.add(new Announced(new Result(v[0], v[1], v[2], UUID.fromString(v[3]), v[4], Long.parseLong(v[5]),
                    Integer.parseInt(v[6]), Integer.parseInt(v[7]), v[8].isEmpty() ? null : v[8], Long.parseLong(v[9])),
                    uuid(v[10]), new Recorded(Boolean.parseBoolean(v[11]), Integer.parseInt(v[12]))));
        }
        return out;
    }

    private static String key(UUID profile) {
        return profile == null ? "" : profile.toString();
    }

    private static UUID uuid(String raw) {
        return raw == null || raw.isEmpty() ? null : UUID.fromString(raw);
    }
}
