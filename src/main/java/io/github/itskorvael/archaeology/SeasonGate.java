package io.github.itskorvael.archaeology;

import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;

import java.lang.reflect.Method;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Logger;

/**
 * Reads the current season from a PlaceholderAPI placeholder (for example the one RealisticSeasons provides), so there
 * is no compile-time link to any season plugin. If PlaceholderAPI is missing or the placeholder does not resolve, the
 * gate stays open and says so once in the log: nests then simply spawn year-round.
 */
final class SeasonGate {
    private final Logger log;
    private boolean warned;
    private String forced;

    SeasonGate(Logger log) {
        this.log = log;
    }

    /** Test hook: pretend it is this season (null to read the placeholder again). */
    void forceSeason(String season) {
        forced = season == null ? null : season.toLowerCase(Locale.ROOT);
    }

    /** Removes colour and format codes (&d, &l, §6 and so on), trims, and lower-cases: "&d&lSpring" becomes "spring". */
    static String clean(String text) {
        return text.replaceAll("[§&][0-9a-fk-orA-FK-OR]", "").trim().toLowerCase(Locale.ROOT);
    }

    /** The placeholder with {world} replaced by the world's name (RealisticSeasons keeps one season per world). */
    static String fill(String placeholder, String world) {
        return placeholder.replace("{world}", world);
    }

    /**
     * The current season text of a world in lower case, or null when seasons are off, can't be read, or the season
     * plugin says its cycle is off for that world (then nothing is held back).
     */
    String current(NestSettings s, String world) {
        if (!s.seasonsEnabled) {
            return null;
        }
        String text = forced != null ? forced : resolve(fill(s.seasonPlaceholder, world));
        if (text == null || text.contains("disabled") || text.contains("restore")) {
            return null;
        }
        return text;
    }

    /** May a nest be placed now? Open when seasons are off or unreadable. */
    boolean allows(NestSettings s, String world) {
        String text = current(s, world);
        if (text == null) {
            return true;
        }
        for (String allowed : s.seasonsAllowed) {
            if (text.contains(allowed)) {
                return true;
            }
        }
        return false;
    }

    /** The factor on the egg chance right now (1 when seasons are off, unreadable or the season has no entry). */
    double eggMultiplier(NestSettings s, String world) {
        String text = current(s, world);
        if (text == null) {
            return 1.0;
        }
        for (Map.Entry<String, Double> e : s.seasonEggMultiplier.entrySet()) {
            if (text.contains(e.getKey())) {
                return e.getValue();
            }
        }
        return 1.0;
    }

    /** Is it a season in which unbrushed nests wash away? */
    boolean washAway(NestSettings s, String world) {
        String text = current(s, world);
        if (text == null) {
            return false;
        }
        for (String w : s.seasonWashAway) {
            if (text.contains(w)) {
                return true;
            }
        }
        return false;
    }

    /** The placeholder's value in lower case with colour codes removed, or null when it can't be read. */
    String resolve(String placeholder) {
        if (!Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")) {
            warnOnce("nests.seasons is on but PlaceholderAPI is not installed, so seasons are ignored.");
            return null;
        }
        try {
            Class<?> api = Class.forName("me.clip.placeholderapi.PlaceholderAPI");
            Method m = api.getMethod("setPlaceholders", OfflinePlayer.class, String.class);
            String out = (String) m.invoke(null, null, placeholder);
            if (out == null || out.isBlank() || out.equals(placeholder)) {
                warnOnce("The placeholder '" + placeholder + "' did not resolve, so seasons are ignored. Check it with "
                        + "/papi parse me " + placeholder);
                return null;
            }
            return clean(out);
        } catch (ReflectiveOperationException e) {
            warnOnce("Could not read the season from PlaceholderAPI: " + e);
            return null;
        }
    }

    private void warnOnce(String message) {
        if (!warned) {
            warned = true;
            log.warning(message);
        }
    }
}
