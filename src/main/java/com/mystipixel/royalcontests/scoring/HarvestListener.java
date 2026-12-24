package com.mystipixel.royalcontests.scoring;

import com.mystipixel.royalcontests.contest.Contest;
import com.mystipixel.royalcontests.contest.ContestService;
import com.mystipixel.royalcontests.contest.Participant;
import com.mystipixel.royalcontests.contest.Rules;
import com.mystipixel.royalcontests.crop.CropRegistry;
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

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Decides whether a broken block counts, for every scoring mode. It counts only if a contest is running
 * in this world for this crop, the crop is fully grown (if it has an age), no player placed it (for
 * {@code natural-only} crops), the player is in survival or adventure, and it isn't in a RoyalRegen zone
 * (unless {@code scoring.count-regen-zones} is on).
 *
 * <p>Points: {@code blocks} per block, {@code drops} per crop item dropped (so Fortune counts),
 * {@code placeholder} from a collection plugin.
 */
public final class HarvestListener implements Listener {

    // a break waiting for its drops, in drops mode; keyed by block position
    private record PendingDrops(Participant entry, CropType crop, int stackedAbove) {
    }

    // the world too: Garden worlds share coordinates
    private record BlockKey(UUID world, int x, int y, int z) {
        static BlockKey of(Block block) {
            return new BlockKey(block.getWorld().getUID(), block.getX(), block.getY(), block.getZ());
        }
    }

    private final CropRegistry crops;
    private final PlacedBlocks placed;
    private final ContestService contests;
    private final RegenZones regenZones;
    private final Map<BlockKey, PendingDrops> pending = new HashMap<>();

    public HarvestListener(CropRegistry crops, PlacedBlocks placed, ContestService contests,
                           RegenZones regenZones) {
        this.crops = crops;
        this.placed = placed;
        this.contests = contests;
        this.regenZones = regenZones;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        Block block = event.getBlock();
        // Whatever happens next, this position no longer holds a placed block.
        boolean wasPlaced = crops.tracksPlacement(block.getType()) && placed.unmark(block);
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
                if (entry != null && baseCounts) {
                    pending.put(BlockKey.of(block), new PendingDrops(entry, crop, stacked));
                } else if (entry != null) {
                    entry.add(stacked);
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
     * Drops mode: count what actually dropped. Runs at {@code MONITOR}, so a plugin that pockets drops
     * earlier (auto-pickup, sacks) leaves nothing to count; use placeholder scoring with those.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDrops(BlockDropItemEvent event) {
        PendingDrops drops = pending.remove(BlockKey.of(event.getBlock()));
        if (drops == null) {
            return;
        }
        long count = 0;
        for (Item item : event.getItems()) {
            ItemStack stack = item.getItemStack();
            if (drops.crop().drops().contains(stack.getType())) {
                count += stack.getAmount();
            }
        }
        // The column above falls as physics drops, which fire no event of their own: count one each.
        drops.entry().add(count + drops.stackedAbove());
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

    /** Forget breaks whose drops never came (creative, cancelled drops), so the map cannot grow. */
    public void clearStale() {
        pending.clear();
    }
}
