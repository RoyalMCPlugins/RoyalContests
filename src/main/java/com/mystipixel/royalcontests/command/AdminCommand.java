package com.mystipixel.royalcontests.command;

import com.mystipixel.royalcommon.profile.ProfileScope;
import com.mystipixel.royalcontests.RoyalContests;
import com.mystipixel.royalcontests.config.Durations;
import com.mystipixel.royalcontests.config.Lang;
import com.mystipixel.royalcontests.contest.Contest;
import com.mystipixel.royalcontests.contest.ContestEvent;
import com.mystipixel.royalcontests.contest.ContestService;
import com.mystipixel.royalcontests.contest.EventRegistry;
import com.mystipixel.royalcontests.contest.Participant;
import com.mystipixel.royalcontests.contest.Ranking;
import com.mystipixel.royalcontests.crop.CropType;
import com.mystipixel.royalcontests.crop.CropRegistry;
import com.mystipixel.royalcontests.storage.Database;
import com.mystipixel.royalcontests.medal.MedalService;
import com.mystipixel.royalcontests.medal.Medals;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * {@code /royalcontests} (also {@code /jacobscontest}, {@code /jc}): running contests by hand.
 *
 * <pre>
 *   start [event] [now]   start a contest; "now" skips the countdown
 *   stop                  end the running contest and pay it out
 *   cancel                drop the countdown or contest, no results
 *   status                what is running and who is winning
 *   calendar              the next scheduled contests
 *   reload                re-read every config file (a running contest is left alone)
 *   skip                  leave out the next scheduled contest
 *   disqualify <player>   take a player out of this contest; again to let them back in
 *   score <player> set|add <points> [crop]   correct an entry of this contest
 *   medals <player> [give|take <gold|silver|bronze> <amount>]
 *   rewards list <player> the last rewards earned under that name
 *   rewards reissue <id>  give a claimed one once more
 *   rewards stuck         rewards a crash cut off mid-claim
 *   rewards restore|paid <id>  settle one: claimable again, or marked as given
 *   old-data [player]     who has things from before RoyalSkyblock; move theirs to a profile
 *   skyblock-removed      RoyalSkyblock was removed for good
 *   hand-back <player> [profile]  after that, give a profile's things to its player
 * </pre>
 */
public final class AdminCommand implements TabExecutor {

    private static final List<String> MEDALS = List.of("gold", "silver", "bronze");

    private final Lang lang;
    private final ContestService contests;
    private final EventRegistry events;
    private final CropRegistry crops;
    private final Database database;
    private final MedalService medals;
    private final ProfileCommands profiles;
    private final Plugin plugin;
    private final Supplier<RoyalContests.Reloaded> reload;

    public AdminCommand(Lang lang, ContestService contests, EventRegistry events, CropRegistry crops,
                        Database database, MedalService medals, ProfileScope scope, Plugin plugin, Supplier<RoyalContests.Reloaded> reload) {
        this.lang = lang;
        this.medals = medals;
        this.plugin = plugin;
        this.database = database;
        this.contests = contests;
        this.events = events;
        this.crops = crops;
        this.reload = reload;
        this.profiles = new ProfileCommands(scope, database, lang, plugin.getLogger(), this::onMain);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String verb = args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT);
        switch (verb) {
            case "start" -> start(sender, args);
            case "stop" -> answer(sender, contests.stop(), done ->
                    lang.send(sender, done ? "admin-stopped" : "admin-nothing-running"));
            case "cancel" -> answer(sender, contests.cancel(), done ->
                    lang.send(sender, done ? "admin-cancelled" : "admin-nothing-running"));
            case "status" -> status(sender);
            case "calendar" -> calendar(sender);
            case "rewards" -> rewards(sender, args);
            case "skip" -> skip(sender);
            case "disqualify" -> disqualify(sender, args);
            case "score" -> score(sender, args);
            case "medals" -> medals(sender, args);
            case "old-data", "skyblock-removed", "hand-back" -> profiles.run(sender, args);
            case "reload" -> {
                RoyalContests.Reloaded done = reload.get();
                if (done.broken().isEmpty()) {
                    lang.send(sender, "admin-reloaded");
                } else {
                    lang.send(sender, "admin-reload-failed", "%files%", String.join("; ", done.broken()));
                }
                for (String problem : done.problems()) {
                    lang.sendPlain(sender, "admin-config-problem", "%problem%", problem);
                }
            }
            default -> lang.sendPlain(sender, "admin-help");
        }
        return true;
    }

    // at once, or when the database that several servers share has answered
    private <T> void answer(CommandSender sender, CompletableFuture<T> result, Consumer<T> then) {
        result.whenComplete((value, error) -> {
            if (error != null) {
                lang.send(sender, "admin-rewards-error");
            } else {
                then.accept(value);
            }
        });
    }

    private void start(CommandSender sender, String[] args) {
        ContestEvent event = null;
        boolean now = false;
        for (int i = 1; i < args.length; i++) {
            if (args[i].equalsIgnoreCase("now")) {
                now = true;
            } else {
                event = events.get(args[i]);
                if (event == null) {
                    lang.send(sender, "admin-unknown-event", "%event%", args[i]);
                    return;
                }
            }
        }
        answer(sender, contests.startNow(event, now), started -> {
            if (started == null) {
                lang.send(sender, "admin-already-running");
            } else {
                lang.send(sender, "admin-started", "%event%", started.displayName());
            }
        });
    }

    private void status(CommandSender sender) {
        Contest contest = contests.contest();
        if (contest == null) {
            ContestService.Planned next = contests.next(contests.now());
            if (next == null) {
                lang.send(sender, "admin-status-manual");
            } else {
                lang.send(sender, "admin-status-idle", "%event%", next.event().displayName(),
                        "%crops%", contests.cropNames(next.crops()),
                        "%time%", Durations.format(next.startAt() - contests.now()));
            }
            return;
        }
        lang.send(sender, "admin-status", "%event%", contest.event().displayName(),
                "%state%", contests.state().name().toLowerCase(Locale.ROOT),
                "%crops%", contests.cropNames(contest.crops()), "%time%", Durations.format(contests.timeLeft()),
                "%participants%", String.valueOf(contest.participantCount()));
        for (String cropId : contest.crops()) {
            CropType crop = crops.get(cropId);
            List<Participant> top = new ArrayList<>(contest.entries(cropId));
            top.sort(Comparator.comparingLong(Participant::score).reversed());
            for (int i = 0; i < Math.min(3, top.size()); i++) {
                Participant entry = top.get(i);
                Ranking.Placed<Participant> placed = contests.placing(entry);
                lang.sendPlain(sender, "admin-status-line", "%crop%", crop == null ? cropId : crop.displayName(),
                        "%position%", String.valueOf(i + 1), "%player%", entry.name(),
                        "%score%", String.valueOf(entry.score()),
                        "%bracket%", placed == null || placed.bracket() == null
                                ? lang.raw("bracket-none") : placed.bracket().displayName());
            }
        }
    }

    private void skip(CommandSender sender) {
        answer(sender, contests.skipNext(), skipped -> {
            if (skipped == null) {
                lang.send(sender, "admin-skip-none");
            } else {
                lang.send(sender, "admin-skipped", "%event%", skipped.event().displayName(),
                        "%time%", Durations.format(skipped.startAt() - contests.now()));
            }
        });
    }

    // someone in the contest, who may have left the server, or anyone online
    private UUID find(String name) {
        Contest contest = contests.contest();
        for (String crop : contest == null ? List.<String>of() : contest.crops()) {
            for (Participant entry : contest.entries(crop)) {
                if (entry.name().equalsIgnoreCase(name)) {
                    return entry.player();
                }
            }
        }
        Player online = Bukkit.getPlayerExact(name);
        return online != null ? online.getUniqueId() : contest == null ? null : contest.disqualified(name);
    }

    private void disqualify(CommandSender sender, String[] args) {
        if (args.length < 2) {
            lang.sendPlain(sender, "admin-help");
            return;
        }
        UUID player = find(args[1]);
        if (contests.contest() == null) {
            lang.send(sender, "admin-nothing-running");
        } else if (player == null) {
            lang.send(sender, "admin-unknown-player", "%player%", args[1]);
        } else {
            answer(sender, contests.toggleDisqualified(player, args[1]), out ->
                    lang.send(sender, out ? "admin-disqualified" : "admin-requalified", "%player%", args[1]));
        }
    }

    private void score(CommandSender sender, String[] args) {
        Long points = args.length < 4 ? null : number(args[3]);
        boolean add = args.length > 2 && args[2].equalsIgnoreCase("add");
        if (points == null || !add && !args[2].equalsIgnoreCase("set")) {
            lang.sendPlain(sender, "admin-help");
            return;
        }
        Contest contest = contests.contest();
        if (contest == null) {
            lang.send(sender, "admin-nothing-running");
            return;
        }
        UUID player = find(args[1]);
        Participant entry = player == null ? null
                : args.length > 4 ? contest.entry(player, args[4].toLowerCase(Locale.ROOT)) : contest.bestOf(player);
        if (entry == null) {
            lang.send(sender, "admin-no-entry", "%player%", args[1]);
            return;
        }
        entry.setScore(add ? entry.score() + points : points);
        contests.scoreEdited();
        lang.send(sender, "admin-score-changed", "%player%", entry.name(), "%score%", String.valueOf(entry.score()),
                "%crop%", contests.cropName(contest, entry.crop()));
    }

    private void medals(CommandSender sender, String[] args) {
        Player player = args.length < 2 ? null : Bukkit.getPlayerExact(args[1]);
        if (player == null) {
            lang.send(sender, "admin-unknown-player", "%player%", args.length < 2 ? "" : args[1]);
            return;
        }
        if (args.length == 2) {
            lang.send(sender, "admin-medals", "%player%", player.getName(),
                    "%medals%", medals.balance(player.getUniqueId()).describe(lang));
            return;
        }
        boolean give = args[2].equalsIgnoreCase("give");
        Long typed = args.length < 5 ? null : number(args[4]);
        String medal = args.length < 5 ? "" : args[3].toLowerCase(Locale.ROOT);
        if (typed == null || typed < 1 || typed > 1_000_000 || !MEDALS.contains(medal)
                || !give && !args[2].equalsIgnoreCase("take")) {
            lang.sendPlain(sender, "admin-help");
            return;
        }
        int amount = typed.intValue();
        Medals by = new Medals(medal.equals("gold") ? amount : 0, medal.equals("silver") ? amount : 0,
                medal.equals("bronze") ? amount : 0);
        (give ? medals.give(player.getUniqueId(), by) : medals.take(player.getUniqueId(), by)).thenAccept(done ->
                lang.send(sender, !done ? "admin-medals-failed" : give ? "admin-medals-given" : "admin-medals-taken",
                        "%player%", player.getName(), "%medals%", by.describe(lang)));
    }

    private static Long number(String raw) {
        try {
            return Long.valueOf(raw);
        } catch (NumberFormatException notNumber) {
            return null;
        }
    }

    private void listRewards(CommandSender sender, String name) {
        database.rewardsOf(name, 10).whenComplete((rewards, error) -> onMain(() -> {
            if (error != null) {
                lang.send(sender, "admin-rewards-error");
            } else if (rewards.isEmpty()) {
                lang.send(sender, "admin-rewards-none", "%player%", name);
            } else {
                for (Database.RewardLine r : rewards) {
                    lang.sendPlain(sender, "admin-rewards-line", "%id%", String.valueOf(r.id()), "%player%", r.playerName(),
                            "%bracket%", r.bracket(), "%event%", r.eventName(),
                            "%ago%", Durations.format(System.currentTimeMillis() - r.timestamp()),
                            "%state%", switch (r.state()) {
                                case Database.UNCLAIMED -> lang.raw("reward-state-waiting");
                                case Database.PAYING -> lang.raw("reward-state-stuck");
                                case Database.LOST -> lang.raw("reward-state-lost");
                                default -> lang.raw("reward-state-claimed");
                            });
                }
            }
        }));
    }

    private void reissue(CommandSender sender, int id) {
        database.reissue(id).whenComplete((fresh, error) -> onMain(() -> {
            if (error != null) {
                lang.send(sender, "admin-rewards-error");
            } else if (fresh < 0) {
                lang.send(sender, "admin-rewards-not-claimed", "%id%", String.valueOf(id));
            } else {
                lang.send(sender, "admin-rewards-reissued", "%id%", String.valueOf(id), "%new%", String.valueOf(fresh));
            }
        }));
    }

    private void rewards(CommandSender sender, String[] args) {
        String action = args.length < 2 ? "stuck" : args[1].toLowerCase(Locale.ROOT);
        if (action.equals("stuck")) {
            database.stuck().whenComplete((stuck, error) -> onMain(() -> {
                if (error != null) {
                    lang.send(sender, "admin-rewards-error");
                } else if (stuck.isEmpty()) {
                    lang.send(sender, "admin-rewards-none-stuck");
                } else {
                    for (Database.StuckReward r : stuck) {
                        lang.sendPlain(sender, "admin-rewards-stuck-line", "%id%", String.valueOf(r.id()),
                                "%player%", r.playerName(), "%bracket%", r.bracket(), "%event%", r.eventName());
                    }
                }
            }));
            return;
        }
        if (action.equals("list") && args.length > 2) {
            listRewards(sender, args[2]);
            return;
        }
        boolean restore = action.equals("restore");
        if ((!restore && !action.equals("paid") && !action.equals("reissue")) || args.length < 3) {
            lang.sendPlain(sender, "admin-help");
            return;
        }
        int id;
        try {
            id = Integer.parseInt(args[2]);
        } catch (NumberFormatException notNumber) {
            lang.sendPlain(sender, "admin-help");
            return;
        }
        if (action.equals("reissue")) {
            reissue(sender, id);
            return;
        }
        database.settleStuck(id, restore).whenComplete((done, error) -> onMain(() -> {
            if (error != null) {
                lang.send(sender, "admin-rewards-error");
            } else if (!Boolean.TRUE.equals(done)) {
                lang.send(sender, "admin-rewards-not-stuck", "%id%", String.valueOf(id));
            } else {
                lang.send(sender, restore ? "admin-rewards-restored" : "admin-rewards-paid", "%id%", String.valueOf(id));
            }
        }));
    }

    private void onMain(Runnable task) {
        if (plugin.isEnabled()) {
            Bukkit.getScheduler().runTask(plugin, task);
        }
    }

    private void calendar(CommandSender sender) {
        List<ContestService.Planned> upcoming = contests.upcoming(5);
        if (upcoming.isEmpty()) {
            lang.send(sender, "admin-status-manual");
            return;
        }
        long now = contests.now();
        for (ContestService.Planned planned : upcoming) {
            lang.sendPlain(sender, "calendar-line", "%event%", planned.event().displayName(),
                    "%crops%", contests.cropNames(planned.crops()), "%in%", Durations.format(planned.startAt() - now));
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String label, String[] args) {
        List<String> options = new ArrayList<>();
        if (args.length <= 1) {
            options.addAll(List.of("start", "stop", "cancel", "status", "calendar", "reload", "rewards", "skip", "disqualify", "score",
                    "medals"));
            options.addAll(ProfileCommands.NAMES);
        } else if (args[0].equalsIgnoreCase("rewards") && args.length == 2) {
            options.addAll(List.of("list", "stuck", "restore", "paid", "reissue"));
        } else if (args.length == 2 && List.of("disqualify", "score", "medals", "old-data", "hand-back").contains(args[0].toLowerCase(Locale.ROOT))
                || args.length == 3 && args[0].equalsIgnoreCase("rewards") && args[1].equalsIgnoreCase("list")) {
            Bukkit.getOnlinePlayers().forEach(player -> options.add(player.getName()));
        } else if (args[0].equalsIgnoreCase("score")) {
            Contest contest = contests.contest();
            if (args.length == 3) {
                options.addAll(List.of("set", "add"));
            } else if (args.length == 5 && contest != null) {
                options.addAll(contest.crops());
            }
        } else if (args[0].equalsIgnoreCase("medals")) {
            options.addAll(args.length == 3 ? List.of("give", "take") : args.length == 4 ? MEDALS : List.of());
        } else if (args[0].equalsIgnoreCase("start")) {
            for (ContestEvent event : events.all()) {
                options.add(event.id());
            }
            options.add("now");
        }
        String typed = args.length == 0 ? "" : args[args.length - 1].toLowerCase(Locale.ROOT);
        options.removeIf(option -> !option.toLowerCase(Locale.ROOT).startsWith(typed));
        return options;
    }
}
