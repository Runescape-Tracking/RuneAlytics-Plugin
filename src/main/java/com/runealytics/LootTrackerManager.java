package com.runealytics;

import com.google.common.collect.ImmutableMap;
import com.google.gson.Gson;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.*;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.game.ItemManager;
import javax.inject.Inject;
import javax.inject.Singleton;
import javax.swing.*;
import java.io.IOException;
import java.util.*;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Central coordinator for all loot tracking.
 *
 * <h2>Loot paths supported</h2>
 * <ol>
 *   <li><b>ServerNpcLoot</b> – every NPC and boss, as reported by the game</li>
 *   <li><b>LootReceived</b> – chests, raids and other rewards RuneLite recognises</li>
 *   <li><b>Chat messages</b> – the game's own kill counts</li>
 *   <li><b>MenuOptionClicked → ItemContainerChanged diff</b> – Pickpocket / Thieving</li>
 * </ol>
 *
 * <h2>Deduplication</h2>
 * <ul>
 *   <li>NPC loot and rewards: one event is one kill or reward, never merged.</li>
 *   <li>Reward containers read by this plugin: 2-second window per source name.</li>
 *   <li>Pickpocket loot: inventory-diff driven; each diff represents one successful
 *       pickpocket action.</li>
 * </ul>
 */
@Slf4j
@Singleton
public class LootTrackerManager {
    // ── Deduplication window (player / chest loot only) ───────────────────────
    private static final long PLAYER_LOOT_DEDUP_MS = 2_000;

    // ── Ground-item attribution window after a kill ───────────────────────────

    // ─────────────────────────────────────────────────────────────────────────
    //  PICKPOCKET / THIEVING  SUPPORT
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Prefix prepended to every pickpocket / thieving source name before it is
     * stored in {@link #bossKillStats} and on disk.
     *
     * <p>This lets {@link #isPickpocketSource(String)} detect the source type
     * after a restart without requiring additional storage fields.</p>
     *
     * <p>Example stored key: {@code "Pickpocket: Master Farmer"}</p>
     */
    public static final String PICKPOCKET_PREFIX = BossNames.PICKPOCKET_PREFIX;

    /**
     * Canonical display names for common thieving targets.
     *
     * <p>Raw NPC names arriving from {@code MenuOptionClicked} are passed through
     * {@link #normalizePickpocketNpc(String)} which maps them to these names so
     * that e.g. "H.A.M. Member" and "H.A.M. member" resolve to the same entry.</p>
     */
    private static final Map<String, String> PICKPOCKET_NAME_MAP =
            ImmutableMap.<String, String>builder()
                    // ── Low-level humans ─────────────────────────────────────
                    .put("man",                       "Man / Woman")
                    .put("woman",                     "Man / Woman")
                    .put("farmer",                    "Farmer")
                    .put("al-kharid warrior",         "Al-Kharid Warrior")
                    .put("rogue",                     "Rogue")
                    // ── Mid-tier ─────────────────────────────────────────────
                    .put("master farmer",             "Master Farmer")
                    .put("guard",                     "Guard")
                    .put("bearded pollnivnian bandit", "Bandit (Pollnivneach)")
                    .put("pollnivnian bandit",        "Bandit (Pollnivneach)")
                    .put("desert bandit",             "Desert Bandit")
                    .put("fremennik citizen",         "Fremennik Citizen")
                    .put("cave goblin",               "Cave Goblin")
                    .put("warrior woman",             "Warrior Woman")
                    .put("gnome",                     "Gnome")
                    // ── High-tier ────────────────────────────────────────────
                    .put("paladin",                   "Paladin")
                    .put("hero",                      "Hero")
                    .put("knight of ardougne",        "Knight of Ardougne")
                    .put("elf",                       "Elf")
                    .put("menaphite thug",            "Menaphite Thug")
                    .put("wealthy citizen",           "Wealthy Citizen")
                    .put("pirate",                    "Pirate")
                    // ── HAM members ──────────────────────────────────────────
                    .put("h.a.m. member",             "H.A.M. Member")
                    .put("ham member",                "H.A.M. Member")
                    // ── Vyrewatch ────────────────────────────────────────────
                    .put("vyrewatch",                 "Vyrewatch")
                    .put("vyrewatch sentinel",        "Vyrewatch Sentinel")
                    // ── Blackjacking ─────────────────────────────────────────
                    .put("blackjack vendor",          "Blackjack Vendor")
                    // ── Stalls ───────────────────────────────────────────────
                    .put("tea stall",                 "Tea Stall")
                    .put("baker's stall",             "Baker's Stall")
                    .put("silk stall",                "Silk Stall")
                    .put("fur stall",                 "Fur Stall")
                    .put("fish stall",                "Fish Stall")
                    .put("crossbow stall",            "Crossbow Stall")
                    .put("spice stall",               "Spice Stall")
                    .put("gem stall",                 "Gem Stall")
                    .put("magic stall",               "Magic Stall")
                    .put("scimitar stall",            "Scimitar Stall")
                    .put("wine stall",                "Wine Stall")
                    // ── Prifddinas ───────────────────────────────────────────
                    .put("elf (worker)",              "Elf")
                    .put("elven clan worker",         "Elven Clan Worker")
                    // ── Sophanem / Kharidian ─────────────────────────────────
                    .put("hoardstalker",              "Hoardstalker")
                    // ── Monkey Madness ───────────────────────────────────────
                    .put("monkey",                    "Monkey")
                    .build();

    // ═════════════════════════════════════════════════════════════════════════
    //  INJECTED DEPENDENCIES
    // ═════════════════════════════════════════════════════════════════════════

    /** The plugin's own, once it has started. */
    RunDetails runDetails = new RunDetails();

    private final Client                   client;
    private final ClientThread             clientThread;
    private final ItemManager              itemManager;
    private final RunealyticsConfig        config;
    private final RuneAlyticsState         state;
    private final LootStorageManager       storageManager;
    private final LootTrackerApiClient     apiClient;
    private final ConfigManager            configManager;
    private final ScheduledExecutorService executorService;
    private final WebWorker                webWorker;
    private final Gson                     gson;

    // ═════════════════════════════════════════════════════════════════════════
    //  MUTABLE STATE
    // ═════════════════════════════════════════════════════════════════════════

    /** Reference to the UI panel; may be null before first login. */
    private LootTrackerPanel panel;

    /**
     * Normalized username whose loot is currently loaded into memory + the
     * panel, or {@code null} when nothing is loaded (startup / after logout).
     * Tracked instead of a plain boolean so an account switch forces a reload
     * rather than leaving the previous account's loot on screen.
     */
    private volatile String loadedAccount = null;

    /** In-memory boss stats, keyed by normalised NPC name. */
    private final Map<String, BossKillStats> bossKillStats = new ConcurrentHashMap<>();

    /**
     * Listeners notified on every kill or data refresh. CopyOnWriteArrayList
     * because {@code addListener} runs on the EDT (panel construction) while
     * {@code notifyListeners}/{@code notifyDataRefresh} iterate from the client
     * thread, so registration and iteration can race.
     */
    private final List<LootTrackerUpdateListener> listeners = new java.util.concurrent.CopyOnWriteArrayList<>();

    /**
     * Per-boss hidden item sets.
     * Key = normalised NPC name; value = set of hidden itemIds.
     *
     * <p>Concurrent because it is read while building the display (refresh
     * executor thread, via {@link #isDropHidden}) and mutated from the EDT
     * (right-click hide/unhide). The value sets are also concurrent so iteration
     * in {@link #persistHiddenDrops} can't throw {@link java.util.ConcurrentModificationException}.</p>
     */
    private final Map<String, Set<Integer>> hiddenDrops = new ConcurrentHashMap<>();

    /**
     * Boss containers hidden from the panel entirely. Mirrors {@link #hiddenDrops}
     * but at the boss-card level. Display-only — kills/drops for a hidden boss
     * are still recorded and synced, only client rendering is suppressed.
     */
    private final Set<String> hiddenBosses = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Dedup map for player / chest loot sources only.
     * Key = normalised source name; value = last time (ms) we processed loot from it.
     * NOT used for NpcLootReceived or pickpocket paths.
     */
    private final Map<String, Long> lastPlayerLootTime = new ConcurrentHashMap<>();

    // ── Debounced listener notifications (batch rapid loot updates) ─────────────
    private static final long LISTENER_UPDATE_DEBOUNCE_MS = 50;
    private final Map<String, BossKillStats> pendingListenerUpdates = new ConcurrentHashMap<>();
    private final Map<String, LootStorageData.KillRecord> pendingKillRecords = new ConcurrentHashMap<>();

    /**
     * Authoritative game-KC correlation (chat "kill count / chest count /
     * completion count" messages → kill records). Session-scoped; cleared in
     * {@link #resetForLogout()} so KC never leaks across accounts.
     */
    private final KillCountResolver killCountResolver =
            new KillCountResolver(BossNames::normalize);

    /**
     * Second dedup layer for chest/widget rewards: canonical batch
     * fingerprints over a 90s window, catching reopened reward interfaces
     * that slip past the 2-second name lock. Inventory-diff sources bypass it
     * (identical consecutive batches are legitimate there).
     */
    private final RewardBatchDeduplicator rewardBatchDeduplicator = new RewardBatchDeduplicator();

    /**
     * How long after a kill record a late-arriving chat KC may still relabel
     * it. Kept below the live-sync debounce ({@link #LIVE_SYNC_DEBOUNCE_MS})
     * so a relabel can never race an already-uploaded kill into a duplicate
     * server insert.
     */
    private static final long LATE_KC_APPLY_WINDOW_MS = 2_000L;

    /** RuneLite's name for a reward container that belongs to a boss: "container (boss)". */
    private static final Pattern CLAIM_LABEL = Pattern.compile("[^(]+\\((.+)\\)");
    /** How long a finished raid's chest may stay unopened and still be that raid's loot. */
    private static final long CHEST_WINDOW_MS = 30 * 60_000L;

    // ─────────────────────────────────────────────────────────────────────────
    //  LIVE-SYNC DEBOUNCE
    //
    //  After every kill a debounced bulk-sync is started so drops appear on the
    //  website within a few seconds. At most one upload is in flight at a time;
    //  rapid consecutive kills coalesce into one HTTP call.
    // ─────────────────────────────────────────────────────────────────────────

    private static final long LIVE_SYNC_DEBOUNCE_MS = 2_500;
    private final java.util.concurrent.atomic.AtomicBoolean liveSyncPending =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    // ═════════════════════════════════════════════════════════════════════════
    //  CONSTRUCTOR
    // ═════════════════════════════════════════════════════════════════════════

    /**
     * How the plugin captures a location (privacy decoy, Wilderness-trip override and
     * instance entrance applied). Falls back to a plain privacy-aware capture.
     */
    private volatile java.util.function.Supplier<PlayerLocationSnapshot> locationSource;

    /** Uses {@code source} to capture kill locations (client thread). */
    public void setLocationSource(java.util.function.Supplier<PlayerLocationSnapshot> source) {
        this.locationSource = source;
    }

    private PlayerLocationSnapshot captureLocation() {
        java.util.function.Supplier<PlayerLocationSnapshot> src = locationSource;
        return src != null
                ? src.get()
                : PlayerLocationSnapshot.captureRespectingPrivacy(client, config.playerVisibility());
    }

    @Inject
    public LootTrackerManager(
            Client                   client,
            ClientThread             clientThread,
            ItemManager              itemManager,
            RunealyticsConfig        config,
            RuneAlyticsState         state,
            LootStorageManager       storageManager,
            LootTrackerApiClient     apiClient,
            ConfigManager            configManager,
            ScheduledExecutorService executorService,
            WebWorker                webWorker,
            Gson                     gson
    ) {
        this.client                  = client;
        this.clientThread            = clientThread;
        this.itemManager             = itemManager;
        this.config                  = config;
        this.state                   = state;
        this.storageManager          = storageManager;
        this.apiClient               = apiClient;
        this.configManager           = configManager;
        this.executorService         = executorService;
        this.webWorker               = webWorker;
        this.gson                    = gson.newBuilder().setPrettyPrinting().create();
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  LIFECYCLE
    // ═════════════════════════════════════════════════════════════════════════

    /** Called during plugin shutDown(). Persists in-memory data and stops the save executor. */
    public void shutdown() {
        storageManager.shutdown();
    }

    /** Attaches the UI panel that this manager drives. */
    public void setPanel(LootTrackerPanel panel) {
        this.panel = panel;
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  LOOT PATH 1 – NPC GROUND DROPS  (NpcLootReceived)
    // ═════════════════════════════════════════════════════════════════════════

    /**
     * Records a kill of any NPC with its loot. Takes plain values rather than an
     * NPC, so it is safe to call from a background executor.
     */
    public void processNpcLootDeferred(String npcName, int npcId, int combatLevel,
                                       int world, List<ItemStack> items) {
        processNpcLootDeferred(npcName, npcId, combatLevel, world, items, null);
    }

    public void processNpcLootDeferred(String npcName, int npcId, int combatLevel,
                                       int world, List<ItemStack> items, PlayerLocationSnapshot location) {
        if (!config.enableLootTracking() || npcName == null || npcName.isEmpty())
            return;

        final List<ItemStack> itemList = items == null ? Collections.emptyList() : items;

        String name = normalizeBossName(npcName);
        if (!isTracked(name)) return;

        // ItemManager lookups must run on the client thread. ClientThread.invoke
        // is async when called off-thread, so convert AND persist must both live
        // inside the callback — reading an AtomicReference immediately after
        // invoke() races and records a null drop list.
        clientThread.invoke(() -> {
            List<LootStorageData.DropRecord> drops = convertToDropRecords(itemList);
            executorService.execute(() ->
                    recordKill(name, npcId, combatLevel, world, drops, location,
                            KillCountResolver.CONSUME_WINDOW_MS, false, false));
        });
    }

    public boolean upgradeRecentZeroLootKillDeferred(String normalizedName, List<ItemStack> items) {
        if (!config.enableLootTracking() || normalizedName == null) return false;
        if (items == null || items.isEmpty()) return false;

        // Callers (including the plugin event path) may pass a raw NPC name.
        String name = normalizeBossName(normalizedName);
        BossKillStats stats = bossKillStats.get(name);
        if (stats == null || stats.getKillHistory().isEmpty()) return false;

        LootStorageData.KillRecord lastKill =
                stats.getKillHistory().get(stats.getKillHistory().size() - 1);
        if (!lastKill.getDrops().isEmpty()) return false; // last kill wasn't zero-loot

        appendDropsToLastKill(name, items);
        log.debug("[Loot] Loot arrived for {} #{}: {} drops", name, lastKill.getKillNumber(), items.size());
        return true;
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  LOOT PATH 1b – ZERO-LOOT NPC KILLS
    //
    //  The game only reports loot, so RuneAlyticsPlugin watches deaths and sends
    //  kills whose loot never came here, to keep the kill count accurate.
    // ═════════════════════════════════════════════════════════════════════════

    /**
     * Records an NPC kill that produced no loot, if this NPC is known to drop loot:
     * one of its earlier kills has some. That leaves out raid rooms, wave monsters, boss
     * helpers and bosses paid out by a chest (chest rewards have combat level 0) without
     * having to list any of them.
     *
     * @return whether a kill was recorded
     */
    public boolean processZeroLootKill(String npcName, int npcId, int combatLevel) {
        if (!config.enableLootTracking() || npcName == null) return false;

        String name = normalizeBossName(npcName);
        // "Judge of X" or "X's tail" filed under X is not a kill of X.
        if (!name.equalsIgnoreCase(stripColorTags(npcName).trim()) || !isTracked(name)) return false;

        BossKillStats stats = bossKillStats.get(name);
        if (stats == null || stats.getKillHistory().stream()
                .noneMatch(k -> k.getCombatLevel() > 0 && !k.getDrops().isEmpty())) return false;

        recordKill(name, npcId, combatLevel, client.getWorld(), new ArrayList<>());
        return true;
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  LOOT PATH 2 – PLAYER / CHEST LOOT  (PlayerLootReceived + Widget reads)
    // ═════════════════════════════════════════════════════════════════════════

    /**
     * Loot read from a reward container by this plugin. The same reward can be read
     * twice (interface reopened, container event repeated), so repeats are dropped.
     */
    public void processPlayerLoot(String source, List<ItemStack> items) {
        if (items == null || items.isEmpty()) {
            return;
        }

        String name = normalizeBossName(source);
        long   now  = System.currentTimeMillis();
        Long   last = lastPlayerLootTime.get(name);

        if (last != null && (now - last) < PLAYER_LOOT_DEDUP_MS) {
            return;
        }

        if (rewardBatchDeduplicator.isDuplicate(name, items, now)) {
            return;
        }

        lastPlayerLootTime.put(name, now);
        processEventLoot(source, items);
    }

    /** One reward from any source, by name. Every call is one reward: nothing is merged. */
    public void processEventLoot(String source, List<ItemStack> items) {
        List<LootStorageData.DropRecord> drops = convertToDropRecords(items);
        if (drops.isEmpty()) return;

        String name = normalizeBossName(source);
        BossKillStats stats = bossKillStats.get(name);
        // "Reward cart (Wintertodt)" pays out for rounds the game counted when they were
        // won. Any other chest is the kill the game last counted, or, when the game counts
        // this source but nothing is waiting for loot, a reward for an earlier one.
        Matcher label = CLAIM_LABEL.matcher(source);
        boolean claim = label.matches() && name.equals(normalizeBossName(label.group(1)));
        recordKill(name, stats == null ? 0 : stats.getNpcId(), 0,
                client.getWorld(), drops, null, CHEST_WINDOW_MS, claim, true);
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  LOOT PATH 6 – PICKPOCKET / THIEVING  (MenuOptionClicked → inventory diff)
    // ═════════════════════════════════════════════════════════════════════════

    /**
     * Records a single successful pickpocket action from a thieving NPC or stall.
     *
     * <p>Called from {@code RuneAlyticsPlugin.onItemContainerChanged()} after an
     * inventory diff reveals new items following a "Pickpocket" menu click.
     * Each call to this method counts as <b>one</b> pickpocket attempt.</p>
     *
     * <p>The NPC name is normalised via {@link #normalizePickpocketNpc(String)}
     * and then prefixed with {@link #PICKPOCKET_PREFIX} before storage, which
     * lets {@link #isPickpocketSource(String)} identify these entries after a
     * plugin restart.</p>
     *
     * @param rawNpcName raw NPC / stall name from the menu target (HTML tags stripped)
     * @param items      items gained from this single pickpocket action
     */
    public void processPickpocketLoot(String rawNpcName, List<ItemStack> items) {
        if (!config.enableLootTracking() || !config.enablePickpocketTracking())
            return;

        if (items == null || items.isEmpty()) return;

        // Normalise to canonical thieving-NPC display name, then add prefix
        String canonical = normalizePickpocketNpc(rawNpcName);
        String storedKey = PICKPOCKET_PREFIX + canonical;

        List<LootStorageData.DropRecord> drops = convertToDropRecords(items);
        if (drops.isEmpty()) return;

        // npcId = 0 (stalls/pickpocket targets don't have a meaningful combat NPC ID)
        recordKill(storedKey, 0, 0, client.getWorld(), drops);
    }

    /**
     * Returns {@code true} if {@code npcName} was recorded via the pickpocket path.
     *
     * <p>The pickpocket prefix ({@value #PICKPOCKET_PREFIX}) is prepended when the
     * entry is first created, so this check works correctly after a plugin restart.</p>
     *
     * @param npcName stored boss / source name (from {@link BossKillStats#getNpcName()})
     * @return true if this entry represents a thieving / pickpocket source
     */
    public boolean isPickpocketSource(String npcName) {
        return npcName != null && npcName.startsWith(PICKPOCKET_PREFIX);
    }

    /**
     * Strips the {@link #PICKPOCKET_PREFIX} from a stored source name and returns
     * just the canonical NPC / stall display name.
     *
     * <p>If the name does not start with the prefix it is returned unchanged.</p>
     *
     * @param storedName stored source name (may or may not have the prefix)
     * @return display-friendly name without the prefix
     */
    public String stripPickpocketPrefix(String storedName) {
        if (storedName == null) return "Unknown";
        if (storedName.startsWith(PICKPOCKET_PREFIX))
            return storedName.substring(PICKPOCKET_PREFIX.length());
        return storedName;
    }

    public static final String SKILLING_PREFIX = "Skilling: ";

    public void processSkillLoot(String skill, List<ItemStack> items) {
        if (!config.enableLootTracking()) return;
        if (items == null || items.isEmpty()) return;

        List<LootStorageData.DropRecord> drops = convertToDropRecordsSkilling(items);
        if (drops.isEmpty()) return;

        String storedKey = SKILLING_PREFIX + skill;
        recordKill(storedKey, 0, 0, client.getWorld(), drops);
    }

    public boolean isSkillingSource(String npcName) {
        return npcName != null && npcName.startsWith(SKILLING_PREFIX);
    }

    public String stripSkillingPrefix(String npcName) {
        return (npcName != null && npcName.startsWith(SKILLING_PREFIX))
                ? npcName.substring(SKILLING_PREFIX.length())
                : npcName;
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  LOOT PATH 7 – IMPLING / IMP JAR LOOT
    //
    //  Catching an imp gives an impling jar (recorded as a Hunter skilling
    //  drop). The loot only materialises when the player loots the jar, which
    //  yields no XP, so the generic skilling diff misses it. A dedicated entry
    //  point handles the inventory diff after a "Loot-jar" / "Loot" click on an
    //  "* impling jar" item. Each impling tier is tracked separately (e.g.
    //  "Impling: Eclectic").
    // ═════════════════════════════════════════════════════════════════════════

    public static final String IMPLING_PREFIX = "Impling: ";

    /**
     * Maps a raw {@code "* impling jar"} item name to the user-facing tier label.
     * Falls back to title-casing the jar prefix when the tier isn't in the map
     * so new content is still tracked under a sensible name.
     */
    private static final Map<String, String> IMPLING_JAR_NAMES =
            ImmutableMap.<String, String>builder()
                    .put("baby impling jar",     "Baby")
                    .put("young impling jar",    "Young")
                    .put("gourmet impling jar",  "Gourmet")
                    .put("earth impling jar",    "Earth")
                    .put("essence impling jar",  "Essence")
                    .put("eclectic impling jar", "Eclectic")
                    .put("nature impling jar",   "Nature")
                    .put("magpie impling jar",   "Magpie")
                    .put("ninja impling jar",    "Ninja")
                    .put("crystal impling jar",  "Crystal")
                    .put("dragon impling jar",   "Dragon")
                    .put("lucky impling jar",    "Lucky")
                    .build();

    /**
     * Records loot extracted from a single impling jar.
     *
     * @param jarItemName the raw item name of the jar that was looted
     * @param items       items gained after the loot-jar action
     */
    public void processImplingLoot(String jarItemName, List<ItemStack> items) {
        if (!config.enableLootTracking()) return;
        if (items == null || items.isEmpty()) return;

        List<LootStorageData.DropRecord> drops = convertToDropRecords(items);
        if (drops.isEmpty()) return;

        String tier = canonicaliseImplingJar(jarItemName);
        String storedKey = IMPLING_PREFIX + tier;
        recordKill(storedKey, 0, 0, client.getWorld(), drops);
    }

    private static String canonicaliseImplingJar(String raw) {
        if (raw == null || raw.isEmpty()) return "Unknown";
        String lower = raw.trim().toLowerCase();
        String mapped = IMPLING_JAR_NAMES.get(lower);
        if (mapped != null) return mapped;
        // Fallback: "Foo impling jar" -> "Foo"
        int idx = lower.indexOf(" impling jar");
        if (idx > 0) return Character.toUpperCase(lower.charAt(0)) + lower.substring(1, idx);
        return raw.trim();
    }

    /**
     * Appends additional drops to the most recent kill record for {@code npcName}.
     *
     * <p>Intended for Ring of Wealth coins that bypass {@code ItemSpawned} and
     * would otherwise be lost.  Both the in-memory {@link BossKillStats} and the
     * persistent {@link LootStorageManager} are updated atomically.</p>
     *
     * @param npcName normalised boss name (already through {@link #normalizeBossName})
     * @param items   items to append — typically just coins from the RoW pickup
     */
    public void appendDropsToLastKill(String npcName, List<ItemStack> items) {
        if (items == null || items.isEmpty()) return;

        BossKillStats stats = bossKillStats.get(npcName);
        if (stats == null || stats.getKillHistory().isEmpty()) {
            return;
        }

        // Fetch item prices on client thread (fast, necessary), then defer to background
        List<LootStorageData.DropRecord> newDrops = convertToDropRecords(items);
        if (newDrops.isEmpty()) return;

        // Defer to background and debounce with 50ms delay to batch rapid updates.
        // Keep the in-memory stats update quick by computing the value sum upfront
        // so we don't hold locks during storage I/O.
        final long addedValue;
        {
            long sum = 0;
            for (LootStorageData.DropRecord dr : newDrops) {
                sum += dr.getTotalValue();
            }
            addedValue = sum;
        }

        executorService.execute(() -> {
            synchronized (bossKillStats) {
                BossKillStats currentStats = bossKillStats.get(npcName);
                if (currentStats == null || currentStats.getKillHistory().isEmpty()) return;

                LootStorageData.KillRecord lastKill =
                        currentStats.getKillHistory().get(currentStats.getKillHistory().size() - 1);

                // Quick in-memory update (no I/O, just data structure updates)
                lastKill.getDrops().addAll(newDrops);
                lastKill.setLootAt(System.currentTimeMillis());
                lastKill.setSyncedToServer(false);

                // Update aggregated stats quickly
                for (LootStorageData.DropRecord dr : newDrops) {
                    if (dr.getTotalValue() > currentStats.getHighestDrop())
                        currentStats.setHighestDrop(dr.getTotalValue());
                }
                currentStats.setTotalLootValue(currentStats.getTotalLootValue() + addedValue);
            }

            // Persist to storage (off-thread, scheduled for later)
            storageManager.appendDropsToLastKill(npcName, newDrops);
            scheduleLiveSync();

            // Schedule debounced listener notification (after stats and storage updated)
            synchronized (bossKillStats) {
                BossKillStats stats2 = bossKillStats.get(npcName);
                if (stats2 != null && !stats2.getKillHistory().isEmpty()) {
                    LootStorageData.KillRecord lastKill =
                            stats2.getKillHistory().get(stats2.getKillHistory().size() - 1);
                    scheduleListenerUpdate(npcName, stats2, lastKill);
                }
            }
        });
    }

    /**
     * Records a pet drop against the most recent kill for the given NPC.
     *
     * <p>If a specific item was identified in the inventory it is used; otherwise a
     * generic "Pet" entry (itemId {@value #PET_ITEM_ID_UNKNOWN}) is appended so the
     * drop is never silently lost.</p>
     *
     * @param npcName  normalised NPC name (storage key)
     * @param petItem  the pet item found via inventory diff, or {@code null} if unknown
     */
    public void appendPetDrop(String npcName, ItemStack petItem) {
        BossKillStats stats = bossKillStats.get(npcName);
        if (stats == null || stats.getKillHistory().isEmpty()) {
            return;
        }

        // The kill's own loot may already list the pet.
        if (petItem != null && stats.getKillHistory().get(stats.getKillHistory().size() - 1).getDrops()
                .stream().anyMatch(d -> d.getItemId() == petItem.getId())) return;

        LootStorageData.DropRecord drop = new LootStorageData.DropRecord();
        if (petItem != null) {
            ItemComposition comp = itemManager.getItemComposition(petItem.getId());
            drop.setItemId   (petItem.getId());
            drop.setItemName (comp.getName());
            drop.setQuantity (1);
            drop.setGePrice  (ItemValueResolver.clampPrice(itemManager.getItemPrice(petItem.getId())));
            drop.setHighAlch (comp.getHaPrice());
            drop.setTotalValue(drop.getGePrice());
        } else {
            drop.setItemId   (PET_ITEM_ID_UNKNOWN);
            drop.setItemName ("Pet");
            drop.setQuantity (1);
        }
        drop.setPet(true);
        drop.setHidden(false);

        LootStorageData.KillRecord lastKill =
                stats.getKillHistory().get(stats.getKillHistory().size() - 1);
        lastKill.getDrops().add(0, drop); // index 0 so storage order also has pet first
        lastKill.setSyncedToServer(false);

        stats.setTotalLootValue(stats.getTotalLootValue() + drop.getTotalValue());

        storageManager.appendDropsToLastKill(npcName, Collections.singletonList(drop));
        notifyListeners(stats, lastKill);
    }

    /** Sentinel item-ID used when the pet item cannot be determined from inventory diff. */
    public static final int PET_ITEM_ID_UNKNOWN = -1;

    /**
     * Maps a raw NPC / stall name (HTML-stripped, as received from the menu target)
     * to a canonical display name used as the storage key.
     *
     * <p>Falls back to title-casing the raw name when no explicit mapping is found,
     * so completely new thieving targets are still recorded under a sensible name.</p>
     *
     * @param raw raw NPC name string (HTML tags already stripped by the plugin)
     * @return canonical display name for this thieving target
     */
    public String normalizePickpocketNpc(String raw) {
        if (raw == null || raw.isEmpty()) return "Unknown";

        String lower = raw.trim().toLowerCase();
        String mapped = PICKPOCKET_NAME_MAP.get(lower);
        if (mapped != null) return mapped;

        // Partial-match fallbacks for names with extra suffixes (e.g. "Guard (level-19)")
        for (Map.Entry<String, String> entry : PICKPOCKET_NAME_MAP.entrySet()) {
            if (lower.startsWith(entry.getKey())) return entry.getValue();
        }

        // Unknown thieving target: title-case and return as-is so it still gets recorded
        String[] words = raw.trim().split("\\s+");
        StringBuilder sb = new StringBuilder();
        for (String w : words) {
            if (!w.isEmpty()) {
                sb.append(Character.toUpperCase(w.charAt(0)));
                if (w.length() > 1) sb.append(w.substring(1).toLowerCase());
                sb.append(' ');
            }
        }
        return sb.toString().trim();
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  LOOT PATH 3 – WIDGET CONTAINER READS
    // ═════════════════════════════════════════════════════════════════════════

    /**
     * Reads loot from a reward container.
     *
     * @param sourceName  display name for the loot source
     * @param containerId integer container ID
     */
    public void readRewardContainer(String sourceName, int containerId) {
        executorService.schedule(() -> clientThread.invokeLater(() -> {
            ItemContainer container = client.getItemContainer(containerId);
            if (container == null) {
                return;
            }

            List<ItemStack> items = new ArrayList<>();
            for (Item item : container.getItems()) {
                if (item.getId() > 0 && item.getQuantity() > 0)
                    items.add(new ItemStack(item.getId(), item.getQuantity()));
            }

            if (items.isEmpty()) {
                return;
            }

            processPlayerLoot(sourceName, items);
        }), 300, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  CORE KILL RECORDING
    // ═════════════════════════════════════════════════════════════════════════

    // ── recordKill overloads ──────────────────────────────────────────────────

    private void recordKill(
            String npcName, int npcId, int combatLevel, int world,
            List<LootStorageData.DropRecord> drops) {
        recordKill(npcName, npcId, combatLevel, world, drops, null,
                KillCountResolver.CONSUME_WINDOW_MS, false, false);
    }

    /**
     * The single write path for all loot sources. Does not sync to the server;
     * unsynced kills are uploaded in batches by {@link #uploadUnsyncedKills()}.
     *
     * @param kcWindowMs  how old a pending game KC observation may be and still match this kill
     * @param claim       a reward for kills counted earlier, so no kill at all
     * @param chestReward true for event/chest rewards whose count may arrive shortly after the loot
     */
    private LootStorageData.KillRecord recordKill(
            String npcName, int npcId, int combatLevel, int world,
            List<LootStorageData.DropRecord> drops, PlayerLocationSnapshot capturedLocation,
            long kcWindowMs, boolean claim, boolean chestReward) {
        // 1. Get or create the UI statistics container
        BossKillStats stats = bossKillStats.computeIfAbsent(
                npcName, k -> new BossKillStats(npcName, npcId));

        PlayerLocationSnapshot location = capturedLocation != null
                ? capturedLocation
                : captureLocation();

        LootStorageData.KillRecord killRecord = new LootStorageData.KillRecord();
        killRecord.setTimestamp(System.currentTimeMillis());
        killRecord.setWorld(world);
        killRecord.setCombatLevel(combatLevel);
        killRecord.setDrops(drops);
        killRecord.setSyncedToServer(false); // picked up by the next batch
        killRecord.setGameMode(state.getCurrentGameMode());
        killRecord.setAccountType(state.getCurrentAccountSubtype());
        killRecord.setLocation(location);

        // 2. Consume any pending game KC and update the in-memory UI stats and persistent
        //    storage atomically so a kill count message on the client thread cannot race in between.
        int killNumber;
        boolean effectiveClaim;
        synchronized (killCountResolver) {
            Integer gameKC = claim ? null : killCountResolver.consume(npcName, System.currentTimeMillis(), kcWindowMs);
            boolean unlinked = chestReward && !claim && gameKC == null && isGameCounted(npcName);
            effectiveClaim = claim || unlinked;
            killRecord.setKcMode(effectiveClaim ? LootStorageData.KC_CLAIM : gameKC != null ? LootStorageData.KC_GAME : null);
            killRecord.setUnlinked(unlinked);
            killNumber = effectiveClaim ? stats.getKillCount() : gameKC != null ? gameKC : stats.getKillCount() + 1;
            killRecord.setKillNumber(killNumber);
            stats.addKill(killRecord);
            killRecord.setEventId(storageManager.addKill(
                    npcName, npcId, combatLevel, killNumber,
                    world, state.getPrestige(), drops, location, killRecord.getKcMode(),
                    chestReward ? runDetails.take(npcName) : null));
        }

        notifyListeners(stats, killRecord);
        log.debug("[Loot] {} {} #{} with {} drops{}", effectiveClaim ? "Reward claimed:" : "Recorded", npcName, killNumber, drops.size(),
                drops.isEmpty() ? " (counted here only)"
                : !config.syncLootToServer() ? " (not sent: Sync to Server is off)"
                : state.getVerifiedUsername() == null ? " (kept here: character not linked)" : "");

        // Kick off a debounced live sync so the website updates within a few
        // seconds.  Multiple kills inside the debounce window batch into one
        // HTTP call (see LIVE_SYNC_DEBOUNCE_MS).
        scheduleLiveSync();
        return killRecord;
    }

    /**
     * Schedules a bulk-sync upload {@value #LIVE_SYNC_DEBOUNCE_MS} ms in the
     * future. If a sync is already scheduled, this is a no-op — the in-flight
     * sync will pick up any kills recorded in the meantime.
     */
    private void scheduleLiveSync() {
        if (!config.syncLootToServer()) return;
        if (state.getVerifiedUsername() == null) return;

        if (liveSyncPending.compareAndSet(false, true)) {
            executorService.schedule(() -> {
                try {
                    if (state.canSync()) uploadUnsyncedKills();
                } catch (Exception e) {
                    log.debug("Live sync failed: {}", e.getMessage());
                } finally {
                    liveSyncPending.set(false);
                }
            }, LIVE_SYNC_DEBOUNCE_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
        }
    }

    /**
     * Blocking, slot-free download of server kill history for {@code username}
     * into local storage. The caller is responsible for holding the sync slot
     * (so this never races a concurrent upload) and for scoping
     * {@code username} to the currently logged-in account.
     */
    void downloadHistoryBlocking(String username) {
        downloadHistoryBlocking(username, true);
    }

    /**
     * Blocking, slot-free download of server kill history for {@code username}
     * into local storage. The caller is responsible for holding the sync slot
     * (so this never races a concurrent upload) and for scoping
     * {@code username} to the currently logged-in account.
     *
     * @param userInitiated when {@code true}, verbose response logs are shown
     */
    void downloadHistoryBlocking(String username, boolean userInitiated) {
        if (username == null || username.isEmpty()) return;
        try {
            Map<String, LootStorageData.BossKillData> serverData =
                    apiClient.fetchKillHistoryFromServer(username, userInitiated);

            if (serverData != null && !serverData.isEmpty() && state.isLoggedIn() && storageManager.isFor(username)) {
                storageManager.mergeServerData(serverData, userInitiated);
                refreshLootDisplay(userInitiated);
            }
        } catch (Exception e) { log.debug("Failed to download kill history", e); }
    }

    public void uploadUnsyncedKills() {
        String username = state.getVerifiedUsername();
        if (username == null) return;

        // Atomically claim the sync slot so the scheduled task and a live-sync
        // can't both upload and double-count on the server.
        if (!state.tryStartSync()) return;

        webWorker.execute(() -> {
            try     { uploadUnsyncedKillsBlocking(username); }
            finally { state.endSync(); }
        });
    }

    /**
     * Blocking, slot-free batch upload of all unsynced kills for
     * {@code username}. The caller MUST already hold the sync slot (via
     * {@link RuneAlyticsState#tryStartSync()}) so this never double-uploads
     * alongside a live sync. Runs inline on the calling (background) thread.
     */
    void uploadUnsyncedKillsBlocking(String username) {
        if (username == null || username.isEmpty() || !storageManager.isFor(username)) return;
        try {
            uploadCompletions(username);
            Map<String, List<LootStorageData.KillRecord>> unsynced =
                    storageManager.getAllUnsyncedKills();

            if (unsynced.isEmpty()) return;

            final int BATCH_SIZE = 50;
            List<LootStorageData.KillRecord> batchBuffer = new ArrayList<>();
            Map<String, List<LootStorageData.KillRecord>> currentBatchMap = new HashMap<>();

            // Iterate by boss directly to avoid building large temporary maps
            for (Map.Entry<String, List<LootStorageData.KillRecord>> entry : unsynced.entrySet()) {
                String bossName = entry.getKey();
                List<LootStorageData.KillRecord> kills = new ArrayList<>(entry.getValue());

                for (LootStorageData.KillRecord kill : kills) {
                    currentBatchMap.computeIfAbsent(bossName, k -> new ArrayList<>()).add(kill);
                    batchBuffer.add(kill);

                    // When batch reaches limit, sync it. Each batch is a
                    // blocking HTTP round-trip, so the requests are naturally
                    // spaced out without an explicit inter-batch delay.
                    if (batchBuffer.size() >= BATCH_SIZE) {
                        processBatch(username, currentBatchMap);
                        // The rest stays saved for the next try, a minute from now.
                        if (apiClient.isWebsiteAway()) return;
                        batchBuffer.clear();
                        currentBatchMap.clear();
                    }
                }
            }

            // Sync any remaining kills in the final partial batch
            if (!batchBuffer.isEmpty()) {
                processBatch(username, currentBatchMap);
            }
        } catch (Exception e) {
            log.debug("Upload unsynced kills failed", e);
        } finally {
            // Trigger a UI refresh if the panel is open
            if (panel != null) {
                SwingUtilities.invokeLater(() -> panel.refreshDisplay());
            }
        }
    }

    /**
     * Runs the legacy loot sync steps inline (pull history + cleanup + upload
     * kills), scoped to {@code username}. The caller MUST hold the sync slot.
     * When {@code pull} is {@code false} (e.g. a logout flush) the
     * download/cleanup steps are skipped and only the upload runs, keeping the
     * operation fast.
     *
     * <p>RuneLite's own Loot Tracker file is intentionally NOT imported here —
     * it is read directly (and freshly, every sync) by
     * {@link LootSyncMergeService}, never copied into this plugin's local
     * cache or any temp file.</p>
     *
     * @param userInitiated when {@code true}, verbose response logs are shown;
     *                      when {@code false}, only essential debug info is logged
     */
    public void syncLegacyBlocking(String username, boolean pull, boolean userInitiated) {
        if (username == null || username.isEmpty()) return;

        if (pull) {
            downloadHistoryBlocking(username, userInitiated);
            cleanupZeroValueDrops();
        }
        uploadUnsyncedKillsBlocking(username);
    }

    /**
     * Helper to handle the actual API call and storage update for one batch.
     *
     * <p>The per-boss {@link LootStorageData.BossKillData} map is needed so the
     * client can populate {@code npc_id} / {@code prestige} on every kill —
     * those fields live on the boss record, not on individual kills.</p>
     */
    private long completionRetryAt;
    private int completionFailures;

    /** Kept apart from kills, so a website that can't take these yet doesn't hold loot up. */
    private void uploadCompletions(String username) {
        if (System.currentTimeMillis() < completionRetryAt) return;
        List<CompletionTracker.Completion> batch;
        while (storageManager.isFor(username)
                && username.equalsIgnoreCase(state.getVerifiedUsername())
                && !(batch = storageManager.pendingCompletions(100)).isEmpty()) {
            if (!apiClient.sendCompletions(batch)) {
                completionRetryAt = System.currentTimeMillis() + (30_000L << Math.min(6, completionFailures++));
                return;
            }
            completionFailures = 0;
            if (!storageManager.isFor(username)) return;
            storageManager.completionsSent(batch);
        }
    }

    private void processBatch(String username, Map<String, List<LootStorageData.KillRecord>> byBoss) throws IOException {
        if (!storageManager.isFor(username)) return;   // another character logged in
        LootStorageData data = storageManager.getCurrentData();
        Map<String, LootStorageData.BossKillData> bossLookup =
                data != null ? data.getBossKills() : Collections.emptyMap();

        // A pet or coins can join a kill while it is being sent: that kill has to go again.
        Map<LootStorageData.KillRecord, Integer> sent = new IdentityHashMap<>();
        synchronized (storageManager) {
            for (List<LootStorageData.KillRecord> kills : byBoss.values())
                for (LootStorageData.KillRecord kill : kills) sent.put(kill, kill.getDrops() == null ? 0 : kill.getDrops().size());
        }

        boolean ok = apiClient.bulkSyncKills(username, byBoss, bossLookup);
        if (ok && !storageManager.isFor(username)) return;
        if (ok) {
            for (Map.Entry<String, List<LootStorageData.KillRecord>> e : byBoss.entrySet()) {
                synchronized (storageManager) {
                    storageManager.markKillsSynced(e.getValue());
                    for (LootStorageData.KillRecord kill : e.getValue())
                        if (kill.getDrops() != null && kill.getDrops().size() != sent.get(kill)) kill.setSyncedToServer(false);
                }
            }
        } else {
            log.debug("[Loot] Upload failed, will retry: {}", byBoss.keySet());
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  DATA MANAGEMENT
    // ═════════════════════════════════════════════════════════════════════════

    public void loadFromStorage() {
        String username = storageManager.account();
        String norm = username == null ? null : username.toLowerCase();

        // Already showing this exact account's data — nothing to do (guards the
        // repeated local-player spawns within one session).
        if (norm != null && norm.equals(loadedAccount)) {
            return;
        }

        // First load this session, or a different account just logged in: drop
        // any cached copy belonging to the previous account before reloading so
        // we never display or sync one account's loot under another.
        if (norm == null || !storageManager.isFor(norm)) {
            storageManager.flushNow();
            storageManager.dropCache();
        }
        refreshLootDisplay(false);
        loadedAccount = norm;
    }

    /**
     * Clears the in-memory + on-screen loot when the player logs out, so the
     * panel resets to empty and the next login reloads that account's own data.
     *
     * <p>The current account's data is flushed to disk first, then the cache is dropped. Safe to call from
     * the client thread.</p>
     */
    public void resetForLogout() {
        storageManager.flushNow();   // persist the account we're leaving
        storageManager.dropCache();  // next login reloads the correct file

        bossKillStats.clear();
        hiddenDrops.clear();
        hiddenBosses.clear();
        loadedAccount = null;

        // Account isolation: pending KC observations and reward fingerprints
        // belong to the account that just left and must never apply to the
        // next login.
        killCountResolver.clear();
        rewardBatchDeduplicator.clear();
        lastPlayerLootTime.clear();

        if (panel != null) SwingUtilities.invokeLater(() -> panel.refreshDisplay());
    }

    /**
     * Rebuilds the in-memory {@code bossKillStats} display cache from whatever
     * is currently in {@link LootStorageManager}, purging empty placeholder
     * entries in the process.
     *
     * <p>Must be called after anything writes to {@link LootStorageData}
     * outside of this manager's own kill-recording methods — e.g. after
     * {@link LootSyncMergeService} applies a merge directly to storage —
     * otherwise the panel keeps rendering a stale snapshot until the next
     * login.</p>
     */
    public void refreshFromStorage() {
        refreshLootDisplay(false);
    }

    public void refreshFromStorage(boolean manualSync) {
        refreshLootDisplay(manualSync);
    }

    private void refreshLootDisplay(boolean manualSync) {
        LootStorageData data = storageManager.getCurrentData();

        // Always restore the persisted RuneAlytics-specific ignore list.
        rehydrateHiddenDrops();
        rehydrateHiddenBosses();

        if (data == null) {
            bossKillStats.clear();
            if (panel != null) SwingUtilities.invokeLater(() -> panel.refreshDisplay());
            return;
        }

        // One client-thread hop for the whole dataset; a per-kill hop is too
        // slow against a large history. Kept outside synchronized(storageManager)
        // because it dispatches onto the client thread.
        boolean backfilled = backfillAllMissingDropValues(data);

        boolean migrated;
        boolean clearedDeletedItems;
        boolean purgedPlaceholders = false;
        List<BossKillStats> statsSnapshot;

        synchronized (storageManager) {
            if (data.getBossKills().isEmpty()) {
                bossKillStats.clear();
                if (panel != null) SwingUtilities.invokeLater(() -> panel.refreshDisplay());
                return;
            }

            // Re-canonicalise storage keys.
            // Handles data written before normalizeBossName() stripped <col=...>
            // markup or gained the Mokhaiotl branch.
            migrated = migrateBossKillKeys(data);

            // Clean up deleted items from storage - removes any dropped items that
            // should have been deleted but persisted (e.g. if deleted before being
            // synced). This ensures deleted items don't reappear when syncing.
            clearedDeletedItems = cleanupDeletedItemsFromStorage(data);

            bossKillStats.clear();

            List<String> emptyPlaceholderKeys = new ArrayList<>();

            for (Map.Entry<String, LootStorageData.BossKillData> entry : data.getBossKills().entrySet()) {
                LootStorageData.BossKillData bd = entry.getValue();

                // Skip placeholder entries: 0 kill count and no recorded drops.
                // These can show up as empty rows on the panel (e.g. a source the
                // merge saw on the website/RuneLite side with no actual loot).
                // Note: a non-empty kills list with no actual kill count/drops in
                // it doesn't count as "real" data, so this checks effective totals
                // rather than just list emptiness.
                boolean hasDrops = bd.getAggregatedDrops() != null
                        && bd.getAggregatedDrops().values().stream()
                                .anyMatch(d -> d.getTotalQuantity() > 0);
                int effectiveKillCount = Math.max(bd.getKillCount(),
                        bd.getKills() != null ? bd.getKills().size() : 0);
                if (effectiveKillCount <= 0 && !hasDrops) {
                    emptyPlaceholderKeys.add(entry.getKey());
                    continue;
                }

                BossKillStats stats = new BossKillStats(bd.getNpcName(), bd.getNpcId());
                stats.setManualSync(manualSync);
                stats.setPrestige(bd.getPrestige());

                if (bd.getKills() != null && !bd.getKills().isEmpty()) {
                    for (LootStorageData.KillRecord kr : bd.getKills()) {
                        stats.addKill(kr);
                    }

                    if (stats.getKillCount() != bd.getKillCount()) {
                        stats.setKillCount(bd.getKillCount());
                    }
                } else {
                    stats.setKillCount(bd.getKillCount());
                }

                // Sources synced purely via the website/RuneLite-tracker merge
                // have aggregated drop totals but no per-kill records — without
                // this, BossKillStats.getAggregatedDrops() (which sums killHistory)
                // would come back empty and the panel would show "No drops
                // recorded yet" even though real totals exist.
                boolean usingPreloadedDrops = hasDrops
                        && (bd.getKills() == null || bd.getKills().isEmpty());
                if (hasDrops) {
                    List<BossKillStats.AggregatedDrop> preloaded = new ArrayList<>();
                    long preloadedValue = 0;
                    for (LootStorageData.AggregatedDrop agg : bd.getAggregatedDrops().values()) {
                        if (agg.getTotalQuantity() <= 0) continue;
                        BossKillStats.AggregatedDrop pd = new BossKillStats.AggregatedDrop(
                                agg.getItemId(), agg.getItemName(),
                                agg.getTotalQuantity(), agg.getTotalValue(), agg.getDropCount(),
                                agg.getGePrice(), agg.getHighAlch());
                        pd.setPet(agg.isPet());
                        preloaded.add(pd);
                        preloadedValue += agg.getTotalValue();
                    }
                    stats.setPreloadedDrops(preloaded);
                    if (usingPreloadedDrops) stats.setTotalLootValue(preloadedValue);
                }

                // Drop objects are shared with bd.getKills(), so the backfill pass
                // above already mutated the persisted records in place — just
                // bring the persisted total in line with what was recomputed.
                bd.setTotalLootValue(stats.getTotalLootValue());

                bossKillStats.put(stats.getNpcName(), stats);
            }

            // Purge empty placeholder entries (0 kill count, no drops) directly
            // from persisted storage so they don't keep re-appearing on every
            // refresh or get re-uploaded on the next sync.
            if (!emptyPlaceholderKeys.isEmpty()) {
                for (String key : emptyPlaceholderKeys) data.getBossKills().remove(key);
                purgedPlaceholders = true;
            }

            statsSnapshot = new ArrayList<>(bossKillStats.values());
        }

        // Persist once, outside the loop, if any drop's value was backfilled,
        // empty placeholder entries were purged, boss keys were migrated, or
        // deleted items were cleaned up.
        if (backfilled || purgedPlaceholders || migrated || clearedDeletedItems) {
            storageManager.scheduleSave();
        }

        if (panel != null) {
            SwingUtilities.invokeLater(() -> panel.reconcileBulkUpdate(statsSnapshot));
        }
    }

    /**
     * Re-canonicalises every stored boss key through the current
     * {@link #normalizeBossName} rules,
     * merging any entry whose stored key no longer matches its canonical
     * name into the canonical entry. Runs once per load so historical data written under
     * older (buggier) normalisation rules self-heals.
     *
     * @return true if any key was renamed, merged, or removed
     */
    private boolean migrateBossKillKeys(LootStorageData data) {
        Map<String, LootStorageData.BossKillData> bossKills = data.getBossKills();
        List<String> keysSnapshot = new ArrayList<>(bossKills.keySet());
        boolean changed = false;

        for (String rawKey : keysSnapshot) {
            LootStorageData.BossKillData bd = bossKills.get(rawKey);
            if (bd == null) continue; // already merged away earlier in this pass

            String canonical = normalizeBossName(rawKey);

            if (!canonical.equals(rawKey)) {
                bd.setNpcName(canonical);
                LootStorageData.BossKillData existing = bossKills.get(canonical);
                if (existing != null && existing != bd) {
                    mergeBossKillData(existing, bd);
                    bossKills.remove(rawKey);
                } else {
                    bossKills.remove(rawKey);
                    bossKills.put(canonical, bd);
                }
                changed = true;
            }
        }

        return changed;
    }

    /** Folds {@code from} into {@code into}, summing counts/values and combining drop history. */
    private static void mergeBossKillData(LootStorageData.BossKillData into, LootStorageData.BossKillData from) {
        into.setKillCount(into.getKillCount() + from.getKillCount());
        into.setTotalLootValue(into.getTotalLootValue() + from.getTotalLootValue());
        into.setPrestige(Math.max(into.getPrestige(), from.getPrestige()));

        if (from.getKills() != null) into.getKills().addAll(from.getKills());

        if (from.getAggregatedDrops() != null) {
            for (Map.Entry<Integer, LootStorageData.AggregatedDrop> e : from.getAggregatedDrops().entrySet()) {
                LootStorageData.AggregatedDrop existing = into.getAggregatedDrops().get(e.getKey());
                LootStorageData.AggregatedDrop add = e.getValue();
                if (existing == null) {
                    into.getAggregatedDrops().put(e.getKey(), add);
                } else {
                    existing.setTotalQuantity(existing.getTotalQuantity() + add.getTotalQuantity());
                    existing.setDropCount(existing.getDropCount() + add.getDropCount());
                    existing.setTotalValue(existing.getTotalValue() + add.getTotalValue());
                }
            }
        }
    }

    /**
     * Removes deleted items from all kill records in storage. Prevents deleted
     * items from reappearing when server data is merged back during sync.
     *
     * @return true if any deleted items were found and removed
     */
    private boolean cleanupDeletedItemsFromStorage(LootStorageData data) {
        Map<String, Set<Integer>> deletedByBoss = data.getDeletedDropsByBoss();
        if (deletedByBoss == null || deletedByBoss.isEmpty()) return false;

        boolean removed = false;
        for (LootStorageData.BossKillData bossData : data.getBossKills().values()) {
            Set<Integer> deleted = deletedByBoss.get(bossData.getNpcName());
            if (deleted == null || deleted.isEmpty()) continue;

            boolean bossChanged = false;

            // Remove deleted items from all kill records
            if (bossData.getKills() != null) {
                for (LootStorageData.KillRecord kill : bossData.getKills()) {
                    if (kill.getDrops() != null) {
                        bossChanged |= kill.getDrops().removeIf(drop -> deleted.contains(drop.getItemId()));
                    }
                }
            }

            // Remove deleted items from aggregated drops
            if (bossData.getAggregatedDrops() != null) {
                for (int itemId : deleted) {
                    if (bossData.getAggregatedDrops().remove(itemId) != null)
                        bossChanged = true;
                }
            }

            if (bossChanged) {
                bossData.setTotalLootValue(recalculateBossTotalValue(bossData));
                removed = true;
            }
        }

        return removed;
    }

    /** Sums remaining drop values after a deleted-item purge. */
    private static long recalculateBossTotalValue(LootStorageData.BossKillData bossData) {
        long remaining = 0;
        if (bossData.getKills() != null && !bossData.getKills().isEmpty()) {
            for (LootStorageData.KillRecord kill : bossData.getKills()) {
                if (kill.getDrops() == null) continue;
                for (LootStorageData.DropRecord drop : kill.getDrops()) {
                    remaining += drop.getTotalValue();
                }
            }
            return remaining;
        }
        if (bossData.getAggregatedDrops() != null) {
            for (LootStorageData.AggregatedDrop agg : bossData.getAggregatedDrops().values()) {
                remaining += agg.getTotalValue();
            }
        }
        return remaining;
    }

    /**
     * Re-resolves GE price / high alch / total value for every drop stored as 0.
     * Mutates the drop records in place.
     *
     * <p>Runs the whole scan inside a single {@link ClientThread#invoke} call;
     * ItemManager's composition/price lookups must run on the client thread.</p>
     *
     * @return true if any drop's value was recomputed
     */
    private boolean backfillAllMissingDropValues(LootStorageData data) {
        boolean[] changed = { false };
        clientThread.invoke(() -> {
            // Synchronize on storageManager so background refreshes/merges can't
            // concurrently mutate the boss/kill/drop collections during the scan.
            synchronized (storageManager) {
                for (LootStorageData.BossKillData bd : new ArrayList<>(data.getBossKills().values())) {
                    if (bd == null) continue;
                    for (LootStorageData.KillRecord kr : bd.getKills() != null
                            ? new ArrayList<>(bd.getKills()) : Collections.<LootStorageData.KillRecord>emptyList()) {
                        if (kr.getDrops() == null) continue;

                        // A backfill failure (e.g. an unresolvable legacy item id)
                        // must never block the rest of the scan.
                        try {
                            for (LootStorageData.DropRecord drop : new ArrayList<>(kr.getDrops())) {
                                if (drop.getItemId() <= 0 || drop.getGePrice() > 0) continue;

                                int gePrice = ItemValueResolver.perItemGeValue(itemManager, drop.getItemId());
                                if (gePrice <= 0) continue;

                                drop.setGePrice(gePrice);
                                if (drop.getHighAlch() <= 0) {
                                    ItemComposition comp = itemManager.getItemComposition(drop.getItemId());
                                    if (comp != null) drop.setHighAlch(comp.getHaPrice());
                                }
                                if (drop.getItemName() == null || drop.getItemName().isEmpty()) {
                                    ItemComposition comp = itemManager.getItemComposition(drop.getItemId());
                                    if (comp != null) drop.setItemName(comp.getName());
                                }
                                drop.setTotalValue((long) gePrice * drop.getQuantity());
                                changed[0] = true;

                                // aggregatedDrops is a separate persisted snapshot
                                // (per-item rows the panel reads via
                                // getStorageDropsForBoss), seeded from the first
                                // drop and not updated by later corrections. Patch
                                // the matching aggregate entry so it matches the
                                // corrected drop.
                                LootStorageData.AggregatedDrop agg =
                                        bd.getAggregatedDrops() != null
                                                ? bd.getAggregatedDrops().get(drop.getItemId())
                                                : null;
                                if (agg != null) {
                                    if (agg.getGePrice() <= 0)  agg.setGePrice(drop.getGePrice());
                                    if (agg.getHighAlch() <= 0) agg.setHighAlch(drop.getHighAlch());
                                }
                            }
                        } catch (Exception ex) {
                            log.debug("[Loot] Backfill failed for a drop in '{}': {}", bd.getNpcName(), ex.getMessage());
                        }
                    }

                    // Merge-only sources (e.g. RuneLite-tracker / website import)
                    // have aggregated totals but no per-kill records, so the loop
                    // above never touches them — resolve their price fields here
                    // directly so they don't sit at 0gp forever.
                    if (bd.getAggregatedDrops() == null) continue;
                    for (LootStorageData.AggregatedDrop agg : bd.getAggregatedDrops().values()) {
                        if (agg.getItemId() <= 0 || agg.getGePrice() > 0) continue;
                        try {
                            int gePrice = ItemValueResolver.perItemGeValue(itemManager, agg.getItemId());
                            if (gePrice <= 0) continue;

                            agg.setGePrice(gePrice);
                            ItemComposition comp = itemManager.getItemComposition(agg.getItemId());
                            if (comp != null) {
                                if (agg.getHighAlch() <= 0) agg.setHighAlch(comp.getHaPrice());
                                if (agg.getItemName() == null || agg.getItemName().isEmpty())
                                    agg.setItemName(comp.getName());
                            }
                            agg.setTotalValue((long) gePrice * agg.getTotalQuantity());
                            changed[0] = true;
                        } catch (Exception ex) {
                            log.debug("[Loot] Backfill failed for aggregated drop in '{}': {}",
                                    bd.getNpcName(), ex.getMessage());
                        }
                    }
                }
            }
        });
        return changed[0];
    }

    /**
     * Hides aggregated drops that are genuinely worth nothing (zero GE price
     * <em>and</em> zero high-alch, after a final re-resolve attempt) using the
     * existing per-item hide flag — never deletes anything from storage.
     *
     * <p>This intentionally never mutates {@code KillRecord}/{@code DropRecord}
     * history: {@link ClientThread#invoke} only blocks the caller while the
     * client thread is reachable, and on the very first tick after login (or
     * if the item/GE price cache hasn't populated yet) {@code ItemManager} can
     * legitimately return 0 for everything it's asked about. Treating that as
     * "confirmed worthless" and deleting the underlying drop records would
     * destroy real kill history on a cache miss, with no way to recover it
     * (storage is overwritten in place, no backup is kept). Hiding is fully
     * reversible from the panel and never touches {@code totalLootValue} or
     * kill history, so a bad resolve has zero blast radius.</p>
     */
    public void cleanupZeroValueDrops() {
        LootStorageData data = storageManager.getCurrentData();
        if (data == null || data.getBossKills().isEmpty()) return;

        for (String npcName : data.getBossKills().keySet()) {
            // Thieving / skilling loot (coins, untradeable coin pouches, seeds) is
            // legitimately zero-GE value — never auto-hide it, or the entry renders
            // "No drops recorded yet". Also reverse any earlier auto-hide so these
            // sources show their loot again.
            boolean lowValueSource = isPickpocketSource(npcName) || isSkillingSource(npcName);

            for (BossKillStats.AggregatedDrop drop : getStorageDropsForBoss(npcName)) {
                if (drop.isPet() || drop.getItemId() <= 0) continue;

                if (lowValueSource) {
                    // Always show drops from skilling/pickpocket sources regardless of value.
                    // Thieving/farming/fishing naturally produce low-value or zero-value items
                    // (coins, coin pouches, seeds, etc.) that are legitimately valuable to track.
                    // Reverse any earlier auto-hide so items always show.
                    if (isDropHidden(npcName, drop.getItemId()))
                        unhideDropForNpc(npcName, drop.getItemId());
                    continue;
                }

                if (isDropHidden(npcName, drop.getItemId())) continue;
                if (drop.getGePrice() <= 0 && drop.getHighAlchValue() <= 0) {
                    hideDropForNpc(npcName, drop.getItemId());
                }
            }
        }
    }

    public Map<String, BossKillStats> getBossKillStats() {
        return Collections.unmodifiableMap(bossKillStats);
    }

    /**
     * Get the current BossKillStats for a specific boss.
     * Returns the cached stats object, which reflects all in-memory mutations
     * (deletes, updates) that haven't necessarily been synced yet.
     */
    public BossKillStats getBossKillStats(String npcName) {
        return bossKillStats.get(npcName);
    }

    public List<BossKillStats.AggregatedDrop> getStorageDropsForBoss(String npcName) {
        LootStorageData data = storageManager.getCurrentData();
        if (data == null) return Collections.emptyList();

        LootStorageData.BossKillData bd = data.getBossKills().get(npcName);
        if (bd == null || bd.getAggregatedDrops() == null || bd.getAggregatedDrops().isEmpty())
            return Collections.emptyList();

        // Get deleted items for this boss to filter them out
        Set<Integer> deletedItems = data.getDeletedDropsByBoss().get(npcName);

        List<BossKillStats.AggregatedDrop> result = new ArrayList<>();
        for (LootStorageData.AggregatedDrop agg : bd.getAggregatedDrops().values()) {
            // Skip deleted items
            if (deletedItems != null && deletedItems.contains(agg.getItemId()))
                continue;

            BossKillStats.AggregatedDrop drop = new BossKillStats.AggregatedDrop(
                    agg.getItemId(),
                    agg.getItemName(),
                    agg.getTotalQuantity(),
                    agg.getTotalValue(),
                    agg.getDropCount(),
                    agg.getGePrice(),
                    agg.getHighAlch());
            drop.setPet(agg.isPet());

            // Use zero GE price + zero high-alch as an EDT-safe proxy for
            // "untradeable"; ItemManager.getItemComposition() requires the
            // client thread and throws from the EDT.
            boolean likelyUntradeable = !agg.isPet()
                    && agg.getGePrice() == 0
                    && agg.getHighAlch() == 0;
            drop.setUntradeable(likelyUntradeable);

            result.add(drop);
        }

        // Pets first, then likely-untradeables (zero GE + alch value), then
        // by total value descending.
        result.sort((a, b) -> {
            if (a.isPet()         != b.isPet())         return a.isPet()         ? -1 : 1;
            if (a.isUntradeable() != b.isUntradeable()) return a.isUntradeable() ? -1 : 1;
            return Long.compare(b.getTotalValue(), a.getTotalValue());
        });
        return result;
    }

    public List<BossKillStats> getAllBossStats() {
        return new ArrayList<>(bossKillStats.values());
    }

    public void clearAllData() {
        bossKillStats.clear();
        hiddenDrops.clear();
        lastPlayerLootTime.clear();
        storageManager.clearData();

        // After clearing, the plugin keeps no cache/temp file for this
        // account — the next sync reads only RuneLite's own Loot Tracker file
        // (live, scoped to this username) and pushes those totals to the
        // server to catch it up.
        if (panel != null) SwingUtilities.invokeLater(() -> panel.refreshDisplay());
        notifyDataRefresh();
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  RUNELITE LOOT TRACKER IMPORT
    // ═════════════════════════════════════════════════════════════════════════

    /**
     * Sums recorded quantity per item id across every kill already stored for
     * a boss, regardless of how it got there (live tracking, server merge, or
     * a prior RuneLite import). Used to diff against RuneLite's cumulative
     * loot-tracker totals so re-running the import never re-adds loot we
     * already have.
     */
    private Map<Integer, Integer> sumItemQuantities(LootStorageData data, String bossName) {
        Map<Integer, Integer> totals = new HashMap<>();
        LootStorageData.BossKillData bd = data.getBossKills().get(bossName);
        if (bd == null || bd.getKills() == null) return totals;

        for (LootStorageData.KillRecord kr : bd.getKills()) {
            if (kr.getDrops() == null) continue;
            for (LootStorageData.DropRecord drop : kr.getDrops())
                totals.merge(drop.getItemId(), drop.getQuantity(), Integer::sum);
        }
        return totals;
    }

    public java.io.File findRuneLiteLootFile(String username) {
        java.io.File base   = net.runelite.client.RuneLite.RUNELITE_DIR;
        String       uLower = username.toLowerCase().replace(" ", "_");

        java.io.File profiles2 = new java.io.File(base, "profiles2");
        if (profiles2.isDirectory()) {
            java.io.File extracted = extractLootFromProfiles2(profiles2, username);
            if (extracted != null) return extracted;
        }

        java.io.File ltDir = new java.io.File(base, "loottracker");
        if (ltDir.isDirectory()) {
            for (String c : new String[]{
                    username + ".json", uLower + ".json",
                    username.replace(" ", "_") + ".json"}) {
                java.io.File f = new java.io.File(ltDir, c);
                if (f.isFile()) return f;
            }
            java.io.File[] sub = ltDir.listFiles(f -> f.getName().endsWith(".json"));
            if (sub != null)
                for (java.io.File f : sub)
                    if (f.getName().toLowerCase().replace(" ", "_").contains(uLower))
                        return f;
        }

        java.io.File rootJson = new java.io.File(base, "loottracker.json");
        if (rootJson.isFile()) return rootJson;

        java.io.File[] rootFiles = base.listFiles(f ->
                f.isFile() && f.getName().endsWith(".json")
                        && f.getName().toLowerCase().contains("loot")
                        && !f.getName().toLowerCase().contains("runealytics"));
        if (rootFiles != null && rootFiles.length > 0) return rootFiles[0];

        return null;
    }

    private java.io.File extractLootFromProfiles2(java.io.File profiles2, String username) {
        java.io.File[] propFiles = profiles2.listFiles(f ->
                f.isFile() && f.getName().endsWith(".properties"));

        if (propFiles == null || propFiles.length == 0) return null;

        // Scope to the requested account. RuneLite stores EVERY account's loot
        // in the same files, namespaced by an opaque rsprofile key; without this
        // filter we would import other players' loot that shares this PC.
        final String normalizedTarget =
                CurrentPlayerIdentityService.normalizeUsername(username);
        if (normalizedTarget == null || normalizedTarget.isEmpty()) {
            return null;
        }

        java.util.Arrays.sort(propFiles,
                (a, b) -> Long.compare(b.lastModified(), a.lastModified()));

        com.google.gson.JsonArray allRecords = new com.google.gson.JsonArray();

        for (java.io.File propFile : propFiles) {
            try {
                java.util.Properties props = new java.util.Properties();
                try (java.io.InputStreamReader isr = new java.io.InputStreamReader(
                        new java.io.FileInputStream(propFile),
                        java.nio.charset.StandardCharsets.UTF_8)) {
                    props.load(isr);
                }

                // Build the full rsprofile-key → account map for this file, then
                // pick the key(s) that belong to the target account. Loot under
                // any other key must be ignored.
                java.util.Map<String, String> keyToAccount = profileKeyDisplayNames(props);
                java.util.Set<String> matchingKeys = new java.util.HashSet<>();
                for (java.util.Map.Entry<String, String> e : keyToAccount.entrySet()) {
                    if (normalizedTarget.equals(e.getValue())) matchingKeys.add(e.getKey());
                }

                if (matchingKeys.isEmpty()) {
                    continue;
                }

                for (String key : props.stringPropertyNames()) {
                    if (!key.startsWith("loottracker.rsprofile.")) continue;
                    int dropsIdx = key.indexOf(".drops_", "loottracker.rsprofile.".length());
                    if (dropsIdx < 0) continue;

                    String rsKey = key.substring("loottracker.rsprofile.".length(), dropsIdx);
                    if (!matchingKeys.contains(rsKey)) {
                        // Belongs to a different account on this PC — skip it.
                        continue;
                    }

                    String val = props.getProperty(key);
                    if (val == null || val.isEmpty()) continue;

                    try {
                        com.google.gson.JsonObject lootData =
                                new com.google.gson.JsonParser().parse(val).getAsJsonObject();

                        String name  = lootData.has("name")  ? lootData.get("name").getAsString()  : "Unknown";
                        String type  = lootData.has("type")  ? lootData.get("type").getAsString()  : "NPC";
                        int    kills = lootData.has("kills") ? lootData.get("kills").getAsInt()    : 0;

                        if (!lootData.has("drops") || !lootData.get("drops").isJsonArray()) continue;

                        com.google.gson.JsonArray flatDrops = lootData.getAsJsonArray("drops");
                        com.google.gson.JsonArray dropObjs  = new com.google.gson.JsonArray();
                        for (int i = 0; i + 1 < flatDrops.size(); i += 2) {
                            int itemId = flatDrops.get(i).getAsInt();
                            int qty    = flatDrops.get(i + 1).getAsInt();
                            if (itemId <= 0 || qty <= 0) continue;

                            com.google.gson.JsonObject dropObj = new com.google.gson.JsonObject();
                            dropObj.addProperty("id",  itemId);
                            dropObj.addProperty("qty", qty);
                            dropObjs.add(dropObj);
                        }

                        if (dropObjs.size() == 0) continue;

                        com.google.gson.JsonObject record = new com.google.gson.JsonObject();
                        record.addProperty("name",      name);
                        record.addProperty("killCount", kills);
                        record.addProperty("type",      type);
                        record.add("drops", dropObjs);
                        allRecords.add(record);
                    } catch (Exception e) {
                        log.debug("profiles2: failed to parse entry {} – {}", key, e.getMessage());
                    }
                }
            } catch (Exception e) {
                log.debug("profiles2: skipping {} – {}", propFile.getName(), e.getMessage());
            }
        }

        if (allRecords.size() == 0) {
            return null;
        }

        try {
            java.io.File tmp = java.io.File.createTempFile("runealytics-rl-import-", ".json");
            tmp.deleteOnExit();
            try (java.io.FileWriter fw = new java.io.FileWriter(tmp,
                    java.nio.charset.StandardCharsets.UTF_8)) {
                gson.toJson(allRecords, fw);
            }
            return tmp;
        } catch (Exception e) {
            log.debug("Failed to write profiles2 loot temp file", e);
            return null;
        }
    }

    /**
     * Builds the {@code rsprofile-key → normalized account name} map from all
     * {@code rsprofile.rsprofile.<KEY>.displayName} properties in {@code props}.
     * Mirrors {@link DefaultRuneLiteLootTrackerReader} so the legacy per-kill
     * import is scoped to the same account as the absolute-merge reader and
     * never leaks other players' loot.
     */
    private java.util.Map<String, String> profileKeyDisplayNames(java.util.Properties props) {
        java.util.Map<String, String> map = new java.util.HashMap<>();
        if (props == null) return map;

        final String prefix = "rsprofile.rsprofile.";
        final String suffix = ".displayName";

        for (String key : props.stringPropertyNames()) {
            if (!key.startsWith(prefix) || !key.endsWith(suffix)) continue;

            String rsKey = key.substring(prefix.length(), key.length() - suffix.length());
            if (rsKey.isEmpty() || rsKey.contains(".")) continue; // guard nested keys

            String normalized =
                    CurrentPlayerIdentityService.normalizeUsername(props.getProperty(key));
            if (normalized != null) map.put(rsKey, normalized);
        }
        return map;
    }

    public String importFromRuneLiteLootTracker(String username) {
        return importFromRuneLiteLootTracker(username, null);
    }

    public String importFromRuneLiteLootTracker(String username, java.io.File manualFile) {
        java.io.File dataFile = (manualFile != null) ? manualFile : findRuneLiteLootFile(username);

        if (dataFile == null)
            return "__CHOOSE_FILE__:" + net.runelite.client.RuneLite.RUNELITE_DIR.getAbsolutePath();

        try {
            String json = new String(java.nio.file.Files.readAllBytes(dataFile.toPath()));
            com.google.gson.JsonArray records = new com.google.gson.JsonParser().parse(json).getAsJsonArray();

            LootStorageData currentLoaded = storageManager.getCurrentData();
            if (currentLoaded == null) currentLoaded = storageManager.loadData();
            final LootStorageData current = currentLoaded;

            Map<String, Set<Integer>> existingKCsByBoss = new HashMap<>();
            for (Map.Entry<String, LootStorageData.BossKillData> entry : current.getBossKills().entrySet()) {
                Set<Integer> kcs = new HashSet<>();
                if (entry.getValue().getKills() != null)
                    for (LootStorageData.KillRecord kr : entry.getValue().getKills())
                        kcs.add(kr.getKillNumber());
                existingKCsByBoss.put(normalizeBossName(entry.getKey()), kcs);
            }

            // ItemManager composition/price lookups read the client's
            // item-definition cache and must run on the client thread. This
            // method is invoked off the client thread (panel executor), so the
            // whole record-build pass runs in a single client-thread hop,
            // blocking until it finishes.
            final int[] tally = new int[4]; // [0]=imported [1]=dupes [2]=noDrops [3]=bosses
            final String[] importError = { null };
            final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);

            clientThread.invoke(() -> {
            int importedKills = 0, skippedDupes = 0, skippedNoDrops = 0, importedBosses = 0;
            try {
            for (int i = 0; i < records.size(); i++) {
                com.google.gson.JsonObject rec = records.get(i).getAsJsonObject();

                String rawName  = rec.has("name") ? rec.get("name").getAsString() : "Unknown";
                String bossName = normalizeBossName(rawName);

                int recKC = 0;
                if (rec.has("killCount")) recKC = rec.get("killCount").getAsInt();
                else if (rec.has("kills")) recKC = rec.get("kills").getAsInt();

                if (!rec.has("drops") || !rec.get("drops").isJsonArray()) { skippedNoDrops++; continue; }

                // RuneLite's loot-tracker file stores *cumulative* totals per
                // item since it started tracking that boss — not a per-kill
                // breakdown. Sum the reported quantities per item first.
                Map<Integer, Integer> reportedQty = new HashMap<>();
                com.google.gson.JsonArray dropsArr = rec.getAsJsonArray("drops");
                for (int d = 0; d < dropsArr.size(); d++) {
                    com.google.gson.JsonObject dropObj = dropsArr.get(d).getAsJsonObject();
                    int itemId = dropObj.has("id") ? dropObj.get("id").getAsInt() : 0;
                    int qty    = dropObj.has("qty") ? dropObj.get("qty").getAsInt() : 1;
                    if (itemId <= 0 || qty <= 0) continue;
                    reportedQty.merge(itemId, qty, Integer::sum);
                }

                if (reportedQty.isEmpty()) { skippedNoDrops++; continue; }

                // Comparing against a single killCount/KC number is unreliable
                // (live tracking and prior imports may already hold some of
                // this loot under different kill numbers). Instead diff against
                // what we already have on a per-item basis and only bring in
                // the shortfall — this is what makes repeat imports safe to
                // run (e.g. every Sync) without re-adding loot we already have.
                Map<Integer, Integer> currentQty = sumItemQuantities(current, bossName);

                List<LootStorageData.DropRecord> drops = new ArrayList<>();
                for (Map.Entry<Integer, Integer> e : reportedQty.entrySet()) {
                    int itemId   = e.getKey();
                    int delta    = e.getValue() - currentQty.getOrDefault(itemId, 0);
                    if (delta <= 0) continue;

                    // Imported records only carry id/qty — resolve name and
                    // value the same way a live drop does.
                    ItemComposition comp = itemManager.getItemComposition(itemId);
                    int  gePrice    = ItemValueResolver.perItemGeValue(itemManager, itemId);
                    long totalValue = (long) gePrice * delta;

                    LootStorageData.DropRecord dr = new LootStorageData.DropRecord();
                    dr.setItemId(itemId);
                    dr.setItemName(comp.getName());
                    dr.setQuantity(delta);
                    dr.setGePrice(gePrice);
                    dr.setHighAlch(comp.getHaPrice());
                    dr.setTotalValue(totalValue);
                    dr.setHidden(false);
                    drops.add(dr);
                }

                if (drops.isEmpty()) { skippedDupes++; continue; }

                int npcId = 0;
                boolean isNewBoss = !existingKCsByBoss.containsKey(bossName);

                BossKillStats stats = bossKillStats.computeIfAbsent(
                        bossName, k -> new BossKillStats(bossName, npcId));

                // Bump KC up to RuneLite's reported count when it's ahead (first
                // import of a boss); otherwise just append one synthetic
                // "backfill" kill so the kill number stays unique/monotonic.
                int killNumber = Math.max(stats.getKillCount() + 1, recKC);

                LootStorageData.KillRecord killRecord = new LootStorageData.KillRecord();
                killRecord.setKillNumber(killNumber);
                killRecord.setTimestamp(System.currentTimeMillis());
                killRecord.setWorld(0);
                killRecord.setCombatLevel(0);
                killRecord.setDrops(drops);
                killRecord.setSyncedToServer(false); // picked up by the next batch
                killRecord.setGameMode(state.getCurrentGameMode());
                killRecord.setAccountType(state.getCurrentAccountSubtype());

                stats.addKill(killRecord);

                storageManager.addKill(bossName, npcId, 0, killNumber, 0, 0, drops);
                existingKCsByBoss.computeIfAbsent(bossName, k -> new HashSet<>()).add(killNumber);

                importedKills++;
                if (isNewBoss) importedBosses++;
            }
            } catch (Exception ex) {
                importError[0] = ex.getMessage();
                log.debug("RuneLite import: record-build pass failed", ex);
            } finally {
                tally[0] = importedKills;
                tally[1] = skippedDupes;
                tally[2] = skippedNoDrops;
                tally[3] = importedBosses;
                latch.countDown();
            }
            });

            if (!latch.await(20, java.util.concurrent.TimeUnit.SECONDS)) {
                return "Import failed: timed out resolving item data — make sure you are logged in, then try again.";
            }
            if (importError[0] != null) {
                return "Import failed: " + importError[0];
            }

            if (tally[0] > 0) {
                storageManager.saveData();
                cleanupZeroValueDrops();
                SwingUtilities.invokeLater(() -> { if (panel != null) panel.refreshDisplay(); });
            }

            return String.format(
                    "Import complete!\n\n"
                            + "Kills imported  : %d\n"
                            + "New bosses      : %d\n"
                            + "Skipped (dupes) : %d already tracked\n"
                            + "Skipped (empty) : %d had no drop data\n\n"
                            + "Source: %s",
                    tally[0], tally[3], tally[1], tally[2],
                    dataFile.getName());
        } catch (Exception e) {
            log.debug("Failed to import RuneLite loot data", e);
            return "Import failed: " + e.getMessage();
        }
    }

    public boolean isDropHidden(String npcName, int itemId) {
        Set<Integer> h = hiddenDrops.get(npcName);
        return h != null && h.contains(itemId);
    }

    public void hideDropForNpc(String npcName, int itemId) {
        hiddenDrops.computeIfAbsent(npcName, k -> ConcurrentHashMap.newKeySet()).add(itemId);
        persistHiddenDrops();
    }

    public void unhideDropForNpc(String npcName, int itemId) {
        Set<Integer> h = hiddenDrops.get(npcName);
        if (h != null) {
            h.remove(itemId);
            if (h.isEmpty()) hiddenDrops.remove(npcName);
            persistHiddenDrops();
        }
    }

    /**
     * Permanently delete an item from a boss's loot history.
     * Removes the item from all kill records for that boss and recalculates totals.
     * Updates both storage and in-memory cache.
     * Tracks deletion so deleted items don't reappear during sync.
     */
    public void deleteDropForNpc(String npcName, int itemId) {
        LootStorageData data = storageManager.getCurrentData();
        if (data == null) return;

        LootStorageData.BossKillData bossData = data.getBossKills().get(npcName);
        if (bossData == null) return;

        long totalValueRemoved = 0;

        // Remove from all kill records in storage
        for (LootStorageData.KillRecord kill : bossData.getKills()) {
            for (Iterator<LootStorageData.DropRecord> it = kill.getDrops().iterator(); it.hasNext(); ) {
                LootStorageData.DropRecord drop = it.next();
                if (drop.getItemId() == itemId) {
                    totalValueRemoved += drop.getTotalValue();
                    it.remove();
                }
            }
        }

        // Merge-only sources (website / RuneLite tracker) have aggregated
        // totals but no per-kill records — fall back to the aggregate value
        // so the displayed total actually drops.
        LootStorageData.AggregatedDrop removedAgg = bossData.getAggregatedDrops().get(itemId);
        if (totalValueRemoved == 0 && removedAgg != null) {
            totalValueRemoved = removedAgg.getTotalValue();
        }

        // Also update the in-memory BossKillStats cache so panel sees the change
        BossKillStats stats = bossKillStats.get(npcName);
        if (stats != null) {
            List<LootStorageData.KillRecord> killHistory = stats.getKillHistory();
            if (killHistory != null) {
                for (LootStorageData.KillRecord kill : killHistory) {
                    for (Iterator<LootStorageData.DropRecord> it = kill.getDrops().iterator(); it.hasNext(); ) {
                        LootStorageData.DropRecord drop = it.next();
                        if (drop.getItemId() == itemId)
                            it.remove();
                    }
                }
            }
            // Also remove from preloaded drops (for kills synced from server with no per-kill records)
            List<BossKillStats.AggregatedDrop> preloaded = stats.getPreloadedDrops();
            if (preloaded != null) {
                preloaded.removeIf(drop -> drop.getItemId() == itemId);
            }
            stats.setTotalLootValue(Math.max(0, stats.getTotalLootValue() - totalValueRemoved));
        }

        // Remove from aggregated drops and recalculate totals
        bossData.getAggregatedDrops().remove(itemId);
        bossData.setTotalLootValue(Math.max(0, bossData.getTotalLootValue() - totalValueRemoved));

        // Clear the hide flag in both the in-memory map (what the panel
        // reads) and persisted storage so a deleted item is not still
        // treated as hidden after the next rehydrate.
        Set<Integer> memHidden = hiddenDrops.get(npcName);
        if (memHidden != null) {
            memHidden.remove(itemId);
            if (memHidden.isEmpty()) hiddenDrops.remove(npcName);
        }
        Set<Integer> hidden = data.getHiddenDropsByBoss().get(npcName);
        if (hidden != null) {
            hidden.remove(itemId);
            if (hidden.isEmpty()) data.getHiddenDropsByBoss().remove(npcName);
        }

        // Track the deletion so it survives sync - prevents deleted items from
        // reappearing when server data is merged back in
        Set<Integer> deleted = data.getDeletedDropsByBoss().computeIfAbsent(npcName, k -> new HashSet<>());
        deleted.add(itemId);

        storageManager.scheduleSave();
    }

    /**
     * Pushes the in-memory hidden-drops map down to {@link LootStorageData} so
     * it survives a restart. Independent of RuneLite's own ignore feature.
     */
    private void persistHiddenDrops() {
        LootStorageData data = storageManager.getCurrentData();
        if (data == null) data = storageManager.loadData();
        if (data == null) return;
        // Defensive copy so future mutations don't accidentally surface to disk.
        Map<String, Set<Integer>> snapshot = new HashMap<>();
        for (Map.Entry<String, Set<Integer>> e : hiddenDrops.entrySet())
            snapshot.put(e.getKey(), new HashSet<>(e.getValue()));
        data.setHiddenDropsByBoss(snapshot);
        storageManager.scheduleSave();
    }

    /**
     * Restores hidden-drops from persisted storage. Called by
     * {@link #loadFromStorage}.
     */
    private void rehydrateHiddenDrops() {
        LootStorageData data = storageManager.getCurrentData();
        if (data == null) return;
        Map<String, Set<Integer>> saved = data.getHiddenDropsByBoss();
        if (saved == null) return;
        hiddenDrops.clear();
        for (Map.Entry<String, Set<Integer>> e : saved.entrySet()) {
            Set<Integer> concurrentSet = ConcurrentHashMap.newKeySet();
            concurrentSet.addAll(e.getValue());
            hiddenDrops.put(e.getKey(), concurrentSet);
        }
    }

    public boolean isBossHidden(String npcName) {
        return hiddenBosses.contains(npcName);
    }

    public void hideBoss(String npcName) {
        hiddenBosses.add(npcName);
        persistHiddenBosses();
    }

    public void unhideBoss(String npcName) {
        hiddenBosses.remove(npcName);
        persistHiddenBosses();
    }

    /** Pushes the in-memory hidden-bosses set down to {@link LootStorageData} so it survives a restart. */
    private void persistHiddenBosses() {
        LootStorageData data = storageManager.getCurrentData();
        if (data == null) data = storageManager.loadData();
        if (data == null) return;
        data.setHiddenBosses(new HashSet<>(hiddenBosses));
        storageManager.scheduleSave();
    }

    /** Restores hidden-bosses from persisted storage. Called by {@link #loadFromStorage}. */
    private void rehydrateHiddenBosses() {
        LootStorageData data = storageManager.getCurrentData();
        if (data == null) return;
        Set<String> saved = data.getHiddenBosses();
        if (saved == null) return;
        hiddenBosses.clear();
        hiddenBosses.addAll(saved);
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  UTILITY – BOSS DETECTION
    // ═════════════════════════════════════════════════════════════════════════

    /**
     * Whether this NPC is recorded. "Track All NPCs" (the default) records every one;
     * with it off, a boss is anything the game itself announces a kill count for, or
     * one of the names below (which covers its very first kill).
     */
    boolean isTracked(String name) {
        return config.trackAllNpcs() || killCountResolver.getHighestSeen(name) != null || matchesBossName(name);
    }

    private boolean matchesBossName(String name) {
        if (name == null) return false;
        String l = name.toLowerCase();
        // Check most common/recent kills first for early short-circuit
        return l.contains("zulrah")      || l.contains("vorkath")
                || l.contains("barrows")      || l.contains("nightmare")
                || l.contains("gauntlet")     || l.contains("cerberus")
                || l.contains("wintertodt")   || l.contains("tempoross")
                || l.contains("zalcano")      || l.contains("mokhaiotl")
                || l.contains("duke")         || l.contains("leviathan")
                || l.contains("vardorvis")    || l.contains("whisperer")
                || l.contains("yama")         || l.contains("eldric")
                || l.contains("branda")       || l.contains("hueycoatl")
                || l.contains("araxxor")      || l.contains("scurrius")
                || l.contains("amoxliatl")    || l.contains("colosseum")
                || l.contains("skotizo")      || l.contains("hespori")
                || l.contains("abyssal")      || l.contains("thermonuclear")
                || l.contains("grotesque")    || l.contains("kalphite")
                || l.contains("dagannoth")    || l.contains("corporeal")
                || l.contains("tormented demon") || l.contains("muspah")
                || l.contains("sarachnis")    || l.contains("obor")
                || l.contains("bryophyta")    || l.contains("giant mole")
                || l.contains("king black dragon") || l.contains("chaos elemental");
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  UTILITY – NAME NORMALISATION
    // ═════════════════════════════════════════════════════════════════════════

    /**
     * Strips RuneScape chat-message colour markup. Delegates to
     * {@link BossNames#stripColorTags(String)}; kept as a public alias for
     * existing callers.
     */
    public static String stripColorTags(String raw) {
        return BossNames.stripColorTags(raw);
    }

    /**
     * Maps variant NPC / source names to a single canonical display name.
     * The rule body lives in the dependency-free {@link BossNames} so pure
     * components ({@link KillCountResolver}) and tests can share it; this
     * alias preserves the long-standing public API.
     */
    public static String normalizeBossName(String raw) {
        return BossNames.normalize(raw);
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  UTILITY – CHAT MESSAGE PARSING
    // ═════════════════════════════════════════════════════════════════════════

    /**
     * Counts a kill the moment the game does, whether or not it dropped anything.
     * When its loot was recorded just before, that record gets the game's number
     * instead; when loot follows, it joins the kill counted here ({@link #recordKill}).
     */
    public void parseKillCountMessage(String message) {
        try {
            BossKillStats stats;
            LootStorageData.KillRecord last;
            synchronized (killCountResolver) {
                long now = System.currentTimeMillis();
                KillCountResolver.KcObservation obs = killCountResolver.observe(message, now);
                if (obs == null) return;

                String name = obs.getBossName();
                int gameKC = obs.getKillCount();
                // Counts are per announced name and game mode; the same or a lower one is not a new kill.
                String mode = state.getCurrentGameMode();
                String key = (mode == null || mode.equals("regular") ? "" : mode + ":") + obs.getRawName().toLowerCase();
                boolean seen = storageManager.lastGameKc(key) >= gameKC;
                storageManager.recordLastGameKc(key, gameKC);

                stats = bossKillStats.get(name);
                List<LootStorageData.KillRecord> kills = stats == null ? Collections.emptyList() : stats.getKillHistory();
                last = kills.isEmpty() ? null : kills.get(kills.size() - 1);
                boolean itsLootCameFirst = last != null && !last.isSyncedToServer()
                        && (last.getKcMode() == null || last.isUnlinked())
                        && now - last.getTimestamp() <= LATE_KC_APPLY_WINDOW_MS;
                if (seen || itsLootCameFirst) killCountResolver.consume(name, now);
                if (seen) return;
                storageManager.recordLastGameKc(name, gameKC);

                if (itsLootCameFirst) {
                    // Relabel only: skipped when the record is ahead or already uploaded.
                    int number = last.isUnlinked() ? Math.max(gameKC, stats.getKillCount() + 1) : gameKC;
                    if (last.getKillNumber() > number || !storageManager.relabelLastKill(name, number)) return;
                    last.setKillNumber(number);
                    last.setKcMode(LootStorageData.KC_GAME);
                    last.setUnlinked(false);
                    stats.setKillCount(Math.max(number, stats.getKillCount()));
                } else {
                    if (!isTracked(name)) return;
                    stats = bossKillStats.computeIfAbsent(name, k -> new BossKillStats(name, 0));
                    int count = Math.max(gameKC, stats.getKillCount() + 1);
                    stats.setKillCount(count);
                    obs.countAs(count);
                    storageManager.countKill(name, count, state.getPrestige());
                    log.debug("[Loot] The game counted {} #{}", name, gameKC);
                }
            }
            notifyListeners(stats, last);
        } catch (Exception e) {
            // Chat parsing must never take down the message pipeline.
            log.debug("parseKillCountMessage failed: {}", e.getMessage());
        }
    }

    /** A run the game reported as finished, with its time when it gave one. */
    void addCompletion(CompletionTracker.Completion c) {
        runDetails.onCompletion(c, client);
        if (storageManager.account() == null) return;   // no character to keep it for
        c.gameMode = state.getCurrentGameMode();
        c.world = client.getWorld();
        String boss = normalizeBossName(c.source);
        BossKillStats stats = bossKillStats.get(boss);
        if (stats != null && c.count != null && isGameCounted(boss)) {
            c.boss = boss;
            c.killCount = stats.getKillCount();
        }
        storageManager.addCompletion(c);
        log.debug("[Loot] Finished {}: count {}, {} ms", c.source, c.count, c.durationMs);
        scheduleLiveSync();
    }

    /** Whether the game itself counts this source, so its count matters without any loot. */
    public boolean isGameCounted(String name) {
        return storageManager.lastGameKc(name) > 0;
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  UTILITY – DROP RECORD CONVERSION
    // ═════════════════════════════════════════════════════════════════════════

    private List<LootStorageData.DropRecord> convertToDropRecords(List<ItemStack> items) {
        List<LootStorageData.DropRecord> drops = new ArrayList<>();

        for (ItemStack item : items) {
            int itemId = item.getId();

            // Cache canonicalize upfront to avoid redundant calls
            int canonicalId = itemManager.canonicalize(itemId);
            ItemComposition comp = itemManager.getItemComposition(itemId);
            ItemComposition canonicalComp = (canonicalId != itemId)
                    ? itemManager.getItemComposition(canonicalId)
                    : comp;

            // Resolve GE price (ItemValueResolver caches canonicalize internally)
            int  gePrice    = ItemValueResolver.perItemGeValue(itemManager, itemId);
            long totalValue = (long) gePrice * item.getQuantity();

            if (totalValue > 0 && totalValue < config.minimumLootValue()) {
                continue;
            }

            LootStorageData.DropRecord drop = new LootStorageData.DropRecord();
            drop.setItemId   (itemId);
            drop.setItemName (comp != null ? comp.getName() : "Unknown Item");
            drop.setQuantity (item.getQuantity());
            drop.setGePrice  (gePrice);
            drop.setHighAlch (comp != null ? Math.max(comp.getHaPrice(), canonicalComp != null ? canonicalComp.getHaPrice() : 0) : 0);
            drop.setTotalValue(totalValue);
            drop.setHidden   (false);

            drops.add(drop);
        }

        return drops;
    }

    /**
     * Converts a list of {@link ItemStack}s to drop records for skilling loot,
     * without applying the minimum-value filter. All items are recorded
     * regardless of GE value, ensuring farming crops and other low-value
     * skilling products are never filtered out by the minimumLootValue config.
     *
     * @param items list of items gained during skilling
     * @return list of drop records (never filters by value)
     */
    private List<LootStorageData.DropRecord> convertToDropRecordsSkilling(List<ItemStack> items) {
        List<LootStorageData.DropRecord> drops = new ArrayList<>();

        for (ItemStack item : items) {
            try {
                int itemId = item.getId();
                ItemComposition comp = itemManager.getItemComposition(itemId);
                int  gePrice    = ItemValueResolver.perItemGeValue(itemManager, itemId);
                long totalValue = (long) gePrice * item.getQuantity();

                // Only lookup canonical composition if it differs from the original
                int canonicalId = itemManager.canonicalize(itemId);
                ItemComposition canonicalComp = (canonicalId != itemId)
                        ? itemManager.getItemComposition(canonicalId)
                        : comp;

                LootStorageData.DropRecord drop = new LootStorageData.DropRecord();
                drop.setItemId   (itemId);
                drop.setItemName (comp.getName());
                drop.setQuantity (item.getQuantity());
                drop.setGePrice  (gePrice);
                drop.setHighAlch (Math.max(comp.getHaPrice(), canonicalComp.getHaPrice()));
                drop.setTotalValue(totalValue);
                drop.setHidden   (false);

                drops.add(drop);
            } catch (Exception e) {
                log.debug("[Farming] Failed to convert item id={}: {}", item.getId(), e.getMessage(), e);
            }
        }

        return drops;
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  LISTENERS
    // ═════════════════════════════════════════════════════════════════════════

    public void addListener(LootTrackerUpdateListener listener) {
        if (!listeners.contains(listener)) listeners.add(listener);
    }

    /**
     * Schedules a debounced listener notification for the given NPC. Rapid updates
     * within {@value #LISTENER_UPDATE_DEBOUNCE_MS}ms are batched into a single
     * notification to prevent excessive UI updates and client thread blocking.
     *
     * <p>Notification runs on background thread. The panel (LootTrackerPanel) already
     * defers its heavy UI work to background (buildItemGrid) and uses SwingUtilities
     * for EDT marshalling, so we don't need to marshal back to client thread.</p>
     */
    private void scheduleListenerUpdate(String npcName, BossKillStats stats, LootStorageData.KillRecord kill) {
        pendingListenerUpdates.put(npcName, stats);
        pendingKillRecords.put(npcName, kill);

        // Schedule notification on background thread after debounce delay
        executorService.schedule(() -> {
            BossKillStats debouncedStats = pendingListenerUpdates.remove(npcName);
            LootStorageData.KillRecord debouncedKill = pendingKillRecords.remove(npcName);

            if (debouncedStats != null && debouncedKill != null) {
                notifyListeners(debouncedStats, debouncedKill);
            }
        }, LISTENER_UPDATE_DEBOUNCE_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    private void notifyListeners(BossKillStats stats, LootStorageData.KillRecord kill) {
        for (LootTrackerUpdateListener l : listeners) {
            l.onLootUpdated(stats, kill);
        }
    }

    private void notifyDataRefresh() {
        for (LootTrackerUpdateListener l : listeners) l.onDataRefresh();
    }
}
