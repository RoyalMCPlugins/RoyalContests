package com.mystipixel.royalcontests.contest;

import com.mystipixel.royalcontests.config.Settings;
import com.mystipixel.royalcontests.crop.CropType;
import org.bukkit.Material;

import java.util.List;
import java.util.Map;

/**
 * The settings a contest runs under, copied when it is announced. A reload in the middle of a contest
 * changes the next one, never the scores, brackets or rewards of this one.
 *
 * @param brackets as brackets.yml has them, with {@code boost} already in
 * @param crops crop id -> crop, for this contest's crops only
 */
public record Rules(Settings.Scoring scoring, String placeholder, long maxPlaceholderGain, int maxBreaksPerSecond,
                    boolean countRegenZones, boolean disableBoneMeal, boolean lockIn, int minimumScore,
                    List<Settings.Requirement> requirements, List<Bracket> brackets, Map<String, CropType> crops,
                    Boost boost) {

    public Rules {
        requirements = List.copyOf(requirements);
        brackets = List.copyOf(boost.apply(brackets));
        crops = Map.copyOf(crops);
    }

    /** The contest crop a block belongs to, or null. */
    public CropType cropOf(Material block) {
        for (CropType crop : crops.values()) {
            if (crop.blocks().contains(block)) {
                return crop;
            }
        }
        return null;
    }
}
