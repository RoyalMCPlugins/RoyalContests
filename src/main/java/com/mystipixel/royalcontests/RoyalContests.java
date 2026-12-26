package com.mystipixel.royalcontests;

import com.mystipixel.royalcommon.config.BadYamlException;
import com.mystipixel.royalcommon.util.Startup;
import com.mystipixel.royalcommon.profile.Skyblock;
import com.mystipixel.royalcontests.api.RoyalContestsApi;
import com.mystipixel.royalcontests.command.AdminCommand;
import com.mystipixel.royalcontests.command.PlayerCommand;
import com.mystipixel.royalcontests.config.Durations;
import com.mystipixel.royalcontests.config.Lang;
import com.mystipixel.royalcontests.config.Settings;
import com.mystipixel.royalcontests.config.YamlFile;
import com.mystipixel.royalcontests.contest.BracketTable;
import com.mystipixel.royalcontests.contest.ContestDisplay;
import com.mystipixel.royalcontests.contest.ContestEvent;
import com.mystipixel.royalcontests.contest.ContestService;
import com.mystipixel.royalcontests.contest.EventRegistry;
import com.mystipixel.royalcontests.contest.SharedContests;
import com.mystipixel.royalcontests.crop.CropRegistry;
import com.mystipixel.royalcontests.crop.PlacedBlocks;
import com.mystipixel.royalcontests.gui.Menu;
import com.mystipixel.royalcontests.gui.Menus;
import com.mystipixel.royalcontests.hook.ContestExpansion;
import com.mystipixel.royalcontests.hook.MayorPerks;
import com.mystipixel.royalcontests.hook.Papi;
import com.mystipixel.royalcontests.hook.RegenZones;
import com.mystipixel.royalcontests.hook.RewardCoins;
import com.mystipixel.royalcontests.hook.SkyblockProfiles;
import com.mystipixel.royalcontests.medal.MedalService;
import com.mystipixel.royalcontests.medal.Shop;
import com.mystipixel.royalcontests.scoring.HarvestListener;
import com.mystipixel.royalcontests.storage.Database;
import com.mystipixel.royalcontests.storage.RewardReminder;
import com.mystipixel.royalcontests.storage.RewardService;
import com.mystipixel.royalcontests.storage.RunningContest;
import com.mystipixel.royalcontests.storage.SharedStore;
import com.mystipixel.royalcontests.storage.StatsCache;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;

/**
 * RoyalContests: Jacob's-style farming contests for the Royal suite.
 *
 * <p>Replaces JacobsContest: its database tables are read as they are, and its {@code data.db} is
 * copied across on first start.
 */
public final class RoyalContests extends JavaPlugin {

    private Settings settings;
    private Lang lang;
    private CropRegistry crops;
    private EventRegistry events;
    private BracketTable brackets;
    private Shop shop;
    private Database database;
    private StatsCache cache;
    private ContestService contests;
    private HarvestListener harvests;
    private RegenZones regenZones;
    private Menus menus;
    private RewardService rewards;
    private MedalService medals;
    private RunningContest running;
    private SkyblockProfiles profiles;
    private String sharedFiles;

    @Override
    public void onEnable() {
        migrateFromJacobsContest();

        this.lang = new Lang(this);
        try {
            this.settings = new Settings(this);
            this.crops = new CropRegistry(this);
            this.events = new EventRegistry(this, settings, crops);
            this.brackets = new BracketTable(this);
            this.shop = new Shop(this);
        } catch (BadYamlException broken) {
            // the shipped files would mean another database, another schedule or other rewards
            Startup.fail(this, "Could not read the configuration", broken);
            return;
        }
        this.database = new Database(this);
        try {
            database.open(settings.storage());
        } catch (SQLException failed) {
            Startup.fail(this, "Could not open the database", failed);
            return;
        }

        this.profiles = new SkyblockProfiles();
        try {
            profiles.start(this, database, brackets::rank, new ProfileChanges());
        } catch (SQLException | IOException failed) {
            database.close();
            Startup.fail(this, "Could not get the players' RoyalSkyblock profiles ready", failed);
            return;
        }
        this.cache = new StatsCache(this, settings, crops, profiles);
        RewardCoins coins = new RewardCoins(this);
        if (coins.active()) {
            getLogger().info("EconGuard detected: coins paid by contest rewards are reported to it.");
        }
        this.rewards = new RewardService(this, database, settings, lang, brackets, cache, profiles, coins);
        this.medals = new MedalService(this, database, cache, profiles, rewards, lang);
        rewards.reportStuck();
        rewards.retryUnsaved();
        ContestDisplay display = new ContestDisplay(settings, lang);
        this.running = new RunningContest(getDataFolder(), getLogger());
        this.contests = new ContestService(this, settings, lang, crops, events, brackets, rewards,
                running, display, profiles, new MayorPerks(getLogger()));
        if (settings.shareContests() && database.isMysql()) {
            try {
                contests.share(new SharedContests(this, database, this::sharedFiles));
            } catch (SQLException failed) {
                Startup.fail(this, "Could not set up the shared contests in the database", failed);
                return;
            }
            getLogger().info("Contests are shared with every server on this database that has network.shared-contests on.");
        } else if (database.isMysql()) {
            SharedStore.leftOpen(database).thenAccept(open -> open.forEach(id -> getLogger().warning("Contest " + id
                    + " was still running when network.shared-contests was switched off, so nobody has been paid for it."
                    + " Switch it on again and restart to have it paid out.")));
        }
        PlacedBlocks placed = new PlacedBlocks(this, contests::tracksPlacement);
        this.regenZones = new RegenZones(getLogger());
        regenZones.hook(getServer().getPluginManager());
        if (regenZones.active()) {
            getLogger().info("Hooked RoyalRegen: harvests in its zones "
                    + (settings.countRegenZones() ? "count" : "don't count") + " (scoring.count-regen-zones).");
        }
        this.harvests = new HarvestListener(placed, contests, regenZones);
        this.menus = new Menus(this, settings, lang, contests, crops, brackets, rewards, cache, profiles,
                medals, shop, events);
        RoyalContestsApi.provide(contests, medals);

        PluginManager plugins = getServer().getPluginManager();
        if (profiles.scope().skyblock().state() == Skyblock.State.RUNNING) {
            getLogger().info("Hooked RoyalSkyblock: entries, rewards, medals and records belong to a player's profile.");
        }
        plugins.registerEvents(placed, this);
        plugins.registerEvents(harvests, this);
        harvests.listenForDrops(this, plugins);
        plugins.registerEvents(cache, this);
        plugins.registerEvents(contests, this);
        plugins.registerEvents(new RewardReminder(this, settings, lang, cache), this);
        plugins.registerEvents(new Menu.Clicks(), this);

        command("royalcontests", new AdminCommand(lang, contests, events, crops, rewards.database(), medals, profiles.scope(), this, this::reloadAll));
        command("contests", new PlayerCommand(lang, menus));

        if (Papi.available()) {
            new ContestExpansion(this, "royalcontests", lang, contests, crops, brackets, cache).register();
            new ContestExpansion(this, "jacobscontest", lang, contests, crops, brackets, cache).register();
        }

        cache.start(database);
        // a few seconds after startup, once late plugins have registered their commands
        getServer().getScheduler().runTaskLater(this, () -> rewards.checkCommands(shop), 100L);
        contests.start();
        // a minute after startup, once results kept from last time are saved, then daily
        getServer().getScheduler().runTaskTimer(this, this::pruneHistory, 1_200L, 1_728_000L);
        problems().forEach(getLogger()::warning);
        getServer().getScheduler().runTaskTimer(this, harvests::clearStale, 20L, 20L);
        getLogger().info("Ready: " + crops.all().size() + " crops, " + events.all().size() + " events, "
                + brackets.all().size() + " brackets; schedule " + settings.scheduleMode().name().toLowerCase()
                + ", scoring " + settings.scoring().name().toLowerCase() + ".");
    }

    private final class ProfileChanges implements SkyblockProfiles.Changes {

        @Override
        public CompletableFuture<?> arrived(UUID player, UUID profile) {
            contests.rebaseline(player);
            cache.invalidate(player);
            // whatever happened to it before, what they earn there is theirs again
            return profile == null ? CompletableFuture.completedFuture(null) : database.forgetMove(player, profile);
        }

        @Override
        public void moved(UUID player, UUID from, UUID toPlayer, UUID to) {
            if (player.equals(toPlayer)) {
                contests.moved(player, from, to);
            }
            cache.invalidate(player);
            cache.invalidate(toPlayer);
        }

        @Override
        public void lost(UUID player) {
            cache.invalidate(player);
        }

        @Override
        public void oldThingsWait(UUID player) {
            tell(player, "old-things-wait");
        }

        @Override
        public void oldThingsMoved(UUID player, boolean here) {
            cache.invalidate(player);
            if (!here) {
                tell(player, "old-things-moved");
            }
        }

        private void tell(UUID player, String key) {
            Player online = getServer().getPlayer(player);
            if (online != null) {
                lang.send(online, key);
            }
        }
    }

    // tells the servers that share contests whether they have the same files, without comparing them line by line
    private String sharedFiles() {
        if (sharedFiles == null) {
            sharedFiles = UUID.nameUUIDFromBytes(String.join("\n", settings.sharedKey(), crops.file().yaml().saveToString(),
                    events.file().yaml().saveToString(), brackets.file().yaml().saveToString(), shop.file().yaml().saveToString())
                    .getBytes(StandardCharsets.UTF_8)).toString();
        }
        return sharedFiles;
    }

    private void pruneHistory() {
        int days = settings.historyDays();
        // the stored results are how a file that is saved again is recognised
        if (days > 0 && !rewards.hasUnsaved()) {
            database.pruneHistory(System.currentTimeMillis() - days * 86_400_000L).thenAccept(count -> {
                if (count > 0) {
                    getLogger().info("Dropped " + count + " contest results older than " + days + " days (history.keep-days).");
                }
            });
        }
    }

    private void command(String name, TabExecutor executor) {
        PluginCommand command = getCommand(name);
        if (command != null) {
            command.setExecutor(executor);
            command.setTabCompleter(executor);
        }
    }

    /**
     * Re-read every file. A contest already counting down or running keeps the event, crops and times it
     * was announced with, and its rules and brackets; everything else picks up the new values straight away.
     *
     * @return what went wrong
     */
    public Reloaded reloadAll() {
        settings.reload();
        lang.reload();
        crops.reload();
        events.reload();
        brackets.reload();
        shop.reload();
        sharedFiles = null;
        menus.reload();
        cache.restartRefresh();
        regenZones.hook(getServer().getPluginManager());
        contests.reloaded();
        rewards.checkCommands(shop);
        List<String> broken = new ArrayList<>();
        for (YamlFile file : List.of(settings, lang, crops.file(), events.file(), brackets.file(), shop.file(), menus.file())) {
            if (file.problem() != null) {
                broken.add(file.problem());
            }
        }
        List<String> problems = problems();
        problems.forEach(getLogger()::warning);
        return new Reloaded(broken, problems);
    }

    /**
     * How a reload went.
     *
     * @param broken   files that could not be read, and why; each keeps its last good copy
     * @param problems settings that were read but don't do what they say
     */
    public record Reloaded(List<String> broken, List<String> problems) {
    }

    private List<String> problems() {
        List<String> out = settings.problems();
        if (settings.scheduleMode() == Settings.ScheduleMode.INTERVAL) {
            for (ContestEvent event : events.scheduled()) {
                if (event.durationMillis() > settings.intervalMillis()) {
                    out.add("events.yml: " + event.id() + " lasts " + Durations.format(event.durationMillis())
                            + ", longer than schedule.interval (" + Durations.format(settings.intervalMillis())
                            + "), so the contests due while it runs are skipped");
                }
            }
        }
        return out;
    }

    @Override
    public void onDisable() {
        RoyalContestsApi.provide(null, null);
        // claims first: their put-backs then sit ahead of the results write in the database queue
        if (rewards != null) {
            rewards.shutdown();
        }
        if (medals != null) {
            medals.shutdown();
        }
        if (contests != null) {
            contests.shutdown();
        }
        if (running != null) {
            running.close();
        }
        if (cache != null) {
            cache.stop();
        }
        if (profiles != null) {
            profiles.stop();
        }
        if (database != null) {
            database.close();
        }
    }

    // copy (never move) JacobsContest's data.db on first start; the table layout is shared
    private void migrateFromJacobsContest() {
        File old = new File(getDataFolder().getParentFile(), "JacobsContest/data.db");
        File ours = new File(getDataFolder(), "data.db");
        if (!old.isFile() || ours.exists()) {
            return;
        }
        try {
            Files.createDirectories(getDataFolder().toPath());
            Files.copy(old.toPath(), ours.toPath());
            getLogger().info("Copied JacobsContest's data.db; stats and unclaimed rewards carry over. "
                    + "Its config files use a different layout and were not copied; see the new ones.");
        } catch (IOException failed) {
            getLogger().log(Level.WARNING, "Could not copy JacobsContest's data.db", failed);
        }
    }
}
