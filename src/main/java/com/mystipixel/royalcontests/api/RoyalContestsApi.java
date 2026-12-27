package com.mystipixel.royalcontests.api;

import com.mystipixel.royalcontests.contest.Contest;
import com.mystipixel.royalcontests.contest.ContestService;
import com.mystipixel.royalcontests.contest.Participant;
import com.mystipixel.royalcontests.medal.MedalService;
import com.mystipixel.royalcontests.medal.Medals;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * What other plugins can ask RoyalContests. Every method answers "nothing" while RoyalContests is not enabled.
 *
 * <p>Medals belong to a player, or with RoyalSkyblock to the profile the player is on. While that profile is loading
 * the player has none, and none can be taken or given.
 */
public final class RoyalContestsApi {

    private static volatile ContestService contests;
    private static volatile MedalService medals;

    private RoyalContestsApi() {
    }

    /** For RoyalContests itself. */
    public static void provide(ContestService service, MedalService medalService) {
        contests = service;
        medals = medalService;
    }

    /** Whether several servers run these contests together ({@code network.shared-contests}). */
    public static boolean isShared() {
        return contests != null && contests.isShared();
    }

    /** Whether a contest is running. Main thread. */
    public static boolean isRunning() {
        ContestService service = contests;
        return service != null && service.state() == ContestService.State.RUNNING;
    }

    /** The running contest's crop ids; empty when none runs. Main thread. */
    public static List<String> runningCrops() {
        ContestService service = contests;
        Contest contest = service == null || !isRunning() ? null : service.contest();
        return contest == null ? List.of() : contest.crops();
    }

    /** The player's best score in the running contest; 0 when they are not in it. Main thread. */
    public static long score(UUID player) {
        Participant entry = bestEntry(player);
        return entry == null ? 0 : entry.score();
    }

    /**
     * The RoyalSkyblock profile the player competes on in the running contest, which may not be the one they are on
     * now. Null when they are not in it, and without RoyalSkyblock. Main thread.
     */
    public static UUID profile(UUID player) {
        Participant entry = bestEntry(player);
        return entry == null ? null : entry.profile();
    }

    private static Participant bestEntry(UUID player) {
        ContestService service = contests;
        Contest contest = service == null || !isRunning() ? null : service.contest();
        return contest == null ? null : contest.bestOf(player);
    }

    /**
     * How many of a medal an online player has. Answered from memory, so it can be a moment old. Main thread.
     *
     * @param medal {@code gold}, {@code silver} or {@code bronze}
     */
    public static int medals(UUID player, String medal) {
        MedalService service = medals;
        return service == null ? 0 : service.balance(player).get(medal);
    }

    /**
     * Take medals from an online player, for a price. Completes on the main thread with true once they are
     * taken, and with false when the player has too few, is offline or changing profile, or on an error.
     * Give what was bought only on true. Main thread.
     */
    public static CompletableFuture<Boolean> takeMedals(UUID player, int gold, int silver, int bronze) {
        MedalService service = medals;
        return service == null ? CompletableFuture.completedFuture(false)
                : service.take(player, price(gold, silver, bronze));
    }

    /** Give an online player medals. Completes on the main thread; false when it could not be done. Main thread. */
    public static CompletableFuture<Boolean> giveMedals(UUID player, int gold, int silver, int bronze) {
        MedalService service = medals;
        return service == null ? CompletableFuture.completedFuture(false)
                : service.give(player, price(gold, silver, bronze));
    }

    private static Medals price(int gold, int silver, int bronze) {
        if (gold < 0 || silver < 0 || bronze < 0) {
            throw new IllegalArgumentException("Negative medals: " + gold + ", " + silver + ", " + bronze);
        }
        return new Medals(gold, silver, bronze);
    }
}
