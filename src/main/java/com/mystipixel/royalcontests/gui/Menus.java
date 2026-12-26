package com.mystipixel.royalcontests.gui;

import com.mystipixel.royalcontests.config.Durations;
import com.mystipixel.royalcontests.config.Lang;
import com.mystipixel.royalcontests.config.Settings;
import com.mystipixel.royalcontests.config.YamlFile;
import com.mystipixel.royalcontests.contest.Bracket;
import com.mystipixel.royalcontests.contest.BracketTable;
import com.mystipixel.royalcontests.contest.Contest;
import com.mystipixel.royalcontests.contest.ContestEvent;
import com.mystipixel.royalcontests.contest.ContestService;
import com.mystipixel.royalcontests.contest.EventRegistry;
import com.mystipixel.royalcontests.contest.Participant;
import com.mystipixel.royalcontests.contest.Ranking;
import com.mystipixel.royalcontests.crop.CropRegistry;
import com.mystipixel.royalcontests.crop.CropType;
import com.mystipixel.royalcontests.hook.SkyblockProfiles;
import com.mystipixel.royalcontests.medal.MedalService;
import com.mystipixel.royalcontests.medal.Medals;
import com.mystipixel.royalcontests.medal.Shop;
import com.mystipixel.royalcontests.storage.Records.Leader;
import com.mystipixel.royalcontests.storage.Records.PendingReward;
import com.mystipixel.royalcontests.storage.Records.PlayerStats;
import com.mystipixel.royalcontests.storage.Records.Result;
import com.mystipixel.royalcontests.storage.RewardService;
import com.mystipixel.royalcontests.storage.StatsCache;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiConsumer;

/**
 * The player menus, all described in {@code menus.yml}: the contest hub, rewards to claim, personal
 * stats, the calendar and the leaderboards.
 */
public final class Menus {

    private final Plugin plugin;
    private final YamlFile file;
    private final Settings settings;
    private final Lang lang;
    private final ContestService contests;
    private final CropRegistry crops;
    private final EventRegistry events;
    private final BracketTable brackets;
    private final RewardService rewards;
    private final StatsCache cache;
    private final SkyblockProfiles profiles;
    private final MedalService medals;
    private final Shop shop;

    public Menus(Plugin plugin, Settings settings, Lang lang, ContestService contests, CropRegistry crops,
                 BracketTable brackets, RewardService rewards, StatsCache cache, SkyblockProfiles profiles,
                 MedalService medals, Shop shop, EventRegistry events) {
        this.events = events;
        this.medals = medals;
        this.shop = shop;
        this.profiles = profiles;
        this.plugin = plugin;
        this.file = YamlFile.text(plugin, "menus.yml");
        this.settings = settings;
        this.lang = lang;
        this.contests = contests;
        this.crops = crops;
        this.brackets = brackets;
        this.rewards = rewards;
        this.cache = cache;
    }

    public void reload() {
        file.reload();
    }

    public YamlFile file() {
        return file;
    }

    private ConfigurationSection section(String path) {
        ConfigurationSection section = file.yaml().getConfigurationSection(path);
        return section != null ? section : file.yaml().getConfigurationSection("missing-item");
    }

    private Menu menu(String path, int fallbackRows) {
        return new Menu(file.yaml().getInt(path + ".rows", fallbackRows),
                file.yaml().getString(path + ".title"));
    }

    private void finish(Menu menu, Player player) {
        menu.fill(Items.filler(file.yaml().getString("filler", "black_stained_glass_pane")));
        menu.open(player);
    }

    private int slot(String path, int fallback) {
        return file.yaml().getInt(path + ".slot", fallback);
    }

    private String when(long millis) {
        return when("time-format", millis);
    }

    private String when(String format, long millis) {
        String pattern = file.yaml().getString(format, "HH:mm");
        ZoneId zone = settings.displayZone();
        try {
            return DateTimeFormatter.ofPattern(pattern).withZone(zone).format(Instant.ofEpochMilli(millis));
        } catch (IllegalArgumentException badPattern) {
            return DateTimeFormatter.ofPattern("HH:mm").withZone(zone).format(Instant.ofEpochMilli(millis));
        }
    }

    public void openMain(Player player) {
        Menu menu = menu("main", 4);
        String base = "main.items.";
        menu.set(file.yaml().getInt("main.contest-slot", 11), contestItem(player),
                contests.state() == ContestService.State.RUNNING ? this::openLive : null);
        menu.set(slot(base + "calendar", 13), Items.build(section(base + "calendar"), Material.CLOCK),
                this::openCalendar);
        menu.set(slot(base + "claim", 15), Items.build(section(base + "claim"), Material.CHEST,
                "%unclaimed%", String.valueOf(cache.unclaimed(player.getUniqueId()))), this::openClaim);
        menu.set(slot(base + "stats", 21), Items.build(section(base + "stats"), Material.BOOK), this::openStats);
        menu.set(slot(base + "leaderboards", 23), Items.build(section(base + "leaderboards"), Material.GOLD_INGOT),
                this::openLeaderboards);
        if (shop.isOpen()) {
            menu.set(slot(base + "shop", 22), Items.build(section(base + "shop"), Material.EMERALD,
                    "%medals%", medals.balance(player.getUniqueId()).describe(lang)), this::openShop);
        }
        menu.set(slot(base + "close", 31), Items.build(section(base + "close"), Material.BARRIER),
                Player::closeInventory);
        // Optional, only when configured: leave for another plugin's menu, e.g. a server menu hub.
        String back = file.yaml().getString(base + "back.command", "");
        if (!back.isBlank()) {
            menu.set(slot(base + "back", 27), Items.build(section(base + "back"), Material.ARROW),
                    p -> runCommand(p, back));
        }
        finish(menu, player);
    }

    // run next tick, so the command can safely open another menu
    private void runCommand(Player player, String command) {
        player.closeInventory();
        Bukkit.getScheduler().runTask(plugin, () -> player.performCommand(command));
    }

    private org.bukkit.inventory.ItemStack contestItem(Player player) {
        String base = "main.items.";
        Contest contest = contests.contest();
        String time = Durations.format(contests.timeLeft());
        if (contests.state() == ContestService.State.RUNNING && contest != null) {
            Participant entry = contest.bestOf(player.getUniqueId());
            Ranking.Placed<Participant> placed = entry == null ? null : contests.placing(entry);
            CropType crop = entry == null ? null : crops.get(entry.crop());
            return Items.build(section(base + "contest-running"), Material.WHEAT,
                    "%event%", contest.event().displayName(), "%crops%", contests.cropNames(contest.crops()),
                    "%time%", time,
                    "%your-crop%", crop == null ? lang.raw("none") : crop.displayName(),
                    "%your-score%", entry == null ? "0" : String.valueOf(entry.score()),
                    "%your-position%", placed == null ? "-" : String.valueOf(placed.position()),
                    "%your-bracket%", placed == null || placed.bracket() == null
                            ? lang.raw("bracket-none") : placed.bracket().displayName());
        }
        if (contests.state() == ContestService.State.COUNTDOWN && contest != null) {
            return Items.build(section(base + "contest-countdown"), Material.CLOCK,
                    "%event%", contest.event().displayName(), "%crops%", contests.cropNames(contest.crops()),
                    "%time%", time);
        }
        ContestService.Planned next = contests.next(contests.now());
        if (next == null) {
            return Items.build(section(base + "contest-manual"), Material.HAY_BLOCK);
        }
        return Items.build(section(base + "contest-idle"), Material.HAY_BLOCK,
                "%event%", next.event().displayName(), "%crops%", contests.cropNames(next.crops()),
                "%time%", Durations.format(next.startAt() - contests.now()),
                "%at%", when(next.startAt()));
    }

    // tells the player when their profile can't be used now
    private boolean closedNow(Player player) {
        String notNow = profiles.notNow(player.getUniqueId());
        if (notNow != null) {
            lang.send(player, notNow);
        }
        return notNow != null;
    }

    public void openClaim(Player player) {
        if (closedNow(player)) {
            return;
        }
        loadClaim(player, (list, names) -> showClaim(player, list, names));
    }

    // the waiting rewards, those the player can claim now first, and the names of their profiles
    private void loadClaim(Player player, BiConsumer<List<PendingReward>, Map<UUID, String>> then) {
        UUID id = player.getUniqueId();
        rewards.database().pending(id).thenAcceptBoth(profiles.names(id), (list, names) -> {
            if (plugin.isEnabled()) {
                Bukkit.getScheduler().runTask(plugin, () -> {
                    List<PendingReward> sorted = new ArrayList<>(list);
                    if (!profiles.used()) {
                        // from when there was RoyalSkyblock: there is no profile to switch to
                        sorted.removeIf(reward -> !rewards.canClaimNow(player, reward));
                    }
                    sorted.sort(Comparator.comparing(reward -> !rewards.canClaimNow(player, reward)));
                    then.accept(sorted, names);
                });
            }
        });
    }

    // after a claim: show what is left, unless the player closed the menu or a reward opened another one
    private void refreshClaim(Player player, Menu claimed) {
        if (!claimed.isOpenFor(player)) {
            return;
        }
        loadClaim(player, (list, names) -> {
            if (claimed.isOpenFor(player)) {
                showClaim(player, list, names);
            }
        });
    }

    private void showClaim(Player player, List<PendingReward> list, Map<UUID, String> names) {
        if (!player.isOnline()) {
            return;
        }
        Menu menu = menu("claim", 6);
        int capacity = menu.size() - 9;
        int claimable = 0;
        for (PendingReward reward : list) {
            claimable += rewards.canClaimNow(player, reward) ? 1 : 0;
        }
        for (int i = 0; i < Math.min(capacity, list.size()); i++) {
            PendingReward reward = list.get(i);
            boolean here = i < claimable;
            CropType crop = crops.get(reward.crop());
            boolean bought = reward.bracket().equals(RewardService.SHOP);
            Medals won = RewardService.medals(reward);
            String entry = !here ? "claim.entry-other-profile" : bought ? "claim.entry-purchase" : "claim.entry";
            Material icon = bought ? Material.CHEST : crop == null ? Material.WHEAT : crop.icon();
            menu.set(i, Items.build(section(entry), icon, Material.WHEAT, "%medals%", won.isNone() ? "" : won.describe(lang),
                    "%bracket%", reward.bracketDisplay(), "%event%", reward.eventName(),
                    "%crop%", bought ? reward.eventName() : crop == null ? reward.crop() : crop.displayName(),
                    "%score%", String.valueOf(reward.score()), "%position%", String.valueOf(reward.position()),
                    "%participants%", String.valueOf(reward.total()), "%date%", when(reward.timestamp()),
                    "%profile%", names.getOrDefault(reward.profile(), lang.raw("other-profile"))), !here ? null :
                    who -> rewards.claim(who, reward, ok -> refreshClaim(who, menu)));
        }
        if (list.isEmpty()) {
            menu.set(slot("claim.empty", 22), Items.build(section("claim.empty"), Material.GRAY_DYE), null);
        } else if (claimable > 0) {
            menu.set(slot("claim.claim-all", menu.size() - 2), Items.build(section("claim.claim-all"),
                    Material.EMERALD_BLOCK, "%count%", String.valueOf(claimable)),
                    who -> rewards.claimAll(who, count -> {
                        lang.send(who, "claimed-all", "%count%", String.valueOf(count));
                        refreshClaim(who, menu);
                    }));
        }
        menu.set(slot("claim.back", menu.size() - 5), Items.build(section("claim.back"), Material.ARROW), this::openMain);
        finish(menu, player);
    }

    public void openShop(Player player) {
        if (!shop.isOpen()) {
            lang.send(player, "shop-closed");
            return;
        }
        if (closedNow(player)) {
            return;
        }
        UUID id = player.getUniqueId();
        rewards.database().purchases(id, profiles.active(id)).thenAccept(bought -> {
            if (plugin.isEnabled()) {
                Bukkit.getScheduler().runTask(plugin, () -> showShop(player, bought));
            }
        });
    }

    private void showShop(Player player, Map<String, Integer> bought) {
        if (!player.isOnline()) {
            return;
        }
        Menu menu = menu("shop", 4);
        int slot = 0;
        for (Shop.Item item : shop.items()) {
            if (slot >= menu.size() - 9) {
                break;
            }
            menu.set(slot++, Items.build(item.section(), Material.EMERALD, "%price%", item.price().describe(lang),
                    "%bought%", String.valueOf(bought.getOrDefault(item.id(), 0)),
                    "%limit%", item.limit() == 0 ? lang.raw("shop-no-limit") : String.valueOf(item.limit())),
                    who -> medals.buy(who, item, () -> {
                        if (menu.isOpenFor(who)) {
                            openShop(who);
                        }
                    }));
        }
        menu.set(slot("shop.balance", menu.size() - 9), Items.build(section("shop.balance"), Material.GOLD_NUGGET,
                "%medals%", medals.balance(player.getUniqueId()).describe(lang)), null);
        menu.set(slot("shop.back", menu.size() - 5), Items.build(section("shop.back"), Material.ARROW), this::openMain);
        finish(menu, player);
    }

    public void openStats(Player player) {
        if (closedNow(player)) {
            return;
        }
        Menu menu = menu("stats", 4);
        int slot = 0;
        for (CropType crop : crops.all()) {
            if (slot >= menu.size() - 9) {
                break;
            }
            PlayerStats stats = cache.stats(player.getUniqueId(), crop.id());
            Bracket best = stats == null ? null : brackets.get(stats.bestBracket());
            menu.set(slot++, Items.build(section("stats.entry"), crop.icon(), Material.WHEAT,
                    "%crop%", crop.displayName(),
                    "%best%", stats == null ? "0" : String.valueOf(stats.personalBest()),
                    "%total%", stats == null ? "0" : String.valueOf(stats.totalHarvested()),
                    "%contests%", stats == null ? "0" : String.valueOf(stats.contests()),
                    "%bracket%", best == null ? lang.raw("bracket-none") : best.displayName()), this::openHistory);
        }
        menu.set(slot("stats.back", menu.size() - 5), Items.build(section("stats.back"), Material.ARROW), this::openMain);
        finish(menu, player);
    }

    /** The player's latest results on the profile they are on. */
    public void openHistory(Player player) {
        if (closedNow(player)) {
            return;
        }
        UUID id = player.getUniqueId();
        rewards.database().history(id, profiles.active(id), 45).thenAccept(results -> {
            if (plugin.isEnabled()) {
                Bukkit.getScheduler().runTask(plugin, () -> showHistory(player, results));
            }
        });
    }

    private void showHistory(Player player, List<Result> results) {
        if (!player.isOnline()) {
            return;
        }
        Menu menu = menu("history", 6);
        for (int i = 0; i < Math.min(menu.size() - 9, results.size()); i++) {
            Result result = results.get(i);
            CropType crop = crops.get(result.crop());
            ContestEvent event = events.get(result.event());
            Bracket bracket = brackets.get(result.bracket());
            menu.set(i, Items.build(section("history.entry"), crop == null ? Material.WHEAT : crop.icon(), Material.WHEAT,
                    "%event%", event == null ? result.event() : event.displayName(),
                    "%crop%", crop == null ? result.crop() : crop.displayName(),
                    "%score%", String.valueOf(result.score()),
                    "%position%", result.position() == 0 ? "-" : String.valueOf(result.position()),
                    "%participants%", String.valueOf(result.total()),
                    "%bracket%", bracket != null ? bracket.displayName()
                            : result.bracket() != null ? result.bracket() : lang.raw("bracket-none"),
                    "%date%", when("history.date-format", result.finishedAt())), null);
        }
        if (results.isEmpty()) {
            menu.set(slot("history.empty", 22), Items.build(section("history.empty"), Material.GRAY_DYE), null);
        }
        menu.set(slot("history.back", menu.size() - 5), Items.build(section("history.back"), Material.ARROW), this::openStats);
        finish(menu, player);
    }

    /** The running contest's ranking, crop by crop. */
    public void openLive(Player player) {
        Contest contest = contests.contest();
        if (contest == null || contests.state() != ContestService.State.RUNNING) {
            lang.send(player, "live-none");
            return;
        }
        Menu menu = menu("live", 3);
        String lineFormat = file.yaml().getString("live.line");
        int shown = file.yaml().getInt("live.lines", 10);
        int slot = 0;
        for (String cropId : contest.crops()) {
            if (slot >= menu.size() - 9) {
                break;
            }
            CropType crop = crops.get(cropId);
            List<String> lines = new ArrayList<>();
            for (Ranking.Placed<Participant> p : contests.standings(cropId)) {
                if (lines.size() >= shown) {
                    break;
                }
                lines.add(com.mystipixel.royalcontests.config.Text.fill(lineFormat, "%position%",
                        String.valueOf(p.position()), "%player%", p.entry().name(), "%score%", String.valueOf(p.score()),
                        "%bracket%", p.bracket() == null ? lang.raw("bracket-none") : p.bracket().displayName()));
            }
            menu.set(slot++, Items.build(section("live.entry"), crop == null ? Material.WHEAT : crop.icon(), Material.WHEAT,
                    "%crop%", contests.cropName(contest, cropId),
                    "%participants%", String.valueOf(contests.rankedPlayers(cropId)),
                    "%time%", Durations.format(contests.timeLeft()),
                    "%top%", lines.isEmpty() ? lang.raw("leaderboard-empty") : String.join("\n", lines)), this::openLive);
        }
        menu.set(slot("live.back", menu.size() - 5), Items.build(section("live.back"), Material.ARROW), this::openMain);
        finish(menu, player);
    }

    public void openCalendar(Player player) {
        Menu menu = menu("calendar", 3);
        List<ContestService.Planned> upcoming = contests.upcoming(settings.calendarSize());
        long now = contests.now();
        int slot = 0;
        for (ContestService.Planned planned : upcoming) {
            if (slot >= menu.size() - 9) {
                break;
            }
            CropType first = crops.get(planned.crops().get(0));
            menu.set(slot++, Items.build(section("calendar.entry"), first == null ? Material.CLOCK : first.icon(),
                    Material.CLOCK, "%event%", planned.event().displayName(),
                    "%crops%", contests.cropNames(planned.crops()),
                    "%in%", Durations.format(planned.startAt() - now), "%at%", when(planned.startAt()),
                    "%duration%", Durations.format(planned.event().durationMillis())), null);
        }
        if (upcoming.isEmpty()) {
            menu.set(slot("calendar.empty", 13), Items.build(section("calendar.empty"), Material.GRAY_DYE), null);
        }
        menu.set(slot("calendar.back", menu.size() - 5), Items.build(section("calendar.back"), Material.ARROW), this::openMain);
        finish(menu, player);
    }

    public void openLeaderboards(Player player) {
        Menu menu = menu("leaderboards", 4);
        String lineFormat = file.yaml().getString("leaderboards.line");
        int shown = file.yaml().getInt("leaderboards.lines", 5);
        int slot = 0;
        for (CropType crop : crops.all()) {
            if (slot >= menu.size() - 9) {
                break;
            }
            List<Leader> leaders = cache.leaders(crop.id());
            StringBuilder lines = new StringBuilder();
            for (int i = 0; i < Math.min(shown, leaders.size()); i++) {
                if (i > 0) {
                    lines.append('\n');
                }
                Leader leader = leaders.get(i);
                lines.append(com.mystipixel.royalcontests.config.Text.fill(lineFormat, "%position%",
                        String.valueOf(i + 1), "%player%", leader.name(), "%score%", String.valueOf(leader.score())));
            }
            menu.set(slot++, Items.build(section("leaderboards.entry"), crop.icon(), Material.WHEAT,
                    "%crop%", crop.displayName(),
                    "%top%", lines.isEmpty() ? lang.raw("leaderboard-empty") : lines.toString()), null);
        }
        menu.set(slot("leaderboards.back", menu.size() - 5), Items.build(section("leaderboards.back"), Material.ARROW),
                this::openMain);
        finish(menu, player);
    }
}
