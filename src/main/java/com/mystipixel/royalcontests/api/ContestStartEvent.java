package com.mystipixel.royalcontests.api;

import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

import java.util.List;

/** A contest has begun and breaks count from now on. Also fired when one carries on after a crash. */
public final class ContestStartEvent extends Event {

    private static final HandlerList HANDLERS = new HandlerList();

    private final String contestId;
    private final String eventId;
    private final List<String> crops;
    private final long endsAt;

    public ContestStartEvent(String contestId, String eventId, List<String> crops, long endsAt) {
        this.contestId = contestId;
        this.eventId = eventId;
        this.crops = List.copyOf(crops);
        this.endsAt = endsAt;
    }

    /** Unique on this server; the same id is in {@link ContestEndEvent}. */
    public String getContestId() {
        return contestId;
    }

    /** The event's id in events.yml. */
    public String getEventId() {
        return eventId;
    }

    /** Crop ids from crops.yml. */
    public List<String> getCrops() {
        return crops;
    }

    /** Epoch milliseconds. */
    public long getEndsAt() {
        return endsAt;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
