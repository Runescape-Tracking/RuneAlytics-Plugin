package com.runealytics;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** One stored name per loot source, however the game spells it. No client dependencies. */
public final class BossNames {
    private BossNames() {}

    /** Prefix marking thieving/pickpocket sources; must pass through unchanged. */
    static final String PICKPOCKET_PREFIX = "Pickpocket: ";

    private static final Pattern COLOR_TAG_PATTERN =
            Pattern.compile("</?col[^>]*>", Pattern.CASE_INSENSITIVE);

    /**
     * Strips RuneScape chat-message colour markup (e.g. {@code <col=00ffff>...</col>})
     * that occasionally leaks into an NPC's display name for certain reflected /
     * phase-variant monsters.
     */
    public static String stripColorTags(String raw) {
        return raw == null ? null : COLOR_TAG_PATTERN.matcher(raw).replaceAll("");
    }

    /**
     * Only things the game itself calls by more than one name; everything else keeps
     * its own name, so new bosses need no entry. The first match wins.
     */
    private static final String[][] ALIASES = {
            {"corrupted (gauntlet|hunllef)", "Corrupted Gauntlet"},
            {"gauntlet|^crystalline hunllef$", "The Gauntlet"},
            {"chambers|^cox\\b", "Chambers of Xeric"},
            {"theatre|^tob\\b", "Theatre of Blood"},
            {"tombs|^toa\\b", "Tombs of Amascut"},
            {"phosani", "Phosani's Nightmare"},
            {"^(the )?nightmare$", "The Nightmare"},
            {"^(the )?leviathan\\b", "The Leviathan"},
            {"^(the )?whisperer\\b", "The Whisperer"},
            {"^(the )?hueycoatl\\b", "The Hueycoatl"},
            {"royal titan|eldric|branda", "Royal Titans"},
            {"moons of peril|(blue|blood|eclipse) moon|^lunar( chest)?$", "Moons of Peril"},
            {"colosseum|fortis", "Fortis Colosseum"},
            {"grotesque|^dusk$", "Grotesque Guardians"},
            {"smoke devil|thermonuclear", "Smoke Devil"},
            {"^kbd$", "King Black Dragon"},
            {"^crazy archaeologist$", "Crazy Archaeologist"},
            {"^loot chest$", "Wilderness Loot Chest"},
            {"^barrows", "Barrows"},
            {"wintertodt", "Wintertodt"},
            {"tempoross", "Tempoross"},
    };
    private static final Pattern[] ALIAS_PATTERNS = new Pattern[ALIASES.length];
    static {
        for (int i = 0; i < ALIASES.length; i++)
            ALIAS_PATTERNS[i] = Pattern.compile(ALIASES[i][0], Pattern.CASE_INSENSITIVE);
    }

    /** "Clue Scroll (Hard)", "hard Treasure Trails" and the like, by tier. */
    private static final Pattern CLUE =
            Pattern.compile("(?=.*clue).*(beginner|easy|medium|hard|elite|master).*", Pattern.CASE_INSENSITIVE);
    /** A harder version of a boss counts as that boss. */
    private static final Pattern VERSION = Pattern.compile("\\s*\\(awakened\\)$", Pattern.CASE_INSENSITIVE);

    /** Answers already worked out: a mass kill asks for the same few names again and again. */
    private static final Map<String, String> KNOWN = new ConcurrentHashMap<>();

    /**
     * Maps the names the game uses for one source to a single one.
     *
     * @param raw raw name from NPC, widget, or chat
     * @return canonical name, never null
     */
    public static String normalize(String raw) {
        if (raw == null) return "Unknown";
        String known = KNOWN.get(raw);
        if (known != null) return known;
        if (KNOWN.size() > 2000) KNOWN.clear();
        String name = canonical(stripColorTags(raw).trim());
        KNOWN.put(raw, name);
        return name;
    }

    private static String canonical(String name) {
        if (name.isEmpty()) return "Unknown";
        if (name.startsWith(PICKPOCKET_PREFIX)) return name;   // stored as written
        for (int i = 0; i < ALIASES.length; i++)
            if (ALIAS_PATTERNS[i].matcher(name).find()) return ALIASES[i][1];
        Matcher clue = CLUE.matcher(name);
        if (clue.matches()) {
            String tier = clue.group(1).toLowerCase();
            return Character.toUpperCase(tier.charAt(0)) + tier.substring(1) + " Clue";
        }
        return VERSION.matcher(name).replaceFirst("");
    }
}
