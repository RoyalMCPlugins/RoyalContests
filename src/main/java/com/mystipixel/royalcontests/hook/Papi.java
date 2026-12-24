package com.mystipixel.royalcontests.hook;

import me.clip.placeholderapi.PlaceholderAPI;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * PlaceholderAPI, when installed. Every call goes through here behind an enabled check, so its classes
 * are only touched on a server that has it.
 */
public final class Papi {

    private static final Pattern UNRESOLVED = Pattern.compile("%[^%\\s]+%");
    private static final Pattern COLOR = Pattern.compile("(?i)[&\u00a7]#[0-9a-f]{6}|[&\u00a7][0-9a-fk-orx]");
    // digits with or without thousands separators, a decimal part and an exponent; then k/m/b/t when no word
    // follows, but not the m of "30m", which is as likely minutes
    private static final Pattern NUMBER = Pattern.compile("((?:(?<![\\p{L}\\d])-)?"
            + "(?:\\d{1,3}(?:,\\d{2,3})*,\\d{3}(?!\\d)|\\d{1,3}(?:[ '_\u00a0\u202f]\\d{3})+(?!\\d)|\\d+)"
            + "(?:\\.\\d+)?(?:[eE]\\d+)?)(?:((?<=\\.\\d{1,9})m|[kKMbBtT])(?![\\p{L}\\d]))?");
    private static final Pattern SEPARATORS = Pattern.compile("[, '_\u00a0\u202f]");

    private Papi() {
    }

    public static boolean available() {
        return Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI");
    }

    /** Fill placeholders, or return the text unchanged without PlaceholderAPI. */
    public static String apply(Player player, String text) {
        if (text == null || text.indexOf('%') < 0 || !available()) {
            return text;
        }
        try {
            return PlaceholderAPI.setPlaceholders(player, text);
        } catch (RuntimeException | LinkageError failed) {
            return text;
        }
    }

    /**
     * A placeholder read as a number: the first one in whatever it returns, so {@code "1,250"} and
     * {@code "Level 12"} both read sensibly. {@code NaN} if nothing numeric came back.
     */
    public static double number(Player player, String placeholder) {
        return readNumber(placeholder, apply(player, placeholder));
    }

    /**
     * The number in a resolved placeholder. {@code NaN} if PlaceholderAPI left a {@code %...%} token in
     * it, returned nothing, or returned no digits.
     */
    public static double readNumber(String placeholder, String value) {
        if (value == null || value.isBlank() || value.equals(placeholder) || UNRESOLVED.matcher(value).find()) {
            return Double.NaN;
        }
        return parseNumber(value);
    }

    /**
     * The first number in a string: {@code "1,250"}, {@code "Level 12"}, {@code "12 / 50"} (12) and
     * {@code "1.2k"} (1200). Colour codes are not digits. {@code NaN} if there is none.
     */
    public static double parseNumber(String value) {
        Matcher number = NUMBER.matcher(COLOR.matcher(value).replaceAll(""));
        if (!number.find()) {
            return Double.NaN;
        }
        double parsed;
        try {
            parsed = Double.parseDouble(SEPARATORS.matcher(number.group(1)).replaceAll(""));
        } catch (NumberFormatException notANumber) {
            return Double.NaN;
        }
        String unit = number.group(2);
        return unit == null ? parsed : parsed * switch (Character.toLowerCase(unit.charAt(0))) {
            case 'k' -> 1_000d;
            case 'm' -> 1_000_000d;
            case 'b' -> 1_000_000_000d;
            default -> 1_000_000_000_000d;
        };
    }
}
