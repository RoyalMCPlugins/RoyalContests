package com.mystipixel.royalcontests.storage;

import com.mystipixel.royalcontests.config.Lang;
import com.mystipixel.royalcontests.config.Settings;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.Plugin;

/** Tells players who join that rewards are waiting for them, when {@code rewards.remind-on-join} is on. */
public final class RewardReminder implements Listener {

    // long enough for their rewards and RoyalSkyblock profile to load
    private static final long DELAY_TICKS = 100L;

    private final Plugin plugin;
    private final Settings settings;
    private final Lang lang;
    private final StatsCache cache;

    public RewardReminder(Plugin plugin, Settings settings, Lang lang, StatsCache cache) {
        this.plugin = plugin;
        this.settings = settings;
        this.lang = lang;
        this.cache = cache;
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            int waiting = cache.unclaimed(player.getUniqueId());
            if (player.isOnline() && waiting > 0 && settings.remindOnJoin()) {
                lang.send(player, "rewards-reminder", "%count%", String.valueOf(waiting));
            }
        }, DELAY_TICKS);
    }
}
