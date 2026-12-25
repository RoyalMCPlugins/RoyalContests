package com.mystipixel.royalcontests.storage;

import com.mystipixel.royalcontests.config.Lang;
import com.mystipixel.royalcontests.config.Settings;
import com.mystipixel.royalcontests.config.Text;
import com.mystipixel.royalcontests.contest.Bracket;
import com.mystipixel.royalcontests.contest.BracketTable;
import com.mystipixel.royalcontests.storage.Records.PendingReward;
import com.mystipixel.royalcontests.storage.Records.Result;
import com.mystipixel.royalcontests.medal.Medals;
import com.mystipixel.royalcontests.medal.Shop;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

import com.mystipixel.royalcommon.hooks.SkyblockSave;
import com.mystipixel.royalcontests.hook.RewardCoins;
import com.mystipixel.royalcontests.hook.SkyblockProfiles;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Results, stats and rewards for a finished contest.
 *
 * <p>A reward is saved with its placeholders already filled in, all but the player's name, so editing
 * {@code brackets.yml} later never changes a reward someone has already earned.
 */
public final class RewardService {

    private static final String MESSAGE_PREFIX = "[message] ";
    /** The bracket id of a medal shop purchase; in capitals, which bracket ids never are. */
    public static final String SHOP = "SHOP";

    private final Plugin plugin;
    private final Database database;
    private final Settings settings;
    private final Lang lang;
    private final BracketTable brackets;
    private final StatsCache cache;
    // rewards being claimed right now, so a double-click doesn't reach the database twice
    private final Set<Integer> claiming = new HashSet<>();
    // claims sent to the database whose commands have not run yet; put back if the server stops first
    private final Map<Integer, UUID> inFlight = new HashMap<>();
    // of those, the ones the database gave to this server; written on the database worker
    private final Set<Integer> taken = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final UnsavedResults unsaved;
    private final Set<String> keptUnsaved = new HashSet<>();
    private final SkyblockSave skyblock;
    private final SkyblockProfiles profiles;
    private final RewardCoins coins;

    public RewardService(Plugin plugin, Database database, Settings settings, Lang lang,
                         BracketTable brackets, StatsCache cache, SkyblockProfiles profiles,
                         RewardCoins coins) {
        this.profiles = profiles;
        this.coins = coins;
        this.plugin = plugin;
        this.database = database;
        this.settings = settings;
        this.lang = lang;
        this.brackets = brackets;
        this.cache = cache;
        this.unsaved = new UnsavedResults(plugin.getDataFolder(), plugin.getLogger());
        this.skyblock = new SkyblockSave(plugin.getLogger());
    }

    /** One placing of a finished contest; {@code bracket} is null below the brackets, {@code profile} without
     *  RoyalSkyblock. */
    public record Placing(Result result, String eventName, Bracket bracket, String cropName, UUID profile) {
    }

    /**
     * Record a finished contest: each result row, the players' stats, and a reward for everyone who
     * reached a bracket, in one database task.
     *
     * @param ladder       the brackets the contest ran with, best first
     * @param running      the saved state of the contest, cleared once its results are safe
     * @param shuttingDown true when the contest is ending because the server is stopping; rewards are
     *                     then always left to claim, never auto-claimed into a player who is leaving
     */
    public void record(List<Placing> placings, List<Bracket> ladder, RunningContest running, boolean shuttingDown) {
        if (placings.isEmpty()) {
            running.clear();
            return;
        }
        List<Database.Placing> rows = rows(placings);
        // a copy on disk first, dropped once the database has the results: a crash or an outage in between
        // loses nothing. Only then is the running contest forgotten.
        if (shuttingDown) {
            save(placings, rows, ladder, running, unsaved.write(rows), true);
        } else {
            running.onFiles(() -> unsaved.write(rows))
                    .thenAccept(copy -> save(placings, rows, ladder, running, copy, false));
        }
    }

    /** Keep results the database refuses in {@code unsaved-results/}, for the next start. Null if that failed. */
    public File keep(List<Database.Placing> placings) {
        File file = unsaved.write(placings);
        if (file != null) {
            plugin.getLogger().severe("The database refused the results of a shared contest again and again. They are kept in "
                    + file.getPath() + " and will be saved when this server next starts; fix the database first.");
        }
        return file;
    }

    /** Placings as they are stored, each with its reward. Any thread. */
    public List<Database.Placing> rows(List<Placing> placings) {
        List<Database.Placing> rows = new ArrayList<>(placings.size());
        for (Placing placing : placings) {
            rows.add(new Database.Placing(placing.result(), reward(placing)));
        }
        return rows;
    }

    /** The results of a shared contest are stored, by whichever server: tell the players who are on this one. */
    public void announceShared(List<Placing> placings, List<Database.Recorded> recorded) {
        for (int i = 0; i < placings.size(); i++) {
            Placing placing = placings.get(i);
            Database.Recorded stored = recorded.get(i);
            UUID player = placing.result().player();
            if (Bukkit.getPlayer(player) == null) {
                continue;
            }
            if (stored.rewardId() <= 0 || !settings.autoClaim()) {
                announce(placing, reward(placing), stored, true);
                continue;
            }
            // the reward as it was stored, since it is given now
            database.pending(player).thenAccept(waiting -> onMain(() -> announce(placing, waiting.stream()
                    .filter(reward -> reward.id() == stored.rewardId()).findFirst().orElse(null), stored, false)));
        }
    }

    private void save(List<Placing> placings, List<Database.Placing> rows, List<Bracket> ladder,
                      RunningContest running, File copy, boolean shuttingDown) {
        if (copy != null) {
            running.clear();
        }
        // the server won't wait for retries while it stops
        database.record(rows, id -> BracketTable.rank(ladder, id), false, !shuttingDown).whenComplete((recorded, error) -> {
            if (error != null) {
                keepUnsaved(rows, copy);
                return;
            }
            if (copy == null) {
                running.clear();
            } else if (!copy.delete()) {
                plugin.getLogger().warning("Could not delete " + copy.getPath() + ", whose results are saved;"
                        + " delete it by hand.");
            }
            onMain(() -> {
                for (int i = 0; i < rows.size(); i++) {
                    announce(placings.get(i), rows.get(i).reward(), recorded.get(i), shuttingDown);
                }
            });
        });
    }

    // every try failed: the placings wait in their file for the next start; tell the players
    private void keepUnsaved(List<Database.Placing> rows, File file) {
        String contestId = rows.get(0).result().contestId();
        if (file != null) {
            plugin.getLogger().severe("Contest " + contestId + " could not be saved to the database. Its "
                    + rows.size() + " results and rewards are kept in " + file.getPath()
                    + " and will be saved at the next start; fix the database and restart.");
        } else {
            plugin.getLogger().severe("Contest " + contestId + " could not be saved to the database or to a file. "
                    + "Results: " + describe(rows));
        }
        onMain(() -> {
            Set<UUID> told = new HashSet<>();
            for (Database.Placing row : rows) {
                Player player = Bukkit.getPlayer(row.result().player());
                if (player != null && told.add(player.getUniqueId())) {
                    lang.send(player, file != null ? "results-not-saved" : "results-not-saved-lost");
                }
            }
        });
    }

    /** Whether results still wait in {@code unsaved-results/}. */
    public boolean hasUnsaved() {
        return unsaved.any();
    }

    /** Whether this contest's results were waiting in {@code unsaved-results/} at startup. */
    public boolean keptUnsaved(String contestId) {
        return keptUnsaved.contains(contestId);
    }

    private static String describe(List<Database.Placing> rows) {
        List<String> parts = new ArrayList<>();
        for (Database.Placing row : rows) {
            Result r = row.result();
            parts.add(r.playerName() + " " + r.crop() + " #" + r.position() + " " + r.score()
                    + (r.bracket() == null ? "" : " " + r.bracket())
                    + (row.reward() == null ? "" : " " + row.reward().actions()));
        }
        return String.join("; ", parts);
    }

    /**
     * Save contests a database failure left in {@code unsaved-results/}. Call once at startup, after the
     * database opened; a file is deleted only once its contest is stored.
     */
    public void retryUnsaved() {
        for (UnsavedResults.Saved saved : unsaved.readAll()) {
            if (saved.placings().isEmpty()) {
                continue;
            }
            keptUnsaved.add(saved.placings().get(0).result().contestId());
            database.record(saved.placings(), brackets::rank, true, true).whenComplete((recorded, error) -> {
                if (error != null) {
                    plugin.getLogger().severe("Unsaved contest results in " + saved.file().getPath()
                            + " still could not be saved; they stay there until the next start.");
                    return;
                }
                if (!saved.file().delete()) {
                    plugin.getLogger().warning("Saved the contest results from " + saved.file().getPath()
                            + " but could not delete the file; delete it by hand so they aren't saved twice.");
                } else {
                    plugin.getLogger().info("Saved " + saved.placings().size() + " contest results kept in "
                            + saved.file().getName() + "; players can claim their rewards with /contests.");
                }
                onMain(() -> {
                    for (Database.Placing row : saved.placings()) {
                        cache.invalidate(row.result().player());
                    }
                });
            });
        }
    }

    /** Log rewards a crash cut off mid-claim, so staff can settle them with /royalcontests rewards. */
    public void reportStuck() {
        database.stuck().thenAccept(stuck -> {
            for (Database.StuckReward r : stuck) {
                plugin.getLogger().warning("Reward #" + r.id() + " of " + r.playerName() + " (" + r.bracket() + ", "
                        + Text.strip(r.eventName()) + ") was being claimed when the server stopped, so it may or may"
                        + " not have been given. Check, then run /royalcontests rewards restore " + r.id()
                        + " to let them claim it again, or /royalcontests rewards paid " + r.id() + ".");
            }
        });
    }

    /**
     * Put back claims whose commands never ran, before the database closes. Their answers from the
     * database are dropped once the plugin is disabled, and the queue runs these after them.
     */
    public void shutdown() {
        Map<Integer, UUID> open = new HashMap<>(inFlight);
        inFlight.clear();
        if (open.isEmpty()) {
            return;
        }
        // runs after the claims already queued have answered: put back only those this server took
        database.unclaimAll(open, taken::remove);
    }

    private PendingReward reward(Placing placing) {
        Result result = placing.result();
        Bracket bracket = placing.bracket();
        return bracket == null ? null : new PendingReward(-1, result.player(), result.playerName(),
                placing.eventName(), result.crop(), result.score(), result.score(), bracket.id(),
                bracket.displayName(), result.position(), result.total(),
                actions(bracket, result, placing.cropName()), System.currentTimeMillis(), placing.profile());
    }

    private void announce(Placing placing, PendingReward reward, Database.Recorded recorded, boolean toClaimLater) {
        Result result = placing.result();
        cache.invalidate(result.player());
        Player player = Bukkit.getPlayer(result.player());
        if (player == null) {
            return;
        }
        if (recorded.newBest()) {
            lang.send(player, "personal-best", "%crop%", placing.cropName(), "%score%", String.valueOf(result.score()));
        }
        if (reward == null || recorded.rewardId() <= 0) {
            return;
        }
        if (settings.autoClaim() && !toClaimLater && canClaimNow(player, reward) && hasRoom(player)) {
            claim(player, reward.withId(recorded.rewardId()), ignored -> { });
        } else {
            lang.send(player, "reward-waiting", "%bracket%", placing.bracket().displayName(),
                    "%crop%", placing.cropName());
        }
    }

    private static List<String> actions(Bracket bracket, Result result, String cropName) {
        // %player% and %uuid% stay as they are until the claim: the player may have a new name by then, and a
        // coop can claim what a member who left had earned
        String[] placeholders = {"%crop%", result.crop(), "%crop_name%", cropName, "%score%", String.valueOf(result.score()),
                "%position%", String.valueOf(result.position()), "%participants%", String.valueOf(result.total()),
                "%bracket%", bracket.id()};
        List<String> out = new ArrayList<>();
        for (String command : bracket.commands()) {
            // "||" separates actions in storage, so it cannot appear inside one.
            out.add(Text.fill(command, placeholders).replace("||", "|"));
        }
        for (String message : bracket.messages()) {
            out.add(MESSAGE_PREFIX + Text.fill(message, placeholders).replace("||", "|"));
        }
        if (!bracket.medals().isNone()) {
            out.add(bracket.medals().action());
        }
        return out;
    }

    /** The medals a reward holds. */
    public static Medals medals(PendingReward reward) {
        return Medals.in(reward.actions());
    }

    /** What a medal shop purchase is stored as: a reward like any other, claimed straight away. */
    public PendingReward purchase(Player player, Shop.Item item, UUID profile) {
        List<String> actions = new ArrayList<>();
        for (String command : item.commands()) {
            actions.add(command.replace("||", "|"));
        }
        for (String message : item.messages()) {
            actions.add(MESSAGE_PREFIX + message.replace("||", "|"));
        }
        return new PendingReward(-1, player.getUniqueId(), player.getName(), lang.raw("shop-source"), "", 0, 0,
                SHOP, item.name(), 0, 0, actions, System.currentTimeMillis(), profile);
    }

    /** Whether the player is on the profile the reward was earned on (always, without RoyalSkyblock). */
    public boolean canClaimNow(Player player, PendingReward reward) {
        return profiles.canReceive(player.getUniqueId(), reward.profile());
    }

    /** Rewards follow what happens to the profile they were earned on. */
    public void moved(UUID player, UUID from, UUID toPlayer, UUID to) {
        database.moveRewards(player, from, toPlayer, to).thenAccept(count -> onMain(() -> {
            cache.invalidate(player);
            cache.invalidate(toPlayer);
        }));
    }

    /** The player is on a profile: whatever happened to it before, what they earn there is theirs again. */
    public void arrived(UUID player) {
        UUID profile = profiles.active(player);
        if (profile != null) {
            database.forgetMove(player, profile);
        }
    }

    public void lost(UUID player, UUID profile) {
        database.loseRewards(player, profile).thenAccept(ids -> {
            if (!ids.isEmpty()) {
                plugin.getLogger().info("Unclaimed contest rewards of " + player + " went with their profile " + profile
                        + ": " + ids + ". /royalcontests rewards restore <id> gives one back.");
            }
            onMain(() -> cache.invalidate(player));
        });
    }

    /**
     * Claim one reward. The database takes it atomically before its actions run, so a reward pays out
     * once however fast someone clicks. It is put back, so the player can claim it again, if they left
     * before the database answered, if the server stopped first, or if not one of its commands could run
     * (the plugin that provides them is missing). After paying, the player is saved at once.
     */
    public void claim(Player player, PendingReward reward, Consumer<Boolean> done) {
        claim(player, reward, true, done);
    }

    private void claim(Player player, PendingReward reward, boolean save, Consumer<Boolean> done) {
        int id = reward.id();
        if (!canClaimNow(player, reward)) {
            lang.send(player, "reward-other-profile", "%bracket%", reward.bracketDisplay(), "%event%", reward.eventName());
            done.accept(false);
            return;
        }
        if (!hasRoom(player)) {
            // claiming them all says so once, at the end
            if (save) {
                sayNoRoom(player);
            }
            done.accept(false);
            return;
        }
        if (!claiming.add(id)) {
            done.accept(false);
            return;
        }
        UUID owner = player.getUniqueId();
        inFlight.put(id, owner);
        database.claim(id, owner).whenComplete((won, error) -> {
            if (error == null && Boolean.TRUE.equals(won)) {
                taken.add(id);
            }
        }).whenComplete((won, error) -> onMain(() -> {
            inFlight.remove(id);
            taken.remove(id);
            boolean ok = error == null && Boolean.TRUE.equals(won);
            if (!ok) {
                claiming.remove(id);
                done.accept(false);
                return;
            }
            if (!player.isOnline()) {
                // a give command for someone who isn't here gives nothing and still "succeeds"
                putBack(owner, reward, null, done);
                return;
            }
            if (!canClaimNow(player, reward) || !hasRoom(player)) {
                // they switched profile, or filled their inventory, while the database answered
                putBack(owner, reward, null, done);
                return;
            }
            double before = coins.before(player);
            Outcome outcome = run(player, reward);
            coins.paid(player, before, SHOP.equals(reward.bracket()) ? "medal-shop" : "reward",
                    Text.strip(reward.bracketDisplay()), Text.strip(reward.eventName()));
            if (outcome.nothingGiven()) {
                putBack(owner, reward, player, done);
                return;
            }
            Medals medals = medals(reward);
            database.paid(id, owner, profiles.active(owner), medals).whenComplete((finished, finishError) -> {
                if (finishError != null || !Boolean.TRUE.equals(finished)) {
                    plugin.getLogger().warning("Reward #" + id + " of " + player.getName() + " was given, but could"
                            + " not be marked as claimed; it stays out of the claim menu. Once the database"
                            + " works, run /royalcontests rewards paid " + id + "."
                            + (medals.isNone() ? "" : " Its medals were not added."));
                }
            });
            claiming.remove(id);
            outcome.sendMessages(player);
            if (!medals.isNone()) {
                lang.send(player, "medals-earned", "%medals%", medals.describe(lang));
            }
            cache.invalidate(owner);
            settings.playSound(player, "claim");
            lang.send(player, "reward-claimed", "%bracket%", reward.bracketDisplay(),
                    "%event%", reward.eventName());
            if (outcome.failed() > 0) {
                // every command failed, though one at least existed and may have run before it threw
                lang.send(player, outcome.failed() == outcome.commands() ? "reward-failed-lost" : "reward-partly-failed", "%bracket%", reward.bracketDisplay(),
                        "%event%", reward.eventName());
            }
            if (save) {
                saveNow(player);
            }
            done.accept(true);
        }));
    }

    // undo a claim whose commands didn't run; tell the player only if they are here and tried to claim
    private void putBack(UUID owner, PendingReward reward, Player tell, Consumer<Boolean> done) {
        int id = reward.id();
        // keep it in `claiming` until the undo lands, so a second click can't slip in between
        database.unclaim(id, owner).whenComplete((undone, undoError) -> onMain(() -> {
            claiming.remove(id);
            cache.invalidate(owner);
            boolean putBack = undoError == null && Boolean.TRUE.equals(undone);
            if (!putBack) {
                plugin.getLogger().warning("Reward #" + id + " of " + reward.playerName() + " could not be put back"
                        + " after a claim that gave nothing; it stays out of the claim menu. Once the database"
                        + " works, run /royalcontests rewards restore " + id + ".");
            }
            if (tell != null) {
                lang.send(tell, putBack ? "reward-failed" : "reward-failed-lost",
                        "%bracket%", reward.bracketDisplay(), "%event%", reward.eventName());
            }
            done.accept(false);
        }));
        // without the player the outcome is known now; the menu that asked is gone with them
        if (tell == null) {
            plugin.getLogger().info("Reward #" + id + " of " + reward.playerName()
                    + " was not given because they left, switched profile or ran out of inventory space while claiming it; it is still waiting"
                    + " for them.");
        }
    }

    // rewards.free-slots: commands drop what doesn't fit, where anyone can take it
    private boolean hasRoom(Player player) {
        int free = 0;
        for (ItemStack item : player.getInventory().getStorageContents()) {
            free += item == null || item.isEmpty() ? 1 : 0;
        }
        return free >= settings.freeSlotsToClaim();
    }

    private void sayNoRoom(Player player) {
        lang.send(player, "reward-no-room", "%slots%", String.valueOf(settings.freeSlotsToClaim()));
    }

    /**
     * Write the player's data now, so a crash before the next autosave doesn't take back what a claim
     * gave. On RoyalSkyblock the inventory belongs to the profile store, which saves separately.
     */
    private void saveNow(Player player) {
        try {
            player.saveData();
        } catch (RuntimeException failed) {
            plugin.getLogger().log(java.util.logging.Level.WARNING, "Could not save " + player.getName()
                    + " after a reward claim", failed);
        }
        skyblock.saveNow(player.getUniqueId());
    }

    public void claimAll(Player player, Consumer<Integer> done) {
        database.pending(player.getUniqueId()).thenAccept(waiting -> onMain(() -> {
            List<PendingReward> rewards = waiting.stream().filter(reward -> canClaimNow(player, reward)).toList();
            if (rewards.isEmpty()) {
                done.accept(0);
                return;
            }
            int[] claimed = {0};
            int[] remaining = {rewards.size()};
            for (PendingReward reward : rewards) {
                claim(player, reward, false, ok -> {
                    if (ok) {
                        claimed[0]++;
                    }
                    if (--remaining[0] == 0) {
                        // one save for the lot
                        if (claimed[0] > 0 && player.isOnline()) {
                            saveNow(player);
                        }
                        if (claimed[0] < rewards.size() && player.isOnline() && !hasRoom(player)) {
                            sayNoRoom(player);
                        }
                        done.accept(claimed[0]);
                    }
                });
            }
        }));
    }

    /** What running a reward's actions did: commands that failed, and the messages still to send. */
    record Outcome(int commands, int failed, int unknown, List<String> messages) {

        /**
         * No command of the reward exists, so nothing ran and the player got nothing. A command that
         * exists but threw may have given something first, so it never counts here; nor does a reward
         * made of messages alone.
         */
        boolean nothingGiven() {
            return commands > 0 && unknown == commands;
        }

        void sendMessages(Player player) {
            for (String message : messages) {
                player.sendMessage(Text.color(message));
            }
        }
    }

    private Outcome run(Player player, PendingReward reward) {
        int commands = 0;
        int failed = 0;
        int unknown = 0;
        List<String> messages = new ArrayList<>();
        for (String action : reward.actions()) {
            String line = action.replace("%player%", player.getName())
                    .replace("%uuid%", player.getUniqueId().toString());
            if (line.startsWith(MESSAGE_PREFIX)) {
                messages.add(line.substring(MESSAGE_PREFIX.length()));
                continue;
            }
            if (line.isBlank() || Medals.isAction(line)) {
                continue;
            }
            commands++;
            String command = line.startsWith("/") ? line.substring(1) : line;
            String where = "Reward #" + reward.id() + " (" + reward.bracket() + ", "
                    + Text.strip(reward.eventName())
                    + ") for " + player.getName();
            try {
                // false only when no plugin provides the command
                if (!Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command)) {
                    failed++;
                    unknown++;
                    plugin.getLogger().warning(where + ": unknown command: " + command);
                }
            } catch (RuntimeException error) {
                failed++;
                plugin.getLogger().log(java.util.logging.Level.WARNING, where + ": command failed: " + command, error);
            }
        }
        return new Outcome(commands, failed, unknown, messages);
    }

    /**
     * Warn about bracket and shop commands no plugin provides, so a broken reward shows up in the log before
     * a player claims it. Run it after the server has finished loading, since some plugins register their
     * commands late.
     */
    public void checkCommands(Shop shop) {
        for (Bracket bracket : brackets.all()) {
            checkCommands("Bracket '" + bracket.id() + "'", bracket.commands(), "brackets.yml");
        }
        if (shop.isOpen()) {
            for (Shop.Item item : shop.items()) {
                checkCommands("Shop item '" + item.id() + "'", item.commands(), "shop.yml");
            }
        }
    }

    private void checkCommands(String what, List<String> commands, String file) {
        for (String root : missingRoots(commands, name -> Bukkit.getCommandMap().getCommand(name) != null)) {
            plugin.getLogger().warning(what + " runs /" + root + ", but no plugin provides that command; players"
                    + " who claim it would get nothing. Fix " + file + " and run /royalcontests reload.");
        }
    }

    /** The command names in {@code commands} that {@code known} doesn't recognise, each once, in order. */
    static List<String> missingRoots(List<String> commands, java.util.function.Predicate<String> known) {
        List<String> missing = new ArrayList<>();
        for (String command : commands) {
            String line = command.strip();
            if (line.startsWith("/")) {
                line = line.substring(1);
            }
            if (line.isEmpty()) {
                continue;
            }
            int space = line.indexOf(' ');
            String root = (space < 0 ? line : line.substring(0, space)).toLowerCase(java.util.Locale.ROOT);
            if (!known.test(root) && !missing.contains(root)) {
                missing.add(root);
            }
        }
        return missing;
    }

    public Database database() {
        return database;
    }

    private void onMain(Runnable task) {
        if (Bukkit.isPrimaryThread()) {
            task.run();
        } else if (plugin.isEnabled()) {
            Bukkit.getScheduler().runTask(plugin, task);
        }
    }

    /** Whether a reward belongs to this player, checked before claiming from a menu slot. */
    public static boolean owns(PendingReward reward, UUID player) {
        return reward.player().equals(player);
    }
}
