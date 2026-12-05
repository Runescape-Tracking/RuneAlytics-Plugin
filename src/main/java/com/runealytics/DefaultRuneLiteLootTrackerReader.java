package com.runealytics;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.RuneLite;

import javax.inject.Inject;
import javax.inject.Singleton;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Reads RuneLite's default Loot Tracker data and returns per-source,
 * per-item absolute quantity totals for the currently logged-in account.
 *
 * <h2>How RuneLite stores loot (and why account scoping matters)</h2>
 * <p>RuneLite keeps all per-account ("RS profile") data inside the shared
 * {@code profiles2/*.properties} files using keys of the form:</p>
 * <pre>
 *   loottracker.rsprofile.&lt;RSPROFILE_KEY&gt;.drops_&lt;TYPE&gt;_&lt;NAME&gt; = { ...json... }
 * </pre>
 * <p>where {@code <RSPROFILE_KEY>} (e.g. {@code "Ro2U8NV6"}) identifies one RS
 * account. A single file therefore contains the loot of <em>every</em> account
 * that has ever logged in on this installation. The mapping from an
 * {@code <RSPROFILE_KEY>} to its RuneScape display name is stored alongside as:</p>
 * <pre>
 *   rsprofile.rsprofile.&lt;RSPROFILE_KEY&gt;.displayName = Zezima
 * </pre>
 *
 * <p>To avoid importing other accounts' loot, this reader:</p>
 * <ol>
 *   <li>Builds a {@code <RSPROFILE_KEY> → normalizedDisplayName} map from every
 *       {@code rsprofile.rsprofile.*.displayName} property it can find.</li>
 *   <li>Resolves the {@code <RSPROFILE_KEY>}(s) whose display name matches the
 *       currently logged-in account.</li>
 *   <li>Reads <b>only</b> the {@code loottracker.rsprofile.<that key>.drops_*}
 *       entries — every other account's loot is ignored.</li>
 * </ol>
 *
 * <h2>Profile types (Leagues / Beta / DMM)</h2>
 * <p>RuneLite creates a <em>separate</em> RS-profile key for each world type
 * an account plays on — {@code STANDARD}, {@code SEASONAL} (Leagues),
 * {@code BETA}, {@code DEADMAN}, {@code TOURNAMENT}, ... — and every one of
 * them carries the <em>same</em> display name. Matching on display name alone
 * therefore pulls a player's Leagues (or beta-world) loot into their main
 * account. Only {@code STANDARD} profiles are read; a profile with no recorded
 * {@code .type} is treated as {@code STANDARD} (RuneLite's default).</p>
 *
 * <p>When the current account has no identifiable RS-profile key (e.g. RuneLite
 * never recorded a display name for it), nothing is imported and the caller
 * should show the "history could not be matched" warning. Forward-sync via live
 * {@code LootReceived} events is always safe and unaffected by this limitation.</p>
 *
 * <h2>Data format</h2>
 * <p>Returns a {@code Map<sourceName, Map<itemId, totalQuantity>>} where
 * {@code totalQuantity} is the <em>absolute</em> total RuneLite has recorded.
 * These values must be treated as absolute totals, never as incremental drops.</p>
 */
@Slf4j
@Singleton
public class DefaultRuneLiteLootTrackerReader
{
    /** Loot entries: {@code loottracker.rsprofile.<KEY>.drops_<TYPE>_<NAME>}. */
    private static final String LOOT_KEY_PREFIX = "loottracker.rsprofile.";
    private static final String DROPS_INFIX     = ".drops_";

    /** Account-name mapping: {@code rsprofile.rsprofile.<KEY>.displayName}. */
    private static final String RSPROFILE_KEY_PREFIX = "rsprofile.rsprofile.";
    private static final String DISPLAY_NAME_SUFFIX  = ".displayName";
    /** RS-profile type: {@code rsprofile.rsprofile.<KEY>.type} (e.g. STANDARD, SEASONAL). */
    private static final String TYPE_SUFFIX          = ".type";
    /** The only RS-profile type whose loot belongs to the real (main-game) account. */
    static final String STANDARD_PROFILE_TYPE        = "STANDARD";

    private final RuneLiteTrackerFileCache fileCache = new RuneLiteTrackerFileCache();

    @Inject
    public DefaultRuneLiteLootTrackerReader() {}

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Returns {@code true} when at least one RS-profile display name can be read
     * from the {@code profiles2} files — i.e. RuneLite has tagged accounts and
     * we are able to scope loot per account. When {@code false}, callers must
     * NOT import historical RuneLite loot and should rely on live events.
     */
    public boolean canImportHistorical()
    {
        return canImportHistorical(listProfileFiles());
    }

    /** Testable core of {@link #canImportHistorical()} over an explicit file list. */
    boolean canImportHistorical(List<File> files)
    {
        for (File f : files)
        {
            if (!readProfileKeyToAccount(loadProperties(f)).isEmpty()) return true;
        }
        return false;
    }

    /**
     * Per-source totals read from RuneLite's own Loot Tracker file: the
     * cumulative kill count RuneLite has recorded for that source, alongside
     * the absolute per-item quantities.
     */
    public static class SourceTotals
    {
        public int killCount;
        public final Map<Integer, Long> items = new HashMap<>();
    }

    /**
     * Reads RuneLite Loot Tracker absolute totals for {@code accountKey}.
     *
     * <p>Only loot stored under the RS-profile key(s) whose display name matches
     * {@code accountKey} is returned. All other accounts' loot is ignored.</p>
     *
     * @param  accountKey  normalized RuneScape username, e.g. {@code "zezima"}
     * @return map of {sourceName → totals}; empty (never null) when no matching data exists
     */
    public Map<String, SourceTotals> readForAccount(String accountKey)
    {
        return readForAccount(accountKey, listProfileFiles());
    }

    /**
     * Testable core of {@link #readForAccount(String)} over an explicit file
     * list, so the per-account scoping can be unit-tested without depending on
     * {@code RuneLite.RUNELITE_DIR}.
     */
    Map<String, SourceTotals> readForAccount(String accountKey, List<File> files)
    {
        if (accountKey == null || accountKey.isEmpty())
        {
            return Collections.emptyMap();
        }

        if (files == null || files.isEmpty())
        {
            return Collections.emptyMap();
        }

        Map<String, SourceTotals> result = new HashMap<>();
        Set<String> allSeenDisplayNames = new HashSet<>();

        for (File propFile : files)
        {
            Properties props = loadProperties(propFile);
            if (props == null) continue;

            // 1. Which RS-profile keys in this file belong to the current account?
            Map<String, String> keyToAccount = readProfileKeyToAccount(props);
            allSeenDisplayNames.addAll(keyToAccount.values());

            Set<String> matchingKeys = new HashSet<>();
            for (Map.Entry<String, String> e : keyToAccount.entrySet())
            {
                if (accountKey.equals(e.getValue())) matchingKeys.add(e.getKey());
            }

            if (matchingKeys.isEmpty())
            {
                continue;
            }

            // 2. Read only loot stored under those keys.
            readLootForKeys(propFile.getName(), props, matchingKeys, result);
        }

        // Drop sources that ended up with neither a kill count nor any item —
        // e.g. an entry whose "drops" array was empty or whose only pairs were
        // filtered out (itemId<=0/qty<=0). These carry no real information and
        // must never reach the merge step as a phantom 0-KC/0-loot source.
        result.values().removeIf(t -> t.killCount <= 0 && t.items.isEmpty());

        return result;
    }

    // ── Internal helpers ──────────────────────────────────────────────────────

    /** Lists every {@code profiles2/*.properties} file, or empty when absent. */
    private List<File> listProfileFiles()
    {
        File profiles2 = new File(RuneLite.RUNELITE_DIR, "profiles2");
        if (!profiles2.isDirectory()) return Collections.emptyList();

        File[] files = profiles2.listFiles(f -> f.isFile() && f.getName().endsWith(".properties"));
        if (files == null || files.length == 0) return Collections.emptyList();

        // Most-recently-modified first, so a tie on display name prefers the
        // freshest profile data.
        Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        return Arrays.asList(files);
    }

    /**
     * Builds {@code <RSPROFILE_KEY> → normalizedDisplayName} from all
     * {@code rsprofile.rsprofile.<KEY>.displayName} properties in this file.
     */
    private Map<String, String> readProfileKeyToAccount(Properties props)
    {
        return standardProfileKeyToAccount(props);
    }

    /**
     * Builds {@code <RSPROFILE_KEY> → normalizedDisplayName} for the
     * {@link #STANDARD_PROFILE_TYPE STANDARD} RS profiles in {@code props}.
     * Leagues, beta, deadman, tournament etc. profiles reuse the same display
     * name under a different key and are excluded, so their loot is never
     * attributed to the main account.
     */
    static Map<String, String> standardProfileKeyToAccount(Properties props)
    {
        if (props == null) return Collections.emptyMap();

        Map<String, String> map = new HashMap<>();
        for (String key : props.stringPropertyNames())
        {
            if (!key.startsWith(RSPROFILE_KEY_PREFIX) || !key.endsWith(DISPLAY_NAME_SUFFIX)) continue;

            String rsKey = key.substring(
                    RSPROFILE_KEY_PREFIX.length(),
                    key.length() - DISPLAY_NAME_SUFFIX.length());
            if (rsKey.isEmpty() || rsKey.contains(".")) continue; // guard nested keys

            if (!isStandardProfile(props, rsKey)) continue; // Leagues / beta / DMM ...

            String name = props.getProperty(key);
            String normalized = CurrentPlayerIdentityService.normalizeUsername(name);
            if (normalized != null) map.put(rsKey, normalized);
        }
        return map;
    }

    /** {@code true} when the RS profile {@code rsKey} is a STANDARD (or untyped) profile. */
    private static boolean isStandardProfile(Properties props, String rsKey)
    {
        String type = props.getProperty(RSPROFILE_KEY_PREFIX + rsKey + TYPE_SUFFIX);
        return type == null || type.trim().isEmpty()
                || STANDARD_PROFILE_TYPE.equalsIgnoreCase(type.trim());
    }

    /**
     * Parses {@code loottracker.rsprofile.<KEY>.drops_*} entries whose
     * {@code <KEY>} is in {@code allowedKeys} and merges absolute totals into
     * {@code dest}. The loot value JSON looks like:
     * <pre>{"type":"NPC","name":"Goblin guard","kills":1,"drops":[526,1,995,5]}</pre>
     *
     * @return {@code true} if at least one entry was parsed
     */
    private boolean readLootForKeys(String fileName, Properties props, Set<String> allowedKeys,
            Map<String, SourceTotals> dest)
    {
        int entriesParsed = 0;

        for (String key : props.stringPropertyNames())
        {
            if (!key.startsWith(LOOT_KEY_PREFIX)) continue;

            int dropsIdx = key.indexOf(DROPS_INFIX, LOOT_KEY_PREFIX.length());
            if (dropsIdx < 0) continue;

            String rsKey = key.substring(LOOT_KEY_PREFIX.length(), dropsIdx);
            if (!allowedKeys.contains(rsKey)) continue; // belongs to another account

            String val = props.getProperty(key);
            if (val == null || val.isBlank()) continue;

            try
            {
                JsonObject obj = new JsonParser().parse(val).getAsJsonObject();

                String name  = obj.has("name")  ? obj.get("name").getAsString()  : "Unknown";
                int    kills = obj.has("kills") ? obj.get("kills").getAsInt()    : 0;
                if (!obj.has("drops") || !obj.get("drops").isJsonArray()) continue;

                JsonArray flatDrops = obj.getAsJsonArray("drops");
                SourceTotals totals = dest.computeIfAbsent(name, k -> new SourceTotals());

                // RuneLite stores ABSOLUTE kill counts/quantities. max() guards
                // against the same account's data being split across files or
                // across multiple drops_<TYPE>_<name> entries for one source.
                totals.killCount = Math.max(totals.killCount, kills);

                for (int i = 0; i + 1 < flatDrops.size(); i += 2)
                {
                    int  itemId = flatDrops.get(i).getAsInt();
                    long qty    = flatDrops.get(i + 1).getAsLong();
                    if (itemId <= 0 || qty <= 0) continue;

                    totals.items.merge(itemId, qty, Math::max);
                }

                entriesParsed++;
            }
            catch (Exception ignore)
            {
                log.debug("Error parsing RuneLite loot entry");
            }
        }

        return entriesParsed > 0;
    }

    private Properties loadProperties(File propFile)
    {
        // Check cache first: if the file hasn't changed (same lastModified + size),
        // return the cached Properties object without re-reading from disk.
        Properties cached = fileCache.getCachedIfUnchanged(propFile);
        if (cached != null)
        {
            return cached;
        }

        Properties props = new Properties();
        try (InputStreamReader isr = new InputStreamReader(
                new FileInputStream(propFile), StandardCharsets.UTF_8))
        {
            props.load(isr);
            fileCache.put(propFile, props);
            return props;
        }
        catch (Exception e)
        {
            return null;
        }
    }
}
