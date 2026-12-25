package com.mystipixel.royalcontests.config;

import com.mystipixel.royalcommon.config.BadYamlException;
import com.mystipixel.royalcontests.hook.Papi;
import net.kyori.adventure.bossbar.BossBar;
import org.bukkit.Location;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * {@code config.yml}: how contests are scheduled, scored, shown and stored.
 *
 * <p>Accessors read the live file, so {@code /royalcontests reload} takes effect on the next call. A
 * running contest keeps the event it started with; only what happens next changes.
 */
public final class Settings extends YamlFile {

    /** A requirement read through PlaceholderAPI: {@code placeholder} must be at least {@code min}. */
    public record Requirement(String placeholder, double min, String message) {
    }

    public enum ScheduleMode { INTERVAL, BREAK, MANUAL }

    public enum Selection { SEQUENTIAL, RANDOM }

    public enum Scoring { BLOCKS, DROPS, PLACEHOLDER }

    public enum Display { BOSS_BAR, ACTION_BAR, NONE }

    // parsed on first use after each reload
    private List<Requirement> requirements;

    private final Plugin owner;
    private String warnedZone;

    /** @throws BadYamlException when config.yml does not parse: the shipped one could mean another database */
    public Settings(Plugin plugin) throws BadYamlException {
        super(plugin, "config.yml", true);
        addNewSettings("sounds");   // a sound whose line was removed is silent
        this.owner = plugin;
    }

    @Override
    public boolean reload() {
        requirements = null;
        return super.reload();
    }

    public ScheduleMode scheduleMode() {
        return parse(ScheduleMode.class, "schedule.mode", ScheduleMode.INTERVAL);
    }

    /** All that decides when contests start, to tell whether a reload changed it. */
    public String scheduleKey() {
        return scheduleMode() + " " + intervalMillis() + " " + offsetMillis() + " " + scheduleZone() + " " + breakMillis();
    }

    /** Whether one contest runs over all servers on the same MySQL database. Read once, at startup. */
    public boolean shareContests() {
        return yaml().getBoolean("network.shared-contests", false);
    }

    /** The settings servers that share contests must have in common. */
    public String sharedKey() {
        return scheduleKey() + " " + selection() + " " + scoring() + " " + lockIn() + " " + minimumScore() + " "
                + defaultDuration() + " " + defaultCountdown() + " " + scoringPlaceholder() + " " + maxPlaceholderGain() + " "
                + maxBreaksPerSecond() + " " + countRegenZones() + " " + requirements();
    }

    /** Contests start every this long, on the clock (interval mode). */
    public long intervalMillis() {
        return Math.max(60_000L, duration("schedule.interval", 3_600_000L));
    }

    /** Shift of the interval from the top of the clock: {@code 15m} starts contests at :15. */
    public long offsetMillis() {
        return duration("schedule.offset", 0L);
    }

    /**
     * The zone interval slots are counted in, from {@code schedule.timezone}. Unset or invalid is UTC, which
     * is how schedules worked before the setting existed.
     */
    public java.time.ZoneId scheduleZone() {
        String raw = yaml().getString("schedule.timezone", "");
        if (raw == null || raw.isBlank()) {
            return java.time.ZoneOffset.UTC;
        }
        try {
            return java.time.ZoneId.of(raw.trim());
        } catch (java.time.DateTimeException invalid) {
            if (!raw.equals(warnedZone)) {
                warnedZone = raw;
                owner.getLogger().warning("schedule.timezone \"" + raw + "\" is not a time zone (try"
                        + " \"Europe/London\" or \"America/Chicago\"); using UTC.");
            }
            return java.time.ZoneOffset.UTC;
        }
    }

    /** The zone clock times are shown in: {@code schedule.timezone}, or the server's when that is not set. */
    public java.time.ZoneId displayZone() {
        String raw = yaml().getString("schedule.timezone", "");
        return raw == null || raw.isBlank() ? java.time.ZoneId.systemDefault() : scheduleZone();
    }

    /** The wait after a contest ends before the next one's countdown (break mode). */
    public long breakMillis() {
        return Math.max(0L, duration("schedule.break", 2_400_000L));
    }

    public Selection selection() {
        return parse(Selection.class, "schedule.selection", Selection.SEQUENTIAL);
    }

    /** How far ahead of a scheduled contest to announce it, e.g. {@code [30m, 10m, 1m]}. */
    public List<Long> announceBefore() {
        return durations("schedule.announce-before");
    }

    public int calendarSize() {
        return Math.clamp(yaml().getInt("schedule.calendar-size", 5), 1, 28);
    }

    /** World name patterns contests count in; {@code *} matches anything, so {@code garden_*} is every Garden. */
    public List<String> defaultWorlds() {
        return yaml().getStringList("contest.worlds");
    }

    public long defaultDuration() {
        return Math.max(10_000L, duration("contest.default-duration", 1_200_000L));
    }

    public long defaultCountdown() {
        return Math.max(0L, duration("contest.default-countdown", 120_000L));
    }

    public List<Long> countdownAnnouncements() {
        return durations("contest.countdown-announcements");
    }

    /** Whether a player's first scoring crop is the only one they score in (as on Hypixel). */
    public boolean lockIn() {
        return yaml().getBoolean("contest.lock-in", true);
    }

    public int minimumScore() {
        return Math.max(0, yaml().getInt("contest.minimum-score", 100));
    }

    /** What a restart does to a running contest: {@code END} pays it out, {@code CANCEL} drops it. */
    public boolean endOnShutdown() {
        return !"cancel".equalsIgnoreCase(yaml().getString("contest.on-shutdown", "end"));
    }

    public boolean disableBoneMeal() {
        return yaml().getBoolean("contest.disable-bone-meal", false);
    }

    /** Contest announcements and sounds only reach players standing in one of the contest's worlds. */
    public boolean announceOnlyInContestWorlds() {
        return yaml().getBoolean("contest.announce-only-in-contest-worlds", false);
    }

    /** How many of each crop's leaders are announced when a contest ends. */
    public int broadcastTop() {
        return Math.max(0, yaml().getInt("contest.broadcast-top", 3));
    }

    public Scoring scoring() {
        Scoring mode = parse(Scoring.class, "scoring.mode", Scoring.BLOCKS);
        return mode == Scoring.PLACEHOLDER && !Papi.available() ? Scoring.BLOCKS : mode;
    }

    /** The placeholder template for placeholder scoring; {@code %collection%} is the crop's collection id. */
    public String scoringPlaceholder() {
        return yaml().getString("scoring.placeholder", "%aurora_collections_farming_%collection%_count_raw%");
    }

    /** Placeholder scoring: the most a reading may add at once; a bigger jump is left out. 0 = no limit. */
    public long maxPlaceholderGain() {
        return Math.max(0L, yaml().getLong("scoring.max-placeholder-gain", 0L));
    }

    /** Breaks per second past which a player's extra breaks stop counting; 0 for no limit. */
    public int maxBreaksPerSecond() {
        return Math.max(0, yaml().getInt("scoring.max-breaks-per-second", 30));
    }

    /** Whether harvests inside RoyalRegen zones count. Off by default: those crops regrow on a timer. */
    public boolean countRegenZones() {
        return yaml().getBoolean("scoring.count-regen-zones", false);
    }

    public List<Requirement> requirements() {
        if (requirements == null) {
            requirements = parseRequirements();
        }
        return requirements;
    }

    private List<Requirement> parseRequirements() {
        List<Requirement> out = new ArrayList<>();
        for (Map<?, ?> raw : yaml().getMapList("requirements")) {
            Object placeholder = raw.get("placeholder");
            double min = minimum(raw.get("min"));
            if (placeholder == null || Double.isNaN(min)) {
                continue;
            }
            Object message = raw.get("message");
            out.add(new Requirement(placeholder.toString(), min,
                    message == null ? "" : message.toString()));
        }
        return List.copyOf(out);
    }

    // a number, also when it is quoted; NaN for anything else
    private static double minimum(Object raw) {
        if (raw instanceof Number number) {
            return number.doubleValue();
        }
        return raw == null ? Double.NaN : Papi.parseNumber(raw.toString());
    }

    /**
     * Settings that don't do what they say, one line each, for the console and the reload command. A typo
     * in a value leaves the default in place, which is easy to miss.
     */
    public List<String> problems() {
        return problems(yaml(), Papi.available());
    }

    static List<String> problems(ConfigurationSection yaml, boolean papi) {
        List<String> out = new ArrayList<>();
        checkChoice(out, yaml, ScheduleMode.class, "schedule.mode");
        checkChoice(out, yaml, Selection.class, "schedule.selection");
        checkChoice(out, yaml, Scoring.class, "scoring.mode");
        checkChoice(out, yaml, Display.class, "display.type");
        checkChoice(out, "display.boss-bar.color", yaml.getString("display.boss-bar.color"), BossBar.Color.NAMES.keys());
        checkChoice(out, "display.boss-bar.overlay", yaml.getString("display.boss-bar.overlay"), BossBar.Overlay.NAMES.keys());
        checkChoice(out, "contest.on-shutdown", yaml.getString("contest.on-shutdown", "end"), List.of("end", "cancel"));
        if (yaml.getBoolean("network.shared-contests") && !"mysql".equalsIgnoreCase(yaml.getString("storage.type", "").trim())) {
            out.add("config.yml: network.shared-contests needs storage.type mysql, with the same database on every server;"
                    + " this server runs its contests alone");
        }
        for (String path : List.of("schedule.interval", "schedule.offset", "schedule.break",
                "contest.default-duration", "contest.default-countdown")) {
            checkDuration(out, path, yaml.getString(path));
        }
        for (String path : List.of("schedule.announce-before", "contest.countdown-announcements")) {
            for (String raw : yaml.getStringList(path)) {
                checkDuration(out, path, raw);
            }
        }
        int checked = 0;
        int entry = 0;
        for (Map<?, ?> raw : yaml.getMapList("requirements")) {
            entry++;
            if (raw.get("placeholder") == null) {
                out.add("config.yml: requirements, entry " + entry + ": has no placeholder, so it is not checked");
            } else if (Double.isNaN(minimum(raw.get("min")))) {
                out.add("config.yml: requirements, entry " + entry + ": min '" + raw.get("min")
                        + "' is not a number, so it is not checked");
            } else {
                checked++;
            }
        }
        if (!papi) {
            if ("placeholder".equalsIgnoreCase(yaml.getString("scoring.mode", "").trim())) {
                out.add("config.yml: scoring.mode placeholder needs PlaceholderAPI, which is not running; scoring by blocks");
            }
            if (checked > 0) {
                out.add("config.yml: requirements need PlaceholderAPI, which is not running; nobody can join a contest");
            }
        }
        return out;
    }

    private static void checkDuration(List<String> out, String path, String raw) {
        if (raw != null && !raw.isBlank() && Durations.parseMillis(raw, -1L) < 0) {
            out.add("config.yml: " + path + ": '" + raw + "' is not a duration such as 20m or 1h30m");
        }
    }

    private static <E extends Enum<E>> void checkChoice(List<String> out, ConfigurationSection yaml, Class<E> type, String path) {
        List<String> names = new ArrayList<>();
        for (E value : type.getEnumConstants()) {
            names.add(value.name().toLowerCase(Locale.ROOT).replace('_', '-'));
        }
        String raw = yaml.getString(path);
        checkChoice(out, path, raw == null ? null : raw.replace('_', '-'), names);
    }

    private static void checkChoice(List<String> out, String path, String raw, Collection<String> choices) {
        if (raw != null && !choices.contains(raw.trim().toLowerCase(Locale.ROOT))) {
            out.add("config.yml: " + path + ": '" + raw + "' is not one of " + String.join(", ", choices)
                    + "; the default is in use");
        }
    }

    /** The first of these requirements a player does not meet, or null. */
    public static Requirement unmet(Player player, List<Requirement> requirements) {
        for (Requirement requirement : requirements) {
            double value = Papi.number(player, requirement.placeholder());
            if (Double.isNaN(value) || value < requirement.min()) {
                return requirement;
            }
        }
        return null;
    }

    public Display display() {
        return parse(Display.class, "display.type", Display.BOSS_BAR);
    }

    public String bossBarColor() {
        return yaml().getString("display.boss-bar.color", "yellow");
    }

    public String bossBarOverlay() {
        return yaml().getString("display.boss-bar.overlay", "progress");
    }

    public boolean displayOnlyInContestWorlds() {
        return yaml().getBoolean("display.only-in-contest-worlds", true);
    }

    /** Play a sound from {@code sounds.<key>}: {@code "entity.player.levelup 1.0 1.2"}, or {@code ""} for none. */
    public void playSound(Player player, String key) {
        String raw = yaml().getString("sounds." + key, "");
        if (raw == null || raw.isBlank()) {
            return;
        }
        String[] parts = raw.trim().split("\\s+");
        String sound = parts[0].toLowerCase(Locale.ROOT);
        if (!sound.contains(".") && !sound.contains(":")) {
            sound = sound.replace('_', '.');          // ENTITY_PLAYER_LEVELUP → entity.player.levelup
        }
        float volume = parts.length > 1 ? parseFloat(parts[1], 1f) : 1f;
        float pitch = parts.length > 2 ? parseFloat(parts[2], 1f) : 1f;
        Location at = player.getLocation();
        player.playSound(at, sound, volume, pitch);
    }

    /** Whether rewards are given straight away to online players instead of waiting in {@code /contests}. */
    public boolean autoClaim() {
        return yaml().getBoolean("rewards.auto-claim", false);
    }

    /** Whether players who join are told of rewards waiting for them. */
    public boolean remindOnJoin() {
        return yaml().getBoolean("rewards.remind-on-join", false);
    }

    /** Empty inventory slots needed to claim a reward; 0 for no check. */
    public int freeSlotsToClaim() {
        return Math.clamp(yaml().getInt("rewards.free-slots", 0), 0, 36);
    }

    /** Days contest results are kept for /contests history; 0 keeps them all. */
    public int historyDays() {
        return Math.max(0, yaml().getInt("history.keep-days", 0));
    }

    public ConfigurationSection storage() {
        return yaml().getConfigurationSection("storage");
    }

    public int leaderboardRefreshSeconds() {
        return Math.max(30, yaml().getInt("leaderboards.refresh-seconds", 300));
    }

    public int leaderboardSize() {
        return Math.clamp(yaml().getInt("leaderboards.size", 10), 1, 100);
    }

    private long duration(String path, long fallback) {
        return Durations.parseMillis(yaml().getString(path), fallback);
    }

    private List<Long> durations(String path) {
        List<Long> out = new ArrayList<>();
        for (String raw : yaml().getStringList(path)) {
            long millis = Durations.parseMillis(raw, -1L);
            if (millis > 0) {
                out.add(millis);
            }
        }
        return out;
    }

    private <E extends Enum<E>> E parse(Class<E> type, String path, E fallback) {
        String raw = yaml().getString(path);
        if (raw == null) {
            return fallback;
        }
        try {
            return Enum.valueOf(type, raw.trim().toUpperCase(Locale.ROOT).replace('-', '_'));
        } catch (IllegalArgumentException unknown) {
            return fallback;
        }
    }

    private static float parseFloat(String raw, float fallback) {
        try {
            return Float.parseFloat(raw);
        } catch (NumberFormatException notANumber) {
            return fallback;
        }
    }

    /** Whether a world name matches any of these patterns ({@code *} is a wildcard, case-insensitive). */
    public static boolean worldMatches(String world, List<String> patterns) {
        for (String pattern : patterns) {
            String regex = "(?i)" + Pattern.quote(pattern).replace("*", "\\E.*\\Q");
            if (world.matches(regex)) {
                return true;
            }
        }
        return false;
    }
}
