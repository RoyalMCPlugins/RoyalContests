package com.mystipixel.royalcontests.scoring;

import com.mystipixel.royalcontests.contest.Contest;
import com.mystipixel.royalcontests.contest.ContestService;
import com.mystipixel.royalcontests.contest.Participant;
import com.mystipixel.royalcontests.contest.Rules;
import com.mystipixel.royalcontests.crop.CropType;
import com.mystipixel.royalcontests.crop.PlacedBlocks;
import com.mystipixel.royalcontests.hook.RegenZones;
import org.bukkit.GameMode;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.Ageable;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockDropItemEvent;
import org.bukkit.event.block.BlockFertilizeEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Decides whether a broken block counts, for every scoring mode. It counts only if a contest is running
 * in this world for this crop, the crop is fully grown (if it has an age), no player placed it (for
 * {@code natural-only} crops), the player is in survival or adventure, and it isn't in a RoyalRegen zone
 * (unless {@code scoring.count-regen-zones} is on).
 *
 * <p>Points: {@code blocks} per block, {@code drops} per crop item dropped (so Fortune counts), also
 * when a plugin puts the drops straight into an inventory or a sack,
 * {@code placeholder} from a collection plugin.
 */
public final class HarvestListener implements Listener {

    // a break waiting for its drops, in drops mode; keyed by block position
    private static final class PendingDrops {
        private final Participant entry;
        private final CropType crop;
        private final int stackedAbove;
        // the most crop items seen among the drops so far
        private long most;

        PendingDrops(Participant entry, CropType crop, int stackedAbove) {
            this.entry = entry;
            this.crop = crop;
            this.stackedAbove = stackedAbove;
        }
    }

    // the world too: Garden worlds share coordinates
    private record BlockKey(UUID world, int x, int y, int z) {
        static BlockKey of(Block block) {
            return new BlockKey(block.getWorld().getUID(), block.getX(), block.getY(), block.getZ());
        }
    }

    private final PlacedBlocks placed;
    private final ContestService contests;
    private final RegenZones regenZones;
    private final Map<BlockKey, PendingDrops> pending = new HashMap<>();

    public HarvestListener(PlacedBlocks placed, ContestService contests,
                           RegenZones regenZones) {
        this.placed = placed;
        this.contests = contests;
        this.regenZones = regenZones;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        Block block = event.getBlock();
        // Whatever happens next, this position no longer holds a placed block.
        boolean wasPlaced = contests.tracksPlacement(block.getType()) && placed.unmark(block);
        Contest contest = contests.contest();
        if (contests.state() != ContestService.State.RUNNING || contest == null) {
            return;
        }
        Rules rules = contest.rules();
        CropType crop = rules.cropOf(block.getType());
        if (crop == null || !contest.counts(block.getWorld().getName())) {
            return;
        }
        // a player may have placed the base of a column, but not what grew on it
        boolean baseCounts = !crop.naturalOnly() || !wasPlaced;
        if (!baseCounts && !crop.stacked()) {
            return;
        }
        Player player = event.getPlayer();
        if (player.getGameMode() == GameMode.CREATIVE || player.getGameMode() == GameMode.SPECTATOR) {
            return;
        }
        if (crop.requireRipe() && block.getBlockData() instanceof Ageable ageable
                && ageable.getAge() < ageable.getMaximumAge()) {
            return;
        }
        if (inUncountedRegenZone(rules.countRegenZones(), block)) {
            return;
        }
        int stacked = crop.stacked() ? countStackedAbove(block, crop) : 0;
        int blocks = (baseCounts ? 1 : 0) + stacked;
        if (blocks == 0) {
            return;
        }

        switch (rules.scoring()) {
            case BLOCKS -> contests.score(player, crop, (long) crop.points() * blocks);
            case PLACEHOLDER -> contests.score(player, crop, 0);
            case DROPS -> {
                Participant entry = contests.score(player, crop, 0);
                if (entry != null && baseCounts && !event.isDropItems()) {
                    // no drop event will come: a plugin hands the drops over itself
                    long own = cropItems(crop, block.getDrops(player.getInventory().getItemInMainHand(), player));
                    contests.award(player, entry, own + stacked);
                } else if (entry != null && baseCounts) {
                    pending.put(BlockKey.of(block), new PendingDrops(entry, crop, stacked));
                } else if (entry != null) {
                    contests.award(player, entry, stacked);
                }
            }
        }
    }

    // last of the checks, so the zone lookup runs once per break that would otherwise count
    boolean inUncountedRegenZone(boolean countZones, Block block) {
        return !countZones && regenZones.contains(block);
    }

    // sugar cane and cactus break as a column, and only the bottom block fires a break event
    private int countStackedAbove(Block block, CropType crop) {
        int count = 0;
        Block above = block.getRelative(BlockFace.UP);
        for (int height = 0; height < 32 && crop.blocks().contains(above.getType()); height++) {
            if (!placed.unmark(above) || !crop.naturalOnly()) {
                count++;
            }
            above = above.getRelative(BlockFace.UP);
        }
        return count;
    }

    /**
     * Drops mode: count what the block dropped. Asked at every priority, because plugins change the drops at
     * different ones: some add to them, and auto-pickup and sacks take them away, or cancel the event once they
     * have handed them over. The most there ever was is what the player got.
     */
    public void listenForDrops(Plugin owner, PluginManager plugins) {
        for (EventPriority priority : EventPriority.values()) {
            plugins.registerEvent(BlockDropItemEvent.class, this, priority, (listener, event) -> {
                if (event instanceof BlockDropItemEvent drop) {
                    onDrops(drop, priority == EventPriority.MONITOR);
                }
            }, owner, false);
        }
    }

    private void onDrops(BlockDropItemEvent event, boolean last) {
        if (pending.isEmpty()) {
            return;
        }
        BlockKey key = BlockKey.of(event.getBlock());
        PendingDrops drops = pending.get(key);
        if (drops == null) {
            return;
        }
        drops.most = Math.max(drops.most, cropItems(drops.crop, event.getItems().stream().map(Item::getItemStack).toList()));
        if (last) {
            pending.remove(key);
            // The column above falls as physics drops, which fire no event of their own: count one each.
            contests.award(event.getPlayer(), drops.entry, drops.most + drops.stackedAbove);
        }
    }

    static long cropItems(CropType crop, Collection<ItemStack> items) {
        long count = 0;
        for (ItemStack stack : items) {
            if (crop.drops().contains(stack.getType())) {
                count += stack.getAmount();
            }
        }
        return count;
    }

    /** Bone meal can be switched off in contest worlds while a contest runs. */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onFertilize(BlockFertilizeEvent event) {
        Contest contest = contests.contest();
        if (contest != null && contests.state() == ContestService.State.RUNNING && contest.rules().disableBoneMeal()
                && contest.counts(event.getBlock().getWorld().getName())) {
            event.setCancelled(true);
        }
    }

    /** Forget breaks whose drops never came (creative, say), so the map cannot grow. */
    public void clearStale() {
        pending.clear();
    }
}
