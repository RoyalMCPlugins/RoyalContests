package com.mystipixel.royalcontests.storage;

import com.mystipixel.royalcommon.profile.ProfileKey;
import com.mystipixel.royalcommon.profile.ProfileRows;
import com.mystipixel.royalcommon.storage.Tx;
import com.mystipixel.royalcontests.hook.SkyblockProfiles;
import com.mystipixel.royalcontests.medal.Medals;
import com.mystipixel.royalcontests.storage.Records.PlayerStats;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.ToIntFunction;
import java.util.logging.Logger;

/**
 * What a player has on a profile, for whoever moves it: rewards, medals, shop purchases, records and history.
 * Rewards and medals go wherever the profile's things go. Records, history and what counts against a shop limit are
 * about the person, so they never go to somebody else.
 */
public final class ProfileThings implements ProfileRows {

    private static final String OLD = "COALESCE(profile, '') = ''";
    private static final String ON_A_PROFILE = "COALESCE(profile, '') NOT IN ('', '" + Database.ANY_PROFILE + "')";
    private static final String STILL_OWED = "claimed IN (" + Database.UNCLAIMED + ", " + Database.PAYING + ")";
    private static final String ANY_MEDALS = "(gold > 0 OR silver > 0 OR bronze > 0)";

    private final Database database;
    private final ToIntFunction<String> bracketRank;
    private final BooleanSupplier skyblockRuns;
    private final Logger logger;

    /** @param bracketRank orders bracket ids, lower being better */
    public ProfileThings(Database database, ToIntFunction<String> bracketRank, BooleanSupplier skyblockRuns, Logger logger) {
        this.database = database;
        this.bracketRank = bracketRank;
        this.skyblockRuns = skyblockRuns;
        this.logger = logger;
    }

    // contest_results is left out: only its profile column changes, and it can be large
    @Override
    public List<String> tables() {
        return List.of("player_stats", "profile_stats", "pending_rewards", "medals", "medal_purchases", "profile_moves");
    }

    /**
     * Records are per profile only since this class exists. Before, rewards and medals were too, but records without a
     * profile were still everybody's, so with RoyalSkyblock running those say nothing against moving the old ones.
     */
    @Override
    public boolean anyProfileRows(Connection c) throws SQLException {
        return any(c, "SELECT 1 FROM profile_stats LIMIT 1")
                || !skyblockRuns.getAsBoolean()
                && (any(c, "SELECT 1 FROM pending_rewards WHERE " + ON_A_PROFILE + " LIMIT 1")
                || any(c, "SELECT 1 FROM medals WHERE profile <> '' LIMIT 1"));
    }

    @Override
    public boolean hasRows(Connection c, ProfileKey key) throws SQLException {
        String player = key.player().toString();
        UUID profile = profile(key);
        boolean any = anyRows(c, player, profile, key.scope());
        if (any && profile == null && skyblockRuns.getAsBoolean()) {
            lookAgain(c, player);
        }
        return any;
    }

    // The player had nothing from before RoyalSkyblock and the helper noted them down as dealt with, but a contest from
    // before was stored late. Without that note it is moved like anybody's old things. The helper asks for the rows before
    // it reads the note.
    private static void lookAgain(Connection c, String player) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM " + SkyblockProfiles.TABLE_PREFIX
                + "_profile_players WHERE player = ? AND profile = ''")) {
            ps.setString(1, player);
            ps.executeUpdate();
        }
    }

    private static boolean anyRows(Connection c, String player, UUID profile, String scope) throws SQLException {
        return (profile == null ? any(c, "SELECT 1 FROM player_stats WHERE uuid = ? LIMIT 1", player)
                : any(c, "SELECT 1 FROM profile_stats WHERE uuid = ? AND profile = ? LIMIT 1", player, scope))
                || any(c, "SELECT 1 FROM pending_rewards WHERE uuid = ? AND COALESCE(profile, '') = ? AND " + STILL_OWED
                + " LIMIT 1", player, scope)
                || any(c, "SELECT 1 FROM medals WHERE uuid = ? AND profile = ? AND " + ANY_MEDALS, player, scope)
                || any(c, "SELECT 1 FROM medal_purchases WHERE uuid = ? AND profile = ? LIMIT 1", player, scope);
    }

    @Override
    public List<UUID> playersWithOldRows(Connection c, int limit) throws SQLException {
        List<UUID> out = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT uuid FROM player_stats UNION SELECT uuid FROM pending_rewards WHERE "
                + OLD + " AND " + STILL_OWED + " UNION SELECT uuid FROM medals WHERE profile = '' AND " + ANY_MEDALS
                + " UNION SELECT uuid FROM medal_purchases WHERE profile = '' LIMIT ?")) {
            ps.setInt(1, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(UUID.fromString(rs.getString(1)));
                }
            }
        }
        return out;
    }

    // The move is remembered first. That holds up another server that is storing a result for the old profile, so what
    // it stores is either there for the updates below or follows by itself.
    @Override
    public void move(Tx tx, ProfileKey fromKey, ProfileKey toKey, Why why) throws SQLException {
        Connection c = tx.connection();
        UUID player = fromKey.player();
        UUID from = profile(fromKey);
        UUID toPlayer = toKey.player();
        UUID to = profile(toKey);
        Database.forgetMove(c, toPlayer, to);
        Database.rememberMove(c, player, from, toPlayer, to);
        boolean theirOwn = player.equals(toPlayer);

        // One being claimed right now is put back or settled under its player's name, so it moves along only when that
        // stays the same. A claimed or lost one can still be given again.
        try (PreparedStatement ps = c.prepareStatement("UPDATE pending_rewards SET uuid = ?, profile = ? WHERE uuid = ? "
                + "AND COALESCE(profile, '') = ?" + (theirOwn ? "" : " AND claimed = " + Database.UNCLAIMED))) {
            ps.setString(1, toPlayer.toString());
            ps.setString(2, to == null ? null : to.toString());
            ps.setString(3, player.toString());
            ps.setString(4, Database.key(from));
            ps.executeUpdate();
        }
        Medals medals = database.takeAll(c, player, from);
        if (!medals.isNone()) {
            database.changeMedals(c, toPlayer, to, medals);
        }
        if (theirOwn) {
            for (Map.Entry<String, Integer> bought : database.lockPurchases(c, player, from).entrySet()) {
                database.addPurchases(c, player, to, bought.getKey(), bought.getValue());
            }
            for (PlayerStats stats : database.lockStats(c, player, from)) {
                database.addStats(c, player, to, stats, bracketRank);
            }
            deleteStats(c, player, from);
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE contest_results SET profile = ? WHERE uuid = ? AND COALESCE(profile, '') = ?")) {
                ps.setString(1, to == null ? null : to.toString());
                ps.setString(2, player.toString());
                ps.setString(3, Database.key(from));
                ps.executeUpdate();
            }
        }
        Database.forgetPurchases(c, player, from);
    }

    // The rewards stay for staff to give back, and the results because they show which contests have been stored.
    @Override
    public void delete(Tx tx, ProfileKey key) throws SQLException {
        Connection c = tx.connection();
        UUID player = key.player();
        UUID profile = profile(key);
        Database.rememberMove(c, player, profile, null, null);
        List<Integer> lost = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT id FROM pending_rewards WHERE uuid = ? "
                + "AND COALESCE(profile, '') = ? AND claimed = " + Database.UNCLAIMED + tx.dialect().forUpdate())) {
            ps.setString(1, player.toString());
            ps.setString(2, key.scope());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    lost.add(rs.getInt(1));
                }
            }
        }
        try (PreparedStatement ps = c.prepareStatement("UPDATE pending_rewards SET claimed = " + Database.LOST
                + " WHERE uuid = ? AND COALESCE(profile, '') = ? AND claimed = " + Database.UNCLAIMED)) {
            ps.setString(1, player.toString());
            ps.setString(2, key.scope());
            ps.executeUpdate();
        }
        Medals medals = database.takeAll(c, player, profile);
        Database.forgetPurchases(c, player, profile);
        deleteStats(c, player, profile);
        if (!lost.isEmpty()) {
            logger.info("Unclaimed contest rewards of " + player + " went with their profile " + profile + ": " + lost
                    + ". /royalcontests rewards restore <id> gives one back.");
        }
        if (!medals.isNone()) {
            logger.info("The contest medals of " + player + " went with their profile " + profile + ": " + medals.gold()
                    + " gold, " + medals.silver() + " silver, " + medals.bronze() + " bronze.");
        }
    }

    private static void deleteStats(Connection c, UUID player, UUID profile) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(profile == null ? "DELETE FROM player_stats WHERE uuid = ?"
                : "DELETE FROM profile_stats WHERE uuid = ? AND profile = ?")) {
            ps.setString(1, player.toString());
            if (profile != null) {
                ps.setString(2, profile.toString());
            }
            ps.executeUpdate();
        }
    }

    private static UUID profile(ProfileKey key) {
        return Database.uuid(key.scope());
    }

    private static boolean any(Connection c, String sql, String... values) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) {
                ps.setString(i + 1, values[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }
}
