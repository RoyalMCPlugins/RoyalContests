package com.mystipixel.royalcontests.contest;

import com.mystipixel.royalcontests.api.ContestEndEvent;
import com.mystipixel.royalcontests.api.ContestScoreEvent;
import com.mystipixel.royalcontests.api.ContestStartEvent;
import com.mystipixel.royalcontests.config.Durations;
import com.mystipixel.royalcontests.config.Lang;
import com.mystipixel.royalcontests.config.Settings;
import com.mystipixel.royalcontests.crop.CropRegistry;
import com.mystipixel.royalcontests.crop.CropType;
import com.mystipixel.royalcontests.hook.MayorPerks;
import com.mystipixel.royalcontests.hook.Papi;
import com.mystipixel.royalcontests.hook.SkyblockProfiles;
import com.mystipixel.royalcontests.storage.Records.Result;
import com.mystipixel.royalcontests.storage.RewardService;
import com.mystipixel.royalcontests.storage.RunningContest;
import com.mystipixel.royalcontests.storage.SharedStore;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Runs contests: when they start, what they count, who is winning, and what everyone gets.
 *
 * <p>One timer, once a second, drives every state change, so a reload has nothing to leak or stack.
 *
 * <ul>
 *   <li><b>interval</b>: every {@code schedule.interval} on the clock. A slot's event and crops are fixed
 *       by its number, so a restart changes nothing.</li>
 *   <li><b>break</b>: the next countdown starts {@code schedule.break} after the last contest ended.</li>
 *   <li><b>manual</b>: only {@code /royalcontests start}.</li>
 * </ul>
 *
 * <p>With {@link SharedContests} several servers run one contest: whichever comes first starts and ends it in
 * the shared database, and every server follows what stands there.
 *
 * <p>The sitting mayor of RoyalMayors can add contests in between: see {@link MayorPerks}.
 */
public final class ContestService implements Listener {

    public enum State { IDLE, COUNTDOWN, RUNNING }

    /** A contest that has been decided on but not begun. */
    public record Planned(ContestEvent event, List<String> crops, long startAt, long slot) {
    }

    private static final long NOTICE_COOLDOWN = 5_000L;
    // placeholder scoring: a gain counts if a break of theirs did this recently (readings are a second apart)
    private static final long HARVEST_WINDOW = 2_000L;
    // how often the running contest is saved, so a crash costs at most this much of it
    private static final long SAVE_EVERY = 30_000L;
    // shared: a contest heard of within this long of its start is announced like any other
    private static final long JUST_STARTED = 5_000L;
    // shared, placeholder scoring: gains read this soon after a player joins don't count
    private static final long ARRIVING = 5_000L;

    private record UnmetCheck(Settings.Requirement requirement, long at) {
    }

    private record Move(Contest contest, UUID player, UUID from, UUID to) {
    }

    private final Plugin plugin;
    private final Settings settings;
    private final Lang lang;
    private final CropRegistry crops;
    private final EventRegistry events;
    private final BracketTable brackets;
    private final RewardService rewards;
    private final ContestDisplay display;
    private final RunningContest running;
    private final SkyblockProfiles profiles;
    private final MayorPerks perks;
    private final File stateFile;

    private State state = State.IDLE;
    private Contest contest;
    private BukkitTask ticker;
    // start time of the last interval slot that ran, was cancelled or was skipped; a slot number alone
    // breaks when the interval changes
    private long lastSlotStart = Long.MIN_VALUE;
    // interval slots due before this never run
    private long notBefore = Long.MIN_VALUE;
    private long lastSave;
    // the contest whose start other plugins have been told of
    private Contest told;
    // the schedule settings in use, to tell whether a reload changed them
    private String schedule = "";
    private long breakAnchor;
    // break mode: the next countdown is worked out as if the last contest ended no earlier than this
    private long breakFloor = Long.MIN_VALUE;
    private long breakIndex;
    private final Set<String> announced = new HashSet<>();
    private final Map<UUID, Long> lastNotice = new HashMap<>();
    // a failed entry check is reused for NOTICE_COOLDOWN, so each further break skips the PlaceholderAPI calls
    private final Map<UUID, UnmetCheck> unmetChecks = new HashMap<>();
    private final Set<String> warnedPlaceholders = new HashSet<>();
    // live placings, rebuilt every second while a contest runs
    private Map<Participant, Ranking.Placed<Participant>> live = new IdentityHashMap<>();
    // crop id -> its ranking, best first
    private final Map<String, List<Ranking.Placed<Participant>>> standings = new HashMap<>();
    // extra contests due before this don't run: the perk that adds them has only just come into force
    private long extrasFrom = Long.MIN_VALUE;
    // null when this server runs its contests alone
    private SharedContests shared;
    // shared: the contest's time is up here, and the results are awaited
    private boolean closed;
    // shared: entries that went to another profile, which the database doesn't know yet, in order
    private final List<Move> moves = new ArrayList<>();
    private boolean storingMove;
    // shared: asked the database to start a contest, and not heard back
    private boolean beginning;

    public ContestService(Plugin plugin, Settings settings, Lang lang, CropRegistry crops, EventRegistry events,
                          BracketTable brackets, RewardService rewards, RunningContest running,
                          ContestDisplay display, SkyblockProfiles profiles, MayorPerks perks) {
        this.perks = perks;
        this.profiles = profiles;
        this.plugin = plugin;
        this.settings = settings;
        this.lang = lang;
        this.crops = crops;
        this.events = events;
        this.brackets = brackets;
        this.rewards = rewards;
        this.running = running;
        this.display = display;
        this.stateFile = new File(plugin.getDataFolder(), "state.yml");
    }

    /** Run the contests together with the other servers on the same database. Before {@link #start}. */
    public void share(SharedContests with) {
        with.listen(this::follow);
        this.shared = with;
    }

    /** Whether contests are shared with other servers. */
    public boolean isShared() {
        return shared != null;
    }

    /** The time contests go by: the database's when they are shared, since servers' clocks differ. */
    public long now() {
        return System.currentTimeMillis() + (shared == null ? 0 : shared.offset());
    }

    public void start() {
        long now = now();
        if (shared != null) {
            startShared(now);
            return;
        }
        YamlConfiguration saved = YamlConfiguration.loadConfiguration(stateFile);
        this.breakIndex = saved.getLong("break-index", 0);
        this.lastSlotStart = saved.getLong("last-slot-run", Long.MIN_VALUE);
        if (lastSlotStart == Long.MIN_VALUE) {
            lastSlotStart = olderState(saved, now);
        }
        if (lastSlotStart > now + settings.intervalMillis() + longestCountdown()) {
            lastSlotStart = Long.MIN_VALUE;   // the server's clock was wrong when it was written
        }
        // a slot that came due while the server restarted may start late; on a first start, nothing does
        this.notBefore = saved.getKeys(false).isEmpty() ? now : Long.MIN_VALUE;
        this.breakAnchor = now;
        this.schedule = settings.scheduleKey();
        resume(now);
        this.ticker = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 20L, 20L);
    }

    private void startShared(long now) {
        this.breakFloor = now - breakMillis();
        this.schedule = settings.scheduleKey();
        SharedContests with = shared;
        shared = null;
        resume(now);   // one this server ran alone, when sharing was switched on in the middle of it
        if (contest != null) {
            finish(settings.endOnShutdown(), false);
        }
        shared = with;
        this.ticker = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 20L, 20L);
    }

    // state.yml from before last-slot-run existed
    private long olderState(YamlConfiguration saved, long now) {
        long last = saved.getLong("last-slot-start", Long.MIN_VALUE);
        if (last == Long.MIN_VALUE && saved.contains("last-slot")) {
            // older still, a slot number: trust it only if it still lands near now under the current
            // schedule, since a changed interval makes the old number mean another time
            long start = Schedule.startOf(saved.getLong("last-slot"), settings.intervalMillis(),
                    settings.offsetMillis(), settings.scheduleZone());
            if (start <= now + settings.intervalMillis() && start >= now - 2 * settings.intervalMillis()) {
                last = start;
            }
        }
        // it was written at the countdown, so one still to come has not run
        return last > now ? Long.MIN_VALUE : last;
    }

    // a contest a crash cut off: carry on if there is time left, else end it as a shutdown would have
    private void resume(long now) {
        RunningContest.Saved saved = running.load();
        if (saved == null) {
            return;
        }
        Contest cutOff = Contest.restore(saved, rules(saved.crops(), saved.boost()));
        if (rewards.keptUnsaved(cutOff.id())) {
            running.clear();
            return;
        }
        contest = cutOff;
        state = State.RUNNING;
        String name = com.mystipixel.royalcontests.config.Text.strip(cutOff.event().displayName());
        // entries made without profiles can't be continued on one, nor the other way round
        boolean otherKind = saved.entries().stream().anyMatch(entry -> otherKind(entry.profile()));
        if (cutOff.endAt() > now && !otherKind) {
            lastSave = now;
            plugin.getLogger().info("Resumed " + name + ", cut off when the server stopped, with "
                    + cutOff.participantCount() + " entries.");
            return;
        }
        boolean payOut = settings.endOnShutdown();
        plugin.getLogger().info(name + " was cut off when the server stopped and " + (otherKind ? "RoyalSkyblock was added"
                + " or removed since, so nobody could go on with their entry; " : "its time is over; ")
                + (payOut ? "paying it out." : "dropping it (contest.on-shutdown: cancel)."));
        finish(payOut, false);
    }

    private boolean otherKind(UUID enteredOn) {
        return (enteredOn != null) != profiles.used();
    }

    private long longestCountdown() {
        return events.scheduled().stream().mapToLong(ContestEvent::countdownMillis).max().orElse(0);
    }

    // the mayor's perks: an extra contest gets its full countdown, never a start out of nowhere
    private void refreshPerks(long now) {
        if (!perks.refresh()) {
            return;
        }
        extrasFrom = now + longestCountdown();
        if (state == State.IDLE) {
            breakFloor = Math.max(breakFloor, now - breakMillis());
        }
    }

    private long breakMillis() {
        return settings.breakMillis() / perks.frequency();
    }

    /** After a reload: a contest whose time has passed under a changed schedule doesn't start now. */
    public void reloaded() {
        String changed = settings.scheduleKey();
        if (changed.equals(schedule)) {
            return;
        }
        schedule = changed;
        long skipped = lastSlotStart;
        lastSlotStart = Math.min(lastSlotStart, now());   // a skipped slot of the old schedule
        if (shared != null && shared.view() != null && lastSlotStart != skipped) {
            shared.store().skip(shared.view().schedule(), lastSlotStart, breakIndex, breakAnchor);
        }
        if (state == State.IDLE) {
            long now = now();
            notBefore = now;
            // break mode: at the soonest, a full countdown from now
            breakFloor = Math.max(breakFloor, now - breakMillis());
        }
    }

    /** Whether it matters that a player placed this block: to a crop as configured now, or as this contest has it. */
    public boolean tracksPlacement(Material block) {
        if (crops.tracksPlacement(block)) {
            return true;
        }
        CropType crop = contest == null ? null : contest.rules().cropOf(block);
        return crop != null && crop.naturalOnly();
    }

    /** Stop for shutdown: a running contest is paid out or dropped per {@code contest.on-shutdown}. */
    public void shutdown() {
        if (ticker != null) {
            ticker.cancel();
            ticker = null;
        }
        if (shared != null) {
            if (state == State.RUNNING && !closed && contest.rules().scoring() == Settings.Scoring.PLACEHOLDER) {
                pollPlaceholders(contest);
            }
            shared.leave(contest);
            contest = null;
            state = State.IDLE;
            display.clear();
            return;
        }
        if (state == State.RUNNING) {
            finish(settings.endOnShutdown(), true);
        } else if (state == State.COUNTDOWN) {
            contest = null;
            state = State.IDLE;
        }
        display.clear();
        saveState();
    }

    private void saveState() {
        YamlConfiguration saved = new YamlConfiguration();
        saved.set("break-index", breakIndex);
        saved.set("last-slot-run", lastSlotStart);
        try {
            saved.save(stateFile);
        } catch (IOException e) {
            plugin.getLogger().warning("Could not save state.yml: " + e.getMessage());
        }
    }

    private void tick() {
        long now = now();
        try {
            if (shared != null) {
                sync();
                if (shared.view() == null) {
                    return;   // not heard of the others yet
                }
            }
            refreshPerks(now);
            switch (state) {
                case IDLE -> tickIdle(now);
                case COUNTDOWN -> tickCountdown(now);
                case RUNNING -> tickRunning(now);
            }
        } catch (RuntimeException failed) {
            plugin.getLogger().log(java.util.logging.Level.SEVERE, "Contest tick failed", failed);
        }
    }

    private void tickIdle(long now) {
        Planned next = next(now);
        if (next == null) {
            return;
        }
        long left = next.startAt() - now;
        for (long before : settings.announceBefore()) {
            if (left <= before && left > before - 2_000L && announced.add("up:" + next.startAt() + ":" + before)) {
                lang.broadcast("contest-upcoming", audience(next.event()), "%event%", next.event().displayName(),
                        "%crops%", cropNames(next.crops()), "%time%", Durations.format(left));
            }
        }
        if (now >= next.startAt() - next.event().countdownMillis()) {
            if (shared != null && shared.reachable()) {
                beginShared(next, shared.view().schedule().revision());
            } else if (shared == null) {
                begin(next);
            }
        }
    }

    private void tickCountdown(long now) {
        long left = contest.startAt() - now;
        if (left <= 0) {
            run();
            return;
        }
        for (long at : settings.countdownAnnouncements()) {
            if (left <= at && left > at - 1_500L && announced.add("cd:" + at)) {
                lang.broadcast("contest-countdown", audience(contest.event()), "%event%", contest.event().displayName(),
                        "%crops%", cropNames(contest.crops()), "%time%", Durations.format(left));
                playCountdown(contest.event());
            }
        }
        float progress = contest.event().countdownMillis() <= 0 ? 0f
                : (float) left / contest.event().countdownMillis();
        display.update(player -> countdownLine(player, left), progress);
    }

    private void tickRunning(long now) {
        if (closed) {
            return;
        }
        tellStarted();   // one resumed after a crash: the plugins listening are enabled by now
        if (contest == null) {
            return;
        }
        if (contest.rules().scoring() == Settings.Scoring.PLACEHOLDER) {
            pollPlaceholders(contest);
        }
        rankLive();
        long left = contest.endAt() - now;
        if (left <= 0) {
            if (shared != null) {
                close();
            } else {
                finish(true, false);
            }
            return;
        }
        if (shared == null && now - lastSave >= SAVE_EVERY) {
            lastSave = now;
            running.save(contest.save());
        }
        display.update(player -> runningLine(player, left),
                (float) left / contest.event().durationMillis());
    }

    /**
     * The next contest the schedule will run, or null in manual mode or with no events. While one is under
     * way, the one after it.
     */
    public Planned next(long now) {
        if (events.isEmpty()) {
            return null;
        }
        long free = contest == null ? now : Math.max(now, contest.endAt());
        boolean scheduled = contest != null && contest.slot() != Long.MIN_VALUE;
        return switch (settings.scheduleMode()) {
            case MANUAL -> null;
            case INTERVAL -> planSlot(scheduled ? Math.max(lastSlotStart, contest.startAt()) : lastSlotStart, free);
            case BREAK -> planBreak(scheduled ? breakIndex + 1 : breakIndex,
                    contest == null ? Math.max(breakAnchor, breakFloor) : free);
        };
    }

    private Planned planSlot(long last, long free) {
        long longest = events.scheduled().stream()
                .mapToLong(event -> event.countdownMillis() + event.durationMillis()).max().orElse(1);
        Slots slots = new Slots(settings.intervalMillis(), settings.offsetMillis(), settings.scheduleZone(),
                Slots.parts(perks.frequency(), settings.intervalMillis(), longest), extrasFrom);
        Settings.Selection selection = settings.selection();
        long slot = slots.next(last, notBefore, free, s -> events.forSlot(slots.seed(s), selection).durationMillis());
        long seed = slots.seed(slot);
        ContestEvent event = events.forSlot(seed, selection);
        return new Planned(event, events.cropsFor(event, seed), slots.startOf(slot), seed);
    }

    private Planned planBreak(long index, long after) {
        ContestEvent event = events.forSlot(index, settings.selection());
        return new Planned(event, events.cropsFor(event, index),
                after + breakMillis() + event.countdownMillis(), index);
    }

    /** The next {@code count} scheduled contests, for the calendar. Slots that can't run are left out. */
    public List<Planned> upcoming(int count) {
        List<Planned> out = new ArrayList<>();
        Planned planned = next(now());
        while (planned != null && out.size() < count) {
            out.add(planned);
            long end = planned.startAt() + planned.event().durationMillis();
            planned = settings.scheduleMode() == Settings.ScheduleMode.INTERVAL
                    ? planSlot(planned.startAt(), end) : planBreak(planned.slot() + 1, end);
        }
        return out;
    }

    private void begin(Planned planned) {
        countDown(new Contest(planned.event(), planned.crops(), events.worldsFor(planned.event()),
                rules(planned.crops(), perks.boost()), planned.startAt(), planned.slot()));
    }

    private void countDown(Contest next) {
        contest = next;
        closed = false;
        announced.clear();
        state = State.COUNTDOWN;
        long left = next.startAt() - now();
        if (left <= 0) {
            run();
            return;
        }
        boolean sound = false;
        for (long at : settings.countdownAnnouncements()) {
            if (at >= left) {
                announced.add("cd:" + at);   // said here, so the next tick doesn't say it again
                sound |= at < left + 1_500L;
            }
        }
        if (sound) {
            playCountdown(next.event());
        }
        lang.broadcast("contest-countdown", audience(next.event()), "%event%", next.event().displayName(),
                "%crops%", cropNames(next.crops()), "%time%", Durations.format(left));
    }

    private void playCountdown(ContestEvent event) {
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (audience(event).test(player)) {
                settings.playSound(player, "countdown");
            }
        }
    }

    private Rules rules(List<String> cropIds, Boost boost) {
        Map<String, CropType> types = new HashMap<>();
        for (String id : cropIds) {
            CropType crop = crops.get(id);
            if (crop != null) {
                types.put(id, crop);
            }
        }
        return new Rules(settings.scoring(), settings.scoringPlaceholder(), settings.maxPlaceholderGain(),
                settings.maxBreaksPerSecond(), settings.countRegenZones(), settings.disableBoneMeal(),
                settings.lockIn(), settings.minimumScore(), settings.requirements(), brackets.all(), types, boost);
    }

    // this slot is dealt with: it has begun, or it was cancelled
    private void markRun(Contest done) {
        if (settings.scheduleMode() == Settings.ScheduleMode.INTERVAL && done.slot() != Long.MIN_VALUE) {
            lastSlotStart = Math.max(lastSlotStart, done.startAt());
        }
    }

    /**
     * Start a contest now, outside the schedule.
     *
     * @param event null for the next event the schedule would have run
     * @return the event, or null if a contest is already counting down or running, or there is nothing to run
     */
    public CompletableFuture<ContestEvent> startNow(ContestEvent event, boolean skipCountdown) {
        if (state != State.IDLE) {
            return CompletableFuture.completedFuture(null);
        }
        long now = now();
        ContestEvent chosen = event;
        if (chosen == null) {
            Planned next = next(now);
            chosen = next != null ? next.event() : events.forSlot(now / 1000, settings.selection());
        }
        if (chosen == null) {
            return CompletableFuture.completedFuture(null);
        }
        long seed = now / 1000;
        Planned planned = new Planned(chosen, events.cropsFor(chosen, seed),
                now + (skipCountdown ? 0 : chosen.countdownMillis()), Long.MIN_VALUE);
        if (shared != null) {
            return beginShared(planned, -1).thenApply(begun -> begun ? planned.event() : null);
        }
        begin(planned);
        return CompletableFuture.completedFuture(chosen);
    }

    private void run() {
        state = State.RUNNING;
        if (shared == null) {
            markRun(contest);
            saveState();
            lastSave = now();
            running.save(contest.save());
        }
        lang.broadcast("contest-started", audience(contest.event()), "%event%", contest.event().displayName(),
                "%crops%", cropNames(contest.crops()), "%time%", Durations.format(contest.event().durationMillis()));
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (audience(contest.event()).test(player)) {
                settings.playSound(player, "start");
            }
        }
        tellStarted();
    }

    private void tellStarted() {
        if (told != contest) {
            told = contest;
            new ContestStartEvent(contest.id(), contest.event().id(), contest.crops(), contest.endAt()).callEvent();
        }
    }

    /**
     * Leave out the next scheduled contest.
     *
     * @return the one left out, or null when there is none, or the next one has been left out already
     */
    public CompletableFuture<Planned> skipNext() {
        if (shared != null && shared.view() == null) {
            return CompletableFuture.completedFuture(null);
        }
        Planned skipped = skip();
        if (shared == null || skipped == null) {
            return CompletableFuture.completedFuture(skipped);
        }
        return asked(shared.store().skip(shared.view().schedule(), lastSlotStart, breakIndex, breakAnchor))
                .thenApply(done -> done ? skipped : null);
    }

    private Planned skip() {
        long now = now();
        Planned next = next(now);
        if (next == null) {
            return null;
        }
        if (settings.scheduleMode() == Settings.ScheduleMode.BREAK) {
            if (state != State.IDLE) {
                return null;   // its time isn't known before the one under way has ended
            }
            breakIndex++;
            breakAnchor = next.startAt() + next.event().durationMillis();
        } else {
            // one ahead at most: a later time would be taken for a wrong clock at the next start
            if (lastSlotStart > now || next.startAt() > now + settings.intervalMillis() + longestCountdown()) {
                return null;
            }
            lastSlotStart = next.startAt();
        }
        if (shared == null) {
            saveState();
        }
        return next;
    }

    /**
     * Take a player out of the contest and keep them out, or undo that. There must be a contest.
     *
     * @return whether they are out now
     */
    public CompletableFuture<Boolean> toggleDisqualified(UUID player, String name) {
        if (shared == null) {
            boolean out = contest.toggleDisqualified(player, name);
            scoreEdited();
            return CompletableFuture.completedFuture(out);
        }
        Contest of = contest;
        return asked(shared.store().toggleOut(of.id(), player, name)).thenApply(out -> {
            of.setDisqualified(player, name, out);
            return out;
        });
    }

    /** Staff changed an entry's score. */
    public void scoreEdited() {
        if (state == State.RUNNING && !closed) {
            rankLive();
            if (shared == null) {
                running.save(contest.save());
            }
        }
        askSoon();
    }

    /** End the running contest and pay it out. False if none is running. */
    public CompletableFuture<Boolean> stop() {
        if (state != State.RUNNING || closed) {
            return CompletableFuture.completedFuture(false);
        }
        if (shared != null) {
            return asked(shared.store().stop(contest.id()));
        }
        finish(true, false);
        return CompletableFuture.completedFuture(true);
    }

    /** Drop a countdown or running contest with no results. False if there is none. */
    public CompletableFuture<Boolean> cancel() {
        if (state == State.IDLE) {
            return CompletableFuture.completedFuture(false);
        }
        if (shared != null) {
            return asked(shared.store().cancel(contest.id()));
        }
        finish(false, false);
        return CompletableFuture.completedFuture(true);
    }

    // ---- shared contests ----

    private void sync() {
        Results results = contest == null ? null : Results.of(contest);
        List<Bracket> ladder = contest == null ? List.of() : contest.rules().brackets();
        boolean lockIn = contest != null && contest.rules().lockIn();
        shared.sync(contest, closed, (scores, outs, finishedAt) -> rewards.rows(results.placings(
                SharedScores.merge(scores, outs, lockIn).stream().map(e -> new Results.Scored(e.player(), e.name(),
                        e.crop(), e.profile(), e.score())).toList(), finishedAt)),
                id -> BracketTable.rank(ladder, id), !settings.endOnShutdown());
    }

    // what was done in the database should be seen here at once, not at the next tick
    private <T> CompletableFuture<T> asked(CompletableFuture<T> answer) {
        return shared.main(answer).whenComplete((done, error) -> askSoon());
    }

    private void askSoon() {
        if (shared != null) {
            shared.askSoon();
            sync();
        }
    }

    private CompletableFuture<Boolean> beginShared(Planned planned, long revision) {
        if (beginning) {
            return CompletableFuture.completedFuture(false);
        }
        beginning = true;
        long now = now();
        SharedStore.Origin origin = planned.slot() == Long.MIN_VALUE ? SharedStore.Origin.MANUAL
                : settings.scheduleMode() == Settings.ScheduleMode.BREAK ? SharedStore.Origin.BREAK : SharedStore.Origin.INTERVAL;
        // break mode, and the database was away when the countdown was due: it still gets a whole one
        long startAt = origin == SharedStore.Origin.BREAK && planned.startAt() < now
                ? now + planned.event().countdownMillis() : planned.startAt();
        Contest next = new Contest(planned.event(), planned.crops(), events.worldsFor(planned.event()),
                rules(planned.crops(), perks.boost()), startAt, planned.slot());
        return asked(shared.store().begin(next.id(), RunningContest.write(next.save()).saveToString(), origin, startAt,
                next.endAt(), revision)).whenComplete((begun, error) -> beginning = false);
    }

    // how things stand in the shared database, once a second
    private void follow(SharedStore.View view) {
        SharedStore.Schedule stands = view.schedule();
        lastSlotStart = stands.lastSlot();
        breakIndex = stands.breakIndex();
        breakAnchor = stands.breakAnchor();
        notBefore = Math.max(notBefore, stands.notBefore());
        if (contest != null) {
            SharedStore.Row mine = view.mine();
            if (mine == null || mine.state() == SharedStore.CANCELLED) {
                Contest dropped = contest;
                clear();
                lang.broadcast("contest-cancelled", audience(dropped.event()), "%event%", dropped.event().displayName());
            } else if (mine.state() == SharedStore.ENDED) {
                conclude(view.outcome());
            } else {
                contest.endAt(mine.endAt());
                contest.merge(shared.server(), moved(view.scores()), view.outs());
                storeMoves();
            }
        }
        if (contest == null && view.open() != null) {
            join(view);
        }
        if (shared.shouldAskAgain()) {
            sync();
        }
    }

    // a contest another server started, or this one just now
    private void join(SharedStore.View view) {
        RunningContest.Saved stored;
        try {
            stored = RunningContest.read(view.open().header());
        } catch (InvalidConfigurationException | RuntimeException broken) {
            throw new IllegalStateException("The shared contest " + view.open().id() + " can't be read", broken);
        }
        // worlds have other names on other servers, so this server's own files say where it counts
        ContestEvent own = events.get(stored.event().id());
        Contest joined = new Contest(stored.event(), stored.crops(), own == null ? stored.worlds() : events.worldsFor(own),
                rules(stored.crops(), stored.boost()), stored.startAt(), stored.slot());
        joined.endAt(view.open().endAt());
        joined.merge(shared.server(), view.scores(), view.outs());
        long now = now();
        if (now < joined.startAt() + JUST_STARTED && now < joined.endAt()) {
            countDown(joined);
            return;
        }
        contest = joined;
        closed = false;
        announced.clear();
        state = State.RUNNING;
        plugin.getLogger().info("Joined " + com.mystipixel.royalcontests.config.Text.strip(joined.event().displayName())
                + ", under way on the servers this one shares contests with, with " + joined.participantCount() + " entries.");
        if (view.scores().stream().anyMatch(score -> otherKind(score.profile()))) {
            plugin.getLogger().info("RoyalSkyblock was added or removed since it began, so nobody could go on with their entry;"
                    + " ending it.");
            asked(shared.store().stop(joined.id()));
        }
    }

    // time is up: nothing more counts here, and the results come once every server has sent its scores
    private void close() {
        closed = true;
        display.clear();
        askSoon();
    }

    private void clear() {
        contest = null;
        moves.clear();
        closed = false;
        state = State.IDLE;
        display.clear();
        live = new IdentityHashMap<>();
        standings.clear();
        announced.clear();
    }

    // the results are stored; every server tells its own players
    private void conclude(List<SharedStore.Announced> outcome) {
        Contest ended = contest;
        clear();
        Results results = Results.of(ended);
        List<RewardService.Placing> placings = outcome.stream().map(a -> results.placing(a.result())).toList();
        Set<String> entered = new HashSet<>();
        placings.forEach(placing -> entered.add(placing.result().crop()));
        announceResults(ended, placings, entered);
        int late = ended.unstored(shared.server()).size();
        if (late > 0) {
            plugin.getLogger().warning("The results of " + ended.id() + " were worked out without the last scores of " + late
                    + " entries on this server: they couldn't be stored in time.");
        }
        reportRefused(ended);
        rewards.announceShared(placings, outcome.stream().map(SharedStore.Announced::recorded).toList());
        tellEnded(ended, placings);
        playEnd(ended);
    }

    private void finish(boolean payOut, boolean shuttingDown) {
        Contest ended = contest;
        boolean wasRunning = state == State.RUNNING;
        contest = null;
        state = State.IDLE;
        display.clear();
        live = new IdentityHashMap<>();
        standings.clear();
        announced.clear();
        if (ended != null) {
            markRun(ended);
        }
        if (settings.scheduleMode() == Settings.ScheduleMode.BREAK && ended != null
                && ended.slot() != Long.MIN_VALUE) {
            breakIndex++;
        }
        breakAnchor = now();
        saveState();
        if (ended == null) {
            return;
        }
        if (!payOut || !wasRunning) {
            running.clear();
            lang.broadcast("contest-cancelled", audience(ended.event()), "%event%", ended.event().displayName());
            return;
        }
        Rules rules = ended.rules();
        if (rules.scoring() == Settings.Scoring.PLACEHOLDER && !shuttingDown) {
            pollPlaceholders(ended);
        }
        long finishedAt = now();
        List<Results.Scored> scores = new ArrayList<>();
        Set<String> entered = new HashSet<>();
        for (String cropId : ended.crops()) {
            for (Participant entry : ended.entries(cropId)) {
                entered.add(cropId);
                scores.add(new Results.Scored(entry.player(), entry.name(), cropId, entry.profile(), entry.score()));
            }
        }
        List<RewardService.Placing> placings = Results.of(ended).placings(scores, finishedAt);
        announceResults(ended, placings, entered);
        reportRefused(ended);
        rewards.record(placings, rules.brackets(), running, shuttingDown);
        tellEnded(ended, placings);
        if (!shuttingDown) {
            playEnd(ended);
        }
    }

    /** @param entered the crops that had entries, placed or not */
    private void announceResults(Contest ended, List<RewardService.Placing> placings, Set<String> entered) {
        lang.broadcast("contest-ended", audience(ended.event()), "%event%", ended.event().displayName());
        for (String cropId : ended.crops()) {
            if (!entered.contains(cropId)) {
                continue;
            }
            List<RewardService.Placing> ofCrop = placings.stream().filter(p -> p.result().crop().equals(cropId)).toList();
            String cropName = cropName(ended, cropId);
            lang.broadcastPlain("results-crop", audience(ended.event()), "%crop%", cropName,
                    "%participants%", String.valueOf(ofCrop.isEmpty() ? 0 : ofCrop.get(0).result().total()));
            int shown = 0;
            for (RewardService.Placing placing : ofCrop) {
                Result result = placing.result();
                if (result.position() == 0 || shown++ >= settings.broadcastTop()) {
                    break;   // the unranked come last
                }
                lang.broadcastPlain("results-line", audience(ended.event()), "%position%", String.valueOf(result.position()),
                        "%player%", result.playerName(), "%score%", String.valueOf(result.score()),
                        "%bracket%", bracketName(placing.bracket()), "%crop%", cropName);
            }
            for (RewardService.Placing placing : ofCrop) {
                Result result = placing.result();
                Player online = Bukkit.getPlayer(result.player());
                if (online == null) {
                    continue;
                }
                if (result.position() == 0) {
                    lang.send(online, "below-minimum", "%crop%", cropName, "%score%", String.valueOf(result.score()),
                            "%minimum%", String.valueOf(ended.rules().minimumScore()));
                } else {
                    lang.send(online, "result-personal", "%crop%", cropName, "%score%", String.valueOf(result.score()),
                            "%position%", String.valueOf(result.position()), "%participants%", String.valueOf(result.total()),
                            "%bracket%", bracketName(placing.bracket()));
                }
            }
        }
    }

    private static void tellEnded(Contest ended, List<RewardService.Placing> placings) {
        new ContestEndEvent(ended.id(), ended.event().id(), placings.stream().map(RewardService.Placing::result)
                .map(r -> new ContestEndEvent.Placement(r.player(), r.playerName(), r.crop(), r.score(), r.position(),
                        r.total(), r.bracket(), r.profile())).toList()).callEvent();
    }

    private void playEnd(Contest ended) {
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (audience(ended.event()).test(player)) {
                settings.playSound(player, "end");
            }
        }
    }

    // for staff: who went over the break limit, which honest farming rarely does
    private void reportRefused(Contest ended) {
        List<String> over = new ArrayList<>();
        for (String cropId : ended.crops()) {
            for (Participant entry : ended.entries(cropId)) {
                if (entry.refused() > 0) {
                    over.add(entry.name() + " " + entry.refused() + " (" + cropId + ")");
                }
            }
        }
        if (!over.isEmpty()) {
            plugin.getLogger().info("Breaks not counted in " + ended.id() + ", past scoring.max-breaks-per-second ("
                    + ended.rules().maxBreaksPerSecond() + "): " + String.join(", ", over));
        }
    }

    /**
     * Count a harvest. The listener has already checked world, crop, ripeness and placed blocks; this
     * checks the player can enter the contest for that crop and adds the points.
     *
     * @return the player's entry if the harvest counted, or null
     */
    public Participant score(Player player, CropType crop, long points) {
        if (state != State.RUNNING || closed || !contest.has(crop.id())) {
            return null;
        }
        UUID id = player.getUniqueId();
        long now = now();
        Rules rules = contest.rules();
        String notNow = profiles.notNow(id);
        if (notNow != null) {
            notice(player, notNow);
            return null;
        }
        UUID profile = profiles.active(id);
        if (contest.isDisqualified(id)) {
            notice(player, "disqualified");
            return null;
        }
        Participant entry = contest.entry(id, crop.id());
        if (entry == null) {
            String locked = contest.lockedCrop(id);
            if (rules.lockIn() && locked != null && !locked.equals(crop.id())) {
                notice(player, "wrong-crop", "%crop%", cropName(contest, locked));
                return null;
            }
            List<Participant> others = contest.entriesOf(id);
            if (!others.isEmpty() && !Objects.equals(others.get(0).profile(), profile)) {
                notice(player, "wrong-profile");
                return null;
            }
            Settings.Requirement unmet = unmet(player);
            if (unmet != null) {
                if (unmet.message().isEmpty()) {
                    notice(player, "requirement-not-met", "%required%", String.valueOf(unmet.min()));
                } else if (noticeDue(player)) {
                    player.sendMessage(com.mystipixel.royalcontests.config.Text.color(unmet.message()));
                }
                return null;
            }
            entry = contest.join(id, player.getName(), crop.id(), profile, now);
            entry.enteredHere();
            if (rules.lockIn()) {
                contest.lock(id, crop.id());
            }
            lang.send(player, "joined", "%crop%", crop.displayName());
            settings.playSound(player, "join");
        } else if (!Objects.equals(entry.profile(), profile)) {
            // an entry and its reward belong to one profile; farming on another doesn't help it
            notice(player, "wrong-profile");
            return null;
        }
        boolean byPlaceholder = rules.scoring() == Settings.Scoring.PLACEHOLDER;
        if (byPlaceholder && entry.needsBaseline()) {
            readPlaceholder(player, rules, crop).ifPresent(entry::skipTo);
        }
        if (!entry.withinRate(rules.maxBreaksPerSecond(), now)) {
            return null;
        }
        entry.harvested(now);
        if (!byPlaceholder && points > 0) {
            award(player, entry, points);
        }
        return entry;
    }

    /** Add points to an entry of the running contest, unless another plugin changes or cancels them. */
    public void award(Player player, Participant entry, long points) {
        ContestScoreEvent event = new ContestScoreEvent(player, entry.crop(), entry.score(), points);
        if (points > 0 && event.callEvent()) {
            entry.add(event.getPoints());
        }
    }

    private OptionalLong readPlaceholder(Player player, Rules rules, CropType crop) {
        String placeholder = rules.placeholder().replace("%collection%", crop.collection());
        double value = Papi.number(player, placeholder);
        if (Double.isNaN(value)) {
            if (warnedPlaceholders.add(placeholder)) {
                plugin.getLogger().warning("Scoring placeholder " + placeholder + " did not return a number; "
                        + "check scoring.placeholder and the crop's collection id.");
            }
            return OptionalLong.empty();
        }
        return OptionalLong.of((long) value);
    }

    private void apply(Player player, Rules rules, Participant entry, long value) {
        // just come from another server: what they gained there was counted there, and may still be loading here
        boolean arriving = shared != null && System.currentTimeMillis() - player.getLastLogin() < ARRIVING;
        if (arriving || !entry.harvesting(now(), HARVEST_WINDOW)) {
            entry.skipTo(value);
            return;
        }
        long limit = rules.maxPlaceholderGain();
        long before = entry.score();
        if (!entry.reading(value, limit)) {
            plugin.getLogger().warning(player.getName() + "'s " + entry.crop() + " collection jumped by more than "
                    + "scoring.max-placeholder-gain (" + limit + ") at once; that jump was not counted. Score stays "
                    + before + ".");
        }
        long gain = entry.score() - before;
        if (gain > 0) {
            entry.setScore(before);
            award(player, entry, gain);
        }
    }

    /**
     * The value behind a player's scoring placeholder changed for another reason than farming, such as
     * a RoyalSkyblock profile switch: their next reading starts a new baseline instead of counting the
     * difference.
     */
    public void rebaseline(UUID player) {
        if (contest == null) {
            return;
        }
        for (String cropId : contest.crops()) {
            Participant entry = contest.entry(player, cropId);
            if (entry != null) {
                entry.rebaseline();
            }
        }
    }

    /** A coop member who left was paid out: their entry goes with them to their other profile. */
    public void moved(UUID player, UUID from, UUID to) {
        if (contest == null) {
            return;
        }
        if (shared != null) {
            moves.add(new Move(contest, player, from, to));
            storeMoves();
        }
        move(contest, player, from, to);
    }

    // until the database has it, the scores it answers with are put right here, see follow()
    private void storeMoves() {
        if (storingMove || moves.isEmpty()) {
            return;
        }
        Move move = moves.get(0);   // one by one, as a later one may start where an earlier one ends
        storingMove = true;
        shared.main(shared.store().moved(move.contest().id(), move.player(), move.from(), move.to()))
                .whenComplete((done, error) -> {
                    storingMove = false;
                    if (error == null) {
                        moves.remove(move);
                        storeMoves();
                    }
                });
    }

    private List<SharedScores.Score> moved(List<SharedScores.Score> scores) {
        List<SharedScores.Score> out = scores;
        for (Move move : moves) {
            out = out.stream().map(s -> s.player().equals(move.player()) && move.from().equals(s.profile())
                    ? new SharedScores.Score(s.server(), s.player(), s.name(), s.crop(), move.to(), s.joinedAt(), s.score())
                    : s).toList();
        }
        return out;
    }

    private static void move(Contest contest, UUID player, UUID from, UUID to) {
        for (Participant entry : contest.entriesOf(player)) {
            if (from.equals(entry.profile())) {
                entry.moveTo(to);
                entry.rebaseline();
            }
        }
    }

    private void pollPlaceholders(Contest target) {
        for (String cropId : target.crops()) {
            CropType crop = target.rules().crops().get(cropId);
            if (crop == null) {
                continue;
            }
            for (Participant entry : target.entries(cropId)) {
                Player player = Bukkit.getPlayer(entry.player());
                if (player != null && profiles.isOn(entry.player(), entry.profile())) {
                    readPlaceholder(player, target.rules(), crop)
                            .ifPresent(value -> apply(player, target.rules(), entry, value));
                }
            }
        }
    }

    private void rankLive() {
        Map<Participant, Ranking.Placed<Participant>> ranks = new IdentityHashMap<>();
        for (String cropId : contest.crops()) {
            List<Ranking.Placed<Participant>> placed = Ranking.rank(new ArrayList<>(contest.entries(cropId)),
                    Participant::score, contest.rules().minimumScore(), contest.rules().brackets());
            standings.put(cropId, placed);
            for (Ranking.Placed<Participant> p : placed) {
                ranks.put(p.entry(), p);
            }
        }
        live = ranks;
    }

    private String countdownLine(Player player, long left) {
        if (settings.displayOnlyInContestWorlds() && !contest.counts(player.getWorld().getName())) {
            return null;
        }
        return lang.raw("display-countdown", "%event%", contest.event().displayName(),
                "%crops%", cropNames(contest.crops()), "%time%", Durations.format(left));
    }

    private String runningLine(Player player, long left) {
        if (settings.displayOnlyInContestWorlds() && !contest.counts(player.getWorld().getName())) {
            return null;
        }
        Participant entry = contest.bestOf(player.getUniqueId());
        if (entry == null) {
            return lang.raw("display-watching", "%event%", contest.event().displayName(),
                    "%crops%", cropNames(contest.crops()), "%time%", Durations.format(left));
        }
        Ranking.Placed<Participant> placed = live.get(entry);
        return lang.raw("display-playing", "%event%", contest.event().displayName(),
                "%crop%", cropName(contest, entry.crop()),
                "%score%", String.valueOf(entry.score()),
                "%position%", placed == null ? "-" : String.valueOf(placed.position()),
                "%participants%", String.valueOf(rankedPlayers(entry.crop())),
                "%bracket%", placed == null
                        ? lang.raw("bracket-below-minimum", "%minimum%", String.valueOf(contest.rules().minimumScore()))
                        : bracketName(placed.bracket()),
                "%next%", nextLine(entry),
                "%time%", Durations.format(left));
    }

    private String nextLine(Participant entry) {
        Ranking.Target target = target(entry);
        return target == null || target.bracket() == null ? ""   // the bracket already says "Below 100"
                : lang.raw("display-next", "%missing%", String.valueOf(target.score() - entry.score()),
                "%bracket%", target.bracket().displayName());
    }

    /** What an entry has to score for a better bracket, or to be ranked at all; null when there is nothing better. */
    public Ranking.Target target(Participant entry) {
        if (contest == null) {
            return null;
        }
        Ranking.Placed<Participant> own = live.get(entry);
        if (own == null) {
            int minimum = contest.rules().minimumScore();
            return entry.score() < minimum ? new Ranking.Target(null, minimum) : null;
        }
        Ranking.Target next = Ranking.next(standings(entry.crop()), own, contest.rules().brackets());
        // scores move between two rankings
        return next == null || next.score() <= entry.score() ? null : next;
    }

    /** A crop's ranking in the running contest, best first, at most a second old. */
    public List<Ranking.Placed<Participant>> standings(String crop) {
        return standings.getOrDefault(crop, List.of());
    }

    // contest.announce-to: everyone, or only players standing in one of the event's worlds
    private java.util.function.Predicate<Player> audience(ContestEvent event) {
        if (!settings.announceOnlyInContestWorlds()) {
            return player -> true;
        }
        List<String> worlds = events.worldsFor(event);
        return player -> Settings.worldMatches(player.getWorld().getName(), worlds);
    }

    private String bracketName(Bracket bracket) {
        return bracket == null ? lang.raw("bracket-none") : bracket.displayName();
    }

    /** How many players are in a crop's ranking now: those who reached the minimum score. */
    public int rankedPlayers(String crop) {
        return standings(crop).size();
    }

    public String cropName(Contest of, String id) {
        CropType crop = of.rules().crops().get(id);
        return crop == null ? id : crop.displayName();
    }

    public String cropNames(List<String> ids) {
        List<String> names = new ArrayList<>(ids.size());
        for (String id : ids) {
            CropType crop = crops.get(id);
            names.add(crop == null ? id : crop.displayName());
        }
        return String.join(lang.raw("crop-separator"), names);
    }

    private void notice(Player player, String key, String... placeholders) {
        if (noticeDue(player)) {
            lang.send(player, key, placeholders);
        }
    }

    private Settings.Requirement unmet(Player player) {
        long now = now();
        UnmetCheck last = unmetChecks.get(player.getUniqueId());
        if (last != null && now - last.at() < NOTICE_COOLDOWN) {
            return last.requirement();
        }
        Settings.Requirement unmet = Settings.unmet(player, contest.rules().requirements());
        if (unmet == null) {
            unmetChecks.remove(player.getUniqueId());
        } else {
            unmetChecks.put(player.getUniqueId(), new UnmetCheck(unmet, now));
        }
        return unmet;
    }

    // refusals are rate-limited: one per few seconds, not one per crop broken
    private boolean noticeDue(Player player) {
        long now = now();
        Long last = lastNotice.get(player.getUniqueId());
        if (last != null && now - last < NOTICE_COOLDOWN) {
            return false;
        }
        lastNotice.put(player.getUniqueId(), now);
        return true;
    }

    public State state() {
        return state;
    }

    /** The contest counting down or running, or null. */
    public Contest contest() {
        return contest;
    }

    public Ranking.Placed<Participant> placing(Participant entry) {
        return live.get(entry);
    }

    public long timeLeft() {
        if (contest == null) {
            return 0;
        }
        long target = state == State.COUNTDOWN ? contest.startAt() : contest.endAt();
        return Math.max(0, target - now());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        forget(event.getPlayer().getUniqueId());
        if (contest != null) {
            askSoon();   // they may be on their way to another server
        }
    }

    public void forget(UUID player) {
        lastNotice.remove(player);
        unmetChecks.remove(player);
    }
}
