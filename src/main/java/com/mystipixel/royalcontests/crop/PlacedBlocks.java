package com.mystipixel.royalcontests.crop;

import org.bukkit.Chunk;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.Directional;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockGrowEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * Remembers which {@code natural-only} crop blocks a player placed, so they never score.
 *
 * <p>Marks live in each chunk's persistent data, so they survive restarts and unload with the chunk.
 * Growth clears a stale mark, and pistons carry marks with the blocks they move.
 */
public final class PlacedBlocks implements Listener {

    private final NamespacedKey key;
    private final Predicate<Material> tracked;

    /** @param tracked whether any crop cares that a player placed this block */
    public PlacedBlocks(Plugin plugin, Predicate<Material> tracked) {
        this.key = new NamespacedKey(plugin, "placed");
        this.tracked = tracked;
    }

    private static int pack(Block block) {
        return ((block.getY() + 4096) << 8) | ((block.getX() & 15) << 4) | (block.getZ() & 15);
    }

    public boolean isPlaced(Block block) {
        int[] marks = block.getChunk().getPersistentDataContainer().get(key, PersistentDataType.INTEGER_ARRAY);
        if (marks == null) {
            return false;
        }
        int packed = pack(block);
        for (int mark : marks) {
            if (mark == packed) {
                return true;
            }
        }
        return false;
    }

    public void mark(Block block) {
        PersistentDataContainer pdc = block.getChunk().getPersistentDataContainer();
        int[] marks = pdc.getOrDefault(key, PersistentDataType.INTEGER_ARRAY, new int[0]);
        int packed = pack(block);
        for (int mark : marks) {
            if (mark == packed) {
                return;
            }
        }
        int[] grown = new int[marks.length + 1];
        System.arraycopy(marks, 0, grown, 0, marks.length);
        grown[marks.length] = packed;
        pdc.set(key, PersistentDataType.INTEGER_ARRAY, grown);
    }

    /** Clears the mark; true if the block was marked as placed. Reads the chunk's marks once. */
    public boolean unmark(Block block) {
        Chunk chunk = block.getChunk();
        PersistentDataContainer pdc = chunk.getPersistentDataContainer();
        int[] marks = pdc.get(key, PersistentDataType.INTEGER_ARRAY);
        if (marks == null) {
            return false;
        }
        int packed = pack(block);
        int kept = 0;
        int[] out = new int[marks.length];
        for (int mark : marks) {
            if (mark != packed) {
                out[kept++] = mark;
            }
        }
        if (kept == marks.length) {
            return false;
        }
        if (kept == 0) {
            pdc.remove(key);
        } else {
            int[] trimmed = new int[kept];
            System.arraycopy(out, 0, trimmed, 0, kept);
            pdc.set(key, PersistentDataType.INTEGER_ARRAY, trimmed);
        }
        return true;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        Block block = event.getBlockPlaced();
        if (tracked.test(block.getType())) {
            mark(block);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onGrow(BlockGrowEvent event) {
        // fires for every crop on the server; only a tracked block can carry a mark that matters
        if (tracked.test(event.getNewState().getType())) {
            unmark(event.getBlock());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent event) {
        carry(event.getBlocks(), facing(event.getBlock()));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent event) {
        BlockFace facing = facing(event.getBlock());
        carry(event.getBlocks(), facing == null ? null : facing.getOppositeFace());
    }

    private static BlockFace facing(Block piston) {
        return piston.getBlockData() instanceof Directional directional ? directional.getFacing() : null;
    }

    // clear every mark first, then set them one step along: moved blocks can land on each other's old spots
    private void carry(List<Block> moved, BlockFace direction) {
        if (direction == null) {
            return;
        }
        List<Block> marked = new ArrayList<>();
        for (Block block : moved) {
            if (isPlaced(block)) {
                marked.add(block);
            }
        }
        for (Block block : marked) {
            unmark(block);
        }
        for (Block block : marked) {
            mark(block.getRelative(direction));
        }
    }
}
