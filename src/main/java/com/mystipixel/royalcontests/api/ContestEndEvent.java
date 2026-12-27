package com.mystipixel.royalcontests.api;

import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

import java.util.List;
import java.util.UUID;

/**
 * A contest has ended with results. Not fired for a cancelled one. The results are being saved: a reward may
 * not be claimable yet. Can fire while the server is stopping, when a running contest is paid out.
 *
 * <p>When servers share contests ({@link RoyalContestsApi#isShared()}), it fires on each of them with the same results.
 */
public final class ContestEndEvent extends Event {

    /**
     * One player's result in one crop.
     *
     * @param position 1 is best; 0 for a player below the minimum score
     * @param ranked   players in this crop's ranking
     * @param bracket  bracket id from brackets.yml, or null
     * @param profile  the RoyalSkyblock profile they competed on; null without RoyalSkyblock
     */
    public record Placement(UUID player, String playerName, String crop, long score, int position, int ranked,
                            String bracket, UUID profile) {

        public Placement(UUID player, String playerName, String crop, long score, int position, int ranked,
                         String bracket) {
            this(player, playerName, crop, score, position, ranked, bracket, null);
        }
    }

    private static final HandlerList HANDLERS = new HandlerList();

    private final String contestId;
    private final String eventId;
    private final List<Placement> results;

    public ContestEndEvent(String contestId, String eventId, List<Placement> results) {
        this.contestId = contestId;
        this.eventId = eventId;
        this.results = List.copyOf(results);
    }

    public String getContestId() {
        return contestId;
    }

    /** The event's id in events.yml. */
    public String getEventId() {
        return eventId;
    }

    /** Crop by crop, best first. */
    public List<Placement> getResults() {
        return results;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
