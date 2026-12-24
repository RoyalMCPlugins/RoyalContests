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

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Medal balances and what they buy. The database decides whether a player has enough, so two purchases at
 * once, or on two servers, never spend the same medal.
 */
public final class MedalService {

    private final Plugin plugin;
    private final Database database;
    private final StatsCache cache;
    private final SkyblockProfiles profiles;
    private final RewardService rewards;
    private final Lang lang;
    // players with a purchase on its way, so a double-click buys once
    private final Set<UUID> buying = new HashSet<>();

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

    public CompletableFuture<Boolean> take(UUID player, Medals price) {
        return change(player, price.negated());
    }

    public CompletableFuture<Boolean> give(UUID player, Medals prize) {
        return change(player, prize);
    }

    private CompletableFuture<Boolean> change(UUID player, Medals by) {
        CompletableFuture<Boolean> done = new CompletableFuture<>();
        UUID profile = profiles.active(player);
        if (Bukkit.getPlayer(player) == null || profile == null && profiles.present()) {
            done.complete(false);
            return done;
        }
        database.changeMedals(player, profile, by).whenComplete((changed, error) -> onMain(() -> {
            cache.invalidate(player);
            done.complete(error == null && Boolean.TRUE.equals(changed));
        }));
        return done;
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
            buying.remove(id);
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
