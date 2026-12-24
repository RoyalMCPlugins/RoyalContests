package com.mystipixel.royalcontests.hook;

import com.mystipixel.royalcommon.hooks.MayorsModifiers;
import com.mystipixel.royalcontests.contest.Boost;

import java.util.logging.Logger;

/**
 * The sitting mayor's contest perks, from RoyalMayors: more contests, more medals, wider brackets. They only
 * ever add; without RoyalMayors, or without such a perk, nothing changes. Main thread.
 */
public final class MayorPerks {

    public static final String FREQUENCY = "contest_frequency";
    public static final String MEDALS = "contest_medals";
    public static final String BRACKETS = "contest_brackets";
    private static final double MOST = 10;

    private final MayorsModifiers mayors;
    private boolean known;
    private int frequency = 1;
    private Boost boost = Boost.NONE;

    public MayorPerks(Logger logger) {
        this.mayors = new MayorsModifiers(logger);
    }

    /**
     * Ask RoyalMayors again. True when the number of contests changed while players were waiting; not for the
     * first answer after a start, when the perk may have been there all along.
     */
    public boolean refresh() {
        int before = frequency;
        boolean first = !known && mayors.isActive();
        known |= first;
        frequency = (int) Math.round(read(FREQUENCY));
        boost = new Boost(read(BRACKETS), read(MEDALS));
        return frequency != before && !first;
    }

    private double read(String key) {
        return MayorsModifiers.clamp(mayors.serverMultiplier(key), 1, MOST);
    }

    /** How many contests run where the schedule has one. */
    public int frequency() {
        return frequency;
    }

    public Boost boost() {
        return boost;
    }
}
