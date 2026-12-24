package com.mystipixel.royalcontests.contest;

import java.util.UUID;

/**
 * One player's entry for one crop in a running contest. Main-thread only.
 */
public final class Participant {

    private final UUID player;
    private final String name;
    private final String crop;
    // the RoyalSkyblock profile this entry belongs to; null without profiles
    private UUID profile;
    private long score;
    // the highest placeholder reading so far, or Long.MIN_VALUE when the next one is a new baseline
    private long highest = Long.MIN_VALUE;
    // when a break of theirs last passed every check, for placeholder scoring
    private long lastHarvest;
    private long secondStamp;
    private int breaksThisSecond;
    private int refused;

    public Participant(UUID player, String name, String crop) {
        this(player, name, crop, null);
    }

    public Participant(UUID player, String name, String crop, UUID profile) {
        this.profile = profile;
        this.player = player;
        this.name = name;
        this.crop = crop;
    }

    public UUID player() {
        return player;
    }

    public String name() {
        return name;
    }

    public String crop() {
        return crop;
    }

    /** The profile this entry was made on, which its reward goes to; null without profiles. */
    public UUID profile() {
        return profile;
    }

    public void moveTo(UUID profile) {
        this.profile = profile;
    }

    public long score() {
        return score;
    }

    public void add(long points) {
        this.score += points;
    }

    public void setScore(long score) {
        this.score = Math.max(0, score);
    }

    /** Whether the next placeholder reading only sets a baseline, as the first one does. */
    public boolean needsBaseline() {
        return highest == Long.MIN_VALUE;
    }

    /**
     * Forget the readings so far, so the next one is a new baseline. For a profile switch, which swaps
     * in another profile's collection once that profile has loaded.
     */
    public void rebaseline() {
        highest = Long.MIN_VALUE;
    }

    /** A break of theirs counted just now. */
    public void harvested(long now) {
        lastHarvest = now;
    }

    /**
     * Whether a placeholder gain read now can come from breaks that count: one did within the last
     * {@code window} ms. Anything the collection gained otherwise came from another world, a RoyalRegen
     * zone or placed blocks.
     */
    public boolean harvesting(long now, long window) {
        return now - lastHarvest <= window;
    }

    /** A reading that adds nothing: the highest value moves up, the score stays. */
    public void skipTo(long value) {
        highest = Math.max(highest, value);
    }

    /**
     * Apply a valid placeholder reading. The first one, and the first after {@link #rebaseline}, is the
     * baseline; after that a reading adds only what it rose above the highest one so far. So a value
     * that dips (data not loaded yet after a relog, say) and comes back adds nothing, and nor does one
     * that grew by more than {@code maxGain} at once (0 = no limit), which is a swapped-in collection
     * rather than farming.
     *
     * @return false when a jump past {@code maxGain} was left out
     */
    public boolean reading(long value, long maxGain) {
        long previous = highest;
        if (previous == Long.MIN_VALUE) {
            highest = value;
            return true;
        }
        if (value <= previous) {
            return true;
        }
        highest = value;
        long gain = value - previous;
        if (maxGain > 0 && gain > maxGain) {
            return false;
        }
        score += gain;
        return true;
    }

    /** Count a break against the per-second limit; false (not scored) once the player is past it this second. */
    public boolean withinRate(int maxPerSecond, long now) {
        if (maxPerSecond <= 0) {
            return true;
        }
        long second = now / 1000;
        if (second != secondStamp) {
            secondStamp = second;
            breaksThisSecond = 0;
        }
        if (++breaksThisSecond <= maxPerSecond) {
            return true;
        }
        refused++;
        return false;
    }

    /** Breaks the per-second limit left out. */
    public int refused() {
        return refused;
    }
}
