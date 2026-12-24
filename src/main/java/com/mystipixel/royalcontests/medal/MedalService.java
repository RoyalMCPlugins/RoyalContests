package com.mystipixel.royalcontests.medal;

import com.mystipixel.royalcontests.config.Lang;
import com.mystipixel.royalcontests.hook.SkyblockProfiles;
import com.mystipixel.royalcontests.storage.Database;
import com.mystipixel.royalcontests.storage.Records.PendingReward;
import com.mystipixel.royalcontests.storage.RewardService;
import com.mystipixel.royalcontests.storage.StatsCache;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Medal balances and what they buy. The database decides whether a player has enough, so two purchases at
 * once, or on two servers, never spend the same medal.
 */
public final class MedalService {

    private static final long CLICK_TICKS = 10L;

    private final Plugin plugin;
    private final Database database;
    private final StatsCache cache;
    private final SkyblockProfiles profiles;
    private final RewardService rewards;
    private final Lang lang;
    // players with a purchase on its way, so a double-click buys once
    private final Set<UUID> buying = new HashSet<>();
    private final List<Take> open = new ArrayList<>();

    public MedalService(Plugin plugin, Database database, StatsCache cache, SkyblockProfiles profiles,
                        RewardService rewards, Lang lang) {
        this.plugin = plugin;
        this.database = database;
        this.cache = cache;
        this.profiles = profiles;
        this.rewards = rewards;
        this.lang = lang;
    }

    /** Medals follow what happens to the profile they belong to. */
    public void moved(UUID player, UUID from, UUID toPlayer, UUID to) {
        database.moveMedals(player, from, toPlayer, to).thenRun(() -> onMain(() -> {
            cache.invalidate(player);
            cache.invalidate(toPlayer);
        }));
    }

    public void lost(UUID player, UUID profile) {
        database.loseMedals(player, profile).thenAccept(had -> {
            if (!had.isNone()) {
                plugin.getLogger().info("The contest medals of " + player + " went with their profile " + profile
                        + ": " + had.gold() + " gold, " + had.silver() + " silver, " + had.bronze() + " bronze.");
            }
            onMain(() -> cache.invalidate(player));
        });
    }

    /** An online player's medals, on the profile they are on. */
    public Medals balance(UUID player) {
        return cache.medals(player);
    }

    /** A price on its way out of the database; the caller has not been told yet. */
    private static final class Take {
        private final UUID player;
        private final UUID profile;
        private final Medals price;
        private final CompletableFuture<Boolean> done = new CompletableFuture<>();
        private volatile boolean taken;

        Take(UUID player, UUID profile, Medals price) {
            this.player = player;
            this.profile = profile;
            this.price = price;
        }
    }

    /** Take a price. When the player has left or changed profile by the time it is taken, it goes back. */
    public CompletableFuture<Boolean> take(UUID player, Medals price) {
        UUID profile = profiles.active(player);
        if (cannotChange(player, profile)) {
            return CompletableFuture.completedFuture(false);
        }
        Take take = new Take(player, profile, price);
        open.add(take);
        database.changeMedals(player, profile, price.negated()).whenComplete((changed, error) ->
                take.taken = error == null && Boolean.TRUE.equals(changed)).whenComplete((changed, error) -> onMain(() -> {
            open.remove(take);
            boolean ok = take.taken;
            if (ok && (Bukkit.getPlayer(player) == null || !Objects.equals(profile, profiles.active(player)))) {
                ok = false;
                database.refund(() -> List.of(new Database.MedalChange(player, profile, price)));
            }
            cache.invalidate(player);
            take.done.complete(ok);
        }));
        return take.done;
    }

    public CompletableFuture<Boolean> give(UUID player, Medals prize) {
        UUID profile = profiles.active(player);
        if (cannotChange(player, profile)) {
            return CompletableFuture.completedFuture(false);
        }
        CompletableFuture<Boolean> done = new CompletableFuture<>();
        database.changeMedals(player, profile, prize).whenComplete((changed, error) -> onMain(() -> {
            cache.invalidate(player);
            done.complete(error == null && Boolean.TRUE.equals(changed));
        }));
        return done;
    }

    private boolean cannotChange(UUID player, UUID profile) {
        return Bukkit.getPlayer(player) == null || profile == null && profiles.present();
    }

    /** Give back prices whose buyers will never hear that they were taken. Before the database closes. */
    public void shutdown() {
        List<Take> unanswered = List.copyOf(open);
        open.clear();
        if (unanswered.isEmpty()) {
            return;
        }
        database.refund(() -> unanswered.stream().filter(take -> take.taken)
                .map(take -> new Database.MedalChange(take.player, take.profile, take.price)).toList());
        unanswered.forEach(take -> take.done.complete(false));
    }

    /**
     * Buy from the shop. Taking the medals and storing what was bought is one transaction; it is then claimed
     * like a reward, and waits in the claim menu if that can't be finished now.
     */
    public void buy(Player player, Shop.Item item, Runnable done) {
        UUID id = player.getUniqueId();
        UUID profile = profiles.active(id);
        if (profile == null && profiles.present() || !buying.add(id)) {
            return;
        }
        PendingReward purchase = rewards.purchase(player, item, profile);
        database.buy(purchase, item.id(), item.price(), item.limit()).whenComplete((bought, error) -> onMain(() -> {
            // the second click of a double-click can come after the answer
            Bukkit.getScheduler().runTaskLater(plugin, () -> buying.remove(id), CLICK_TICKS);
            cache.invalidate(id);
            if (error != null) {
                lang.send(player, "shop-error");
            } else if (bought == Database.LIMIT_REACHED) {
                lang.send(player, "shop-limit", "%item%", item.name());
            } else if (bought == Database.TOO_FEW_MEDALS) {
                lang.send(player, "shop-too-few", "%item%", item.name());
            } else {
                rewards.claim(player, purchase.withId(bought), ok -> done.run());
                return;
            }
            done.run();
        }));
    }

    private void onMain(Runnable task) {
        if (plugin.isEnabled()) {
            Bukkit.getScheduler().runTask(plugin, task);
        }
    }
}
