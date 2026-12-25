package com.mystipixel.royalcontests.contest;

import com.mystipixel.royalcontests.config.Settings;
import com.mystipixel.royalcontests.storage.RunningContest;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A contest that is counting down or running: the event, the crops chosen for it, when it starts and
 * ends, and everyone's scores.
 *
 * <p>It is a snapshot, its {@link Rules} included: a reload does not reach into a contest already under way.
 */
public final class Contest {

    private final ContestEvent event;
    private final List<String> crops;
    private final List<String> worlds;
    private final Rules rules;
    private final long startAt;
    private long endAt;
    private final long slot;
    // crop id -> player -> entry
    private final Map<String, Map<UUID, Participant>> entries = new LinkedHashMap<>();
    // the crop each player is locked to, when lock-in is on
    private final Map<UUID, String> locked = new HashMap<>();
    private final Set<UUID> disqualified = new HashSet<>();
    // lower case; they have no entry left to be found by
    private final Map<String, UUID> disqualifiedNames = new HashMap<>();
    // world name -> counts; asked on every crop break and every second per online player
    private final Map<String, Boolean> countedWorlds = new ConcurrentHashMap<>();

    public Contest(ContestEvent event, List<String> crops, List<String> worlds, Rules rules, long startAt, long slot) {
        this.event = event;
        this.crops = List.copyOf(crops);
        this.worlds = List.copyOf(worlds);
        this.rules = rules;
        this.startAt = startAt;
        this.endAt = startAt + event.durationMillis();
        this.slot = slot;
        for (String crop : crops) {
            entries.put(crop, new LinkedHashMap<>());
        }
    }

    public ContestEvent event() {
        return event;
    }

    public Rules rules() {
        return rules;
    }

    /** This contest as a file can hold it. */
    public RunningContest.Saved save() {
        List<RunningContest.Entry> rows = new ArrayList<>();
        for (Map<UUID, Participant> byPlayer : entries.values()) {
            for (Participant entry : byPlayer.values()) {
                rows.add(new RunningContest.Entry(entry.player(), entry.name(), entry.crop(), entry.score(),
                        entry.crop().equals(locked.get(entry.player())), entry.profile()));
            }
        }
        return new RunningContest.Saved(event, crops, worlds, startAt, slot, rows,
                rules.boost(), Set.copyOf(disqualified));
    }

    /** A contest a crash cut off, scores included. Placeholder scores go on from a new baseline. */
    public static Contest restore(RunningContest.Saved saved, Rules rules) {
        Contest contest = new Contest(saved.event(), saved.crops(), saved.worlds(), rules, saved.startAt(), saved.slot());
        for (RunningContest.Entry row : saved.entries()) {
            if (!contest.has(row.crop())) {
                continue;
            }
            contest.join(row.player(), row.name(), row.crop(), row.profile(), saved.startAt()).setScore(row.score());
            if (row.locked()) {
                contest.lock(row.player(), row.crop());
            }
        }
        contest.disqualified.addAll(saved.disqualified());
        return contest;
    }

    public List<String> crops() {
        return crops;
    }

    public long startAt() {
        return startAt;
    }

    public long endAt() {
        return endAt;
    }

    /** A shared contest was ended early, on whichever server. */
    void endAt(long endAt) {
        this.endAt = endAt;
    }

    public long slot() {
        return slot;
    }

    /** A stable id for this contest, for its results. */
    public String id() {
        return event.id() + "@" + startAt;
    }

    public boolean counts(String world) {
        return countedWorlds.computeIfAbsent(world, name -> Settings.worldMatches(name, worlds));
    }

    public boolean has(String crop) {
        return entries.containsKey(crop);
    }

    public String lockedCrop(UUID player) {
        return locked.get(player);
    }

    public void lock(UUID player, String crop) {
        locked.put(player, crop);
    }

    /** Take a player and their scores out of this contest, or let them join it again. True when taken out. */
    public boolean toggleDisqualified(UUID player, String name) {
        boolean out = !disqualified.contains(player);
        setDisqualified(player, name, out);
        return out;
    }

    void setDisqualified(UUID player, String name, boolean out) {
        if (!out) {
            disqualified.remove(player);
            return;
        }
        disqualified.add(player);
        disqualifiedNames.put(name.toLowerCase(Locale.ROOT), player);
        locked.remove(player);
        entries.values().forEach(byPlayer -> byPlayer.remove(player));
    }

    /** Someone who was taken out of this contest, by name; null when nobody of that name was. */
    public UUID disqualified(String name) {
        return disqualifiedNames.get(name.toLowerCase(Locale.ROOT));
    }

    public boolean isDisqualified(UUID player) {
        return disqualified.contains(player);
    }

    public Participant entry(UUID player, String crop) {
        Map<UUID, Participant> byPlayer = entries.get(crop);
        return byPlayer == null ? null : byPlayer.get(player);
    }

    /** @param profile the player's RoyalSkyblock profile, which the entry belongs to; null without profiles */
    public Participant join(UUID player, String name, String crop, UUID profile, long joinedAt) {
        return entries.get(crop).computeIfAbsent(player, id -> new Participant(id, name, crop, profile, joinedAt));
    }

    /** What players scored on this server and the shared database doesn't have yet. */
    List<SharedScores.Score> unstored(String server) {
        return entries.values().stream().flatMap(byPlayer -> byPlayer.values().stream()).filter(Participant::unstored)
                .map(entry -> entry.hereOn(server)).toList();
    }

    /** The shared database has these now. */
    void stored(List<SharedScores.Score> scores) {
        for (SharedScores.Score score : scores) {
            Participant entry = entry(score.player(), score.crop());
            if (entry != null && entry.joinedAt() == score.joinedAt()) {
                entry.stored(score.score());
            }
        }
    }

    /**
     * Take in what the other servers have. What was scored here is known best here, so of this server's own
     * stored scores only the profile is used, which can have changed.
     */
    void merge(String server, List<SharedScores.Score> scores, List<SharedScores.Out> outs) {
        disqualified.clear();
        outs.stream().filter(SharedScores.Out::out).forEach(out -> {
            disqualified.add(out.player());
            disqualifiedNames.put(out.name().toLowerCase(Locale.ROOT), out.player());
        });
        List<SharedScores.Score> all = new ArrayList<>();
        for (SharedScores.Score score : scores) {
            if (!score.server().equals(server)) {
                all.add(score);
                continue;
            }
            Participant own = entry(score.player(), score.crop());
            if (own != null && own.joinedAt() == score.joinedAt()) {
                own.moveTo(score.profile());
            }
        }
        entries.values().forEach(byPlayer -> byPlayer.values().stream().map(entry -> entry.hereOn(server))
                .filter(Objects::nonNull).forEach(all::add));
        Set<Participant> counted = Collections.newSetFromMap(new IdentityHashMap<>());
        locked.clear();
        for (SharedScores.Entry entry : SharedScores.merge(all, outs, rules.lockIn())) {
            if (!has(entry.crop())) {
                continue;
            }
            Participant participant = join(entry.player(), entry.name(), entry.crop(), entry.profile(), entry.joinedAt());
            if (!Objects.equals(participant.profile(), entry.profile())) {
                // what they scored here was on a profile that doesn't count
                entries.get(entry.crop()).remove(entry.player());
                participant = join(entry.player(), entry.name(), entry.crop(), entry.profile(), entry.joinedAt());
            }
            participant.total(entry.score());
            counted.add(participant);
            if (rules.lockIn()) {
                lock(entry.player(), entry.crop());
            }
        }
        entries.values().forEach(byPlayer -> byPlayer.values().removeIf(entry -> !counted.contains(entry)));
    }

    public Collection<Participant> entries(String crop) {
        Map<UUID, Participant> byPlayer = entries.get(crop);
        return byPlayer == null ? List.of() : byPlayer.values();
    }

    /** Every entry a player has, across crops. */
    public List<Participant> entriesOf(UUID player) {
        List<Participant> out = new ArrayList<>();
        for (Map<UUID, Participant> byPlayer : entries.values()) {
            Participant entry = byPlayer.get(player);
            if (entry != null) {
                out.add(entry);
            }
        }
        return out;
    }

    /** A player's best entry, the one shown on their boss bar. */
    public Participant bestOf(UUID player) {
        Participant best = null;
        for (Participant entry : entriesOf(player)) {
            if (best == null || entry.score() > best.score()) {
                best = entry;
            }
        }
        return best;
    }

    public int participantCount() {
        int count = 0;
        for (Map<UUID, Participant> byPlayer : entries.values()) {
            count += byPlayer.size();
        }
        return count;
    }
}
