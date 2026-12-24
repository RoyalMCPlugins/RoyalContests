package com.mystipixel.royalcontests.medal;

import com.mystipixel.royalcontests.config.Lang;
import org.bukkit.configuration.ConfigurationSection;

import java.util.ArrayList;
import java.util.List;

/** An amount of each medal: a balance, a prize or a price. */
public record Medals(int gold, int silver, int bronze) {

    public static final Medals NONE = new Medals(0, 0, 0);

    private static final List<String> NAMES = List.of("gold", "silver", "bronze");
    private static final String ACTION = "[medals] ";

    /**
     * From a section with {@code gold}, {@code silver} and {@code bronze}, each optional; a missing section
     * is none.
     *
     * @throws IllegalArgumentException for a misspelt medal or an amount that isn't a whole number, so that a
     *                                  typo never makes something cheaper than it was meant to be
     */
    public static Medals read(ConfigurationSection parent, String key) {
        if (!parent.contains(key)) {
            return NONE;
        }
        ConfigurationSection section = parent.getConfigurationSection(key);
        if (section == null) {
            throw new IllegalArgumentException(key + " needs gold, silver or bronze below it");
        }
        for (String name : section.getKeys(false)) {
            if (!NAMES.contains(name)) {
                throw new IllegalArgumentException(key + "." + name + " is not gold, silver or bronze");
            }
            if (!section.isInt(name) || section.getInt(name) < 0) {
                throw new IllegalArgumentException(key + "." + name + ": '" + section.get(name) + "' is not a whole number");
            }
        }
        return new Medals(section.getInt("gold"), section.getInt("silver"), section.getInt("bronze"));
    }

    /** As an action of a stored reward. */
    public String action() {
        return ACTION + gold + " " + silver + " " + bronze;
    }

    public static boolean isAction(String action) {
        return action.startsWith(ACTION);
    }

    /** The medals among a stored reward's actions. */
    public static Medals in(List<String> actions) {
        for (String action : actions) {
            if (isAction(action)) {
                String[] parts = action.substring(ACTION.length()).trim().split(" ");
                return new Medals(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]), Integer.parseInt(parts[2]));
            }
        }
        return NONE;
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
