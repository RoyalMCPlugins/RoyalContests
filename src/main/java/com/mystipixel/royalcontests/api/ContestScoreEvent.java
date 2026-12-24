package com.mystipixel.royalcontests.api;

import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/**
 * A player is about to score in the running contest. Change the points for a booster, or cancel to give none.
 * Fired once per break that counts, or in placeholder scoring once a second while the collection grows, so
 * keep listeners light.
 */
public final class ContestScoreEvent extends Event implements Cancellable {

    private static final HandlerList HANDLERS = new HandlerList();

    private final Player player;
    private final String crop;
    private final long score;
    private long points;
    private boolean cancelled;

    public ContestScoreEvent(Player player, String crop, long score, long points) {
        this.player = player;
        this.crop = crop;
        this.score = score;
        this.points = points;
    }

    public Player getPlayer() {
        return player;
    }

    /** Crop id from crops.yml. */
    public String getCrop() {
        return crop;
    }

    /** Their score in this crop before these points. */
    public long getScore() {
        return score;
    }

    public long getPoints() {
        return points;
    }

    /** Below zero counts as zero. */
    public void setPoints(long points) {
        this.points = Math.max(0, points);
    }

    @Override
    public boolean isCancelled() {
        return cancelled;
    }

    @Override
    public void setCancelled(boolean cancelled) {
        this.cancelled = cancelled;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
