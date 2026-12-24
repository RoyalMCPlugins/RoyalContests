package com.mystipixel.royalcontests.medal;

import com.mystipixel.royalcontests.config.Lang;
import org.bukkit.configuration.ConfigurationSection;

import java.util.ArrayList;
import java.util.List;

/** An amount of each medal: a balance, a prize or a price. */
public record Medals(int gold, int silver, int bronze) {

    public static final Medals NONE = new Medals(0, 0, 0);

    /** From a section with {@code gold}, {@code silver} and {@code bronze}, each optional; null is none. */
    public static Medals read(ConfigurationSection section) {
        return section == null ? NONE : new Medals(Math.max(0, section.getInt("gold")),
                Math.max(0, section.getInt("silver")), Math.max(0, section.getInt("bronze")));
    }

    public boolean isNone() {
        return gold == 0 && silver == 0 && bronze == 0;
    }

    public boolean covers(Medals price) {
        return gold >= price.gold && silver >= price.silver && bronze >= price.bronze;
    }

    /** Each amount multiplied and rounded; at least one stays of a medal that was there. */
    public Medals times(double factor) {
        return factor == 1.0 ? this : new Medals(times(gold, factor), times(silver, factor), times(bronze, factor));
    }

    private static int times(int amount, double factor) {
        return amount == 0 ? 0 : (int) Math.min(1_000_000, Math.max(1, Math.round(amount * factor)));
    }

    public Medals negated() {
        return new Medals(-gold, -silver, -bronze);
    }

    /** As stored with a reward: {@code "1 0 2"}, gold first. */
    public String store() {
        return gold + " " + silver + " " + bronze;
    }

    /** Reads {@link #store()}; anything else is none. */
    public static Medals parse(String stored) {
        String[] parts = stored.trim().split(" ");
        try {
            return parts.length != 3 ? NONE
                    : new Medals(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]), Integer.parseInt(parts[2]));
        } catch (NumberFormatException notMedals) {
            return NONE;
        }
    }

    /** For players: only the medals there are, or the word for none. */
    public String describe(Lang lang) {
        List<String> parts = new ArrayList<>();
        if (gold > 0) {
            parts.add(lang.raw("medals-gold", "%amount%", String.valueOf(gold)));
        }
        if (silver > 0) {
            parts.add(lang.raw("medals-silver", "%amount%", String.valueOf(silver)));
        }
        if (bronze > 0) {
            parts.add(lang.raw("medals-bronze", "%amount%", String.valueOf(bronze)));
        }
        return parts.isEmpty() ? lang.raw("none") : String.join(lang.raw("medals-separator"), parts);
    }

    public int get(String medal) {
        return switch (medal) {
            case "gold" -> gold;
            case "silver" -> silver;
            case "bronze" -> bronze;
            default -> throw new IllegalArgumentException("Not gold, silver or bronze: " + medal);
        };
    }
}
