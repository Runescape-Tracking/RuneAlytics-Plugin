package com.runealytics;

import com.google.gson.Gson;
import java.util.concurrent.ScheduledExecutorService;
import net.runelite.api.Client;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.game.ItemManager;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Coverage for the pure name-normalization, source-type and chat-parsing
 * helpers on the loot manager. All RuneLite/network deps are mocked; only pure
 * methods are exercised so the mocks are never actually invoked.
 */
public class LootTrackerManagerTest {
    private LootTrackerManager manager;

    private final RunealyticsConfig config = mock(RunealyticsConfig.class);

    @Before
    public void setUp() {
        manager = new LootTrackerManager(
                mock(Client.class),
                mock(ClientThread.class),
                mock(ItemManager.class),
                config,
                mock(RuneAlyticsState.class),
                mock(LootStorageManager.class),
                mock(LootTrackerApiClient.class),
                mock(ConfigManager.class),
                mock(ScheduledExecutorService.class),
                mock(WebWorker.class),
                new Gson());
    }

    // ── normalizeBossName (static) ──────────────────────────────────────────────

    @Test
    public void normalizeBossName_nullOrEmpty_isUnknown() {
        assertEquals("Unknown", LootTrackerManager.normalizeBossName(null));
        assertEquals("Unknown", LootTrackerManager.normalizeBossName(""));
    }

    @Test
    public void normalizeBossName_passesThroughPickpocketPrefix() {
        assertEquals("Pickpocket: Master Farmer",
                LootTrackerManager.normalizeBossName("Pickpocket: Master Farmer"));
    }

    @Test
    public void normalizeBossName_canonicalisesAliases() {
        assertEquals("Chambers of Xeric", LootTrackerManager.normalizeBossName("cox"));
        assertEquals("Theatre of Blood", LootTrackerManager.normalizeBossName("TOB"));
        assertEquals("Tombs of Amascut", LootTrackerManager.normalizeBossName("toa raid"));
        assertEquals("Zulrah", LootTrackerManager.normalizeBossName("Zulrah"));
        assertEquals("Vet'ion", LootTrackerManager.normalizeBossName("Vet'ion"));
    }

    @Test
    public void normalizeBossName_corruptedGauntletBeatsPlainGauntlet() {
        assertEquals("Corrupted Gauntlet", LootTrackerManager.normalizeBossName("corrupted gauntlet"));
        assertEquals("The Gauntlet", LootTrackerManager.normalizeBossName("The Gauntlet"));
    }

    @Test
    public void normalizeBossName_nexIsExactMatchNotSubstring() {
        assertEquals("Nex", LootTrackerManager.normalizeBossName("Nex"));
        // "next" must NOT be treated as Nex; it falls through to trimmed raw.
        assertEquals("next", LootTrackerManager.normalizeBossName("next"));
    }

    @Test
    public void normalizeBossName_clueTiers() {
        assertEquals("Hard Clue", LootTrackerManager.normalizeBossName("hard clue"));
        assertEquals("Master Clue", LootTrackerManager.normalizeBossName("a master clue scroll"));
    }

    @Test
    public void normalizeBossName_unknownReturnsTrimmedRaw() {
        assertEquals("Goblin", LootTrackerManager.normalizeBossName("Goblin"));
        assertEquals("Random Boss", LootTrackerManager.normalizeBossName("  Random Boss  "));
    }

    // ── source-type prefixes ─────────────────────────────────────────────────

    @Test
    public void pickpocketPrefix_detectionAndStrip() {
        assertTrue(manager.isPickpocketSource("Pickpocket: Guard"));
        assertFalse(manager.isPickpocketSource("Guard"));
        assertFalse(manager.isPickpocketSource(null));

        assertEquals("Guard", manager.stripPickpocketPrefix("Pickpocket: Guard"));
        assertEquals("Guard", manager.stripPickpocketPrefix("Guard"));
        assertEquals("Unknown", manager.stripPickpocketPrefix(null));
    }

    @Test
    public void skillingPrefix_detectionAndStrip() {
        assertTrue(manager.isSkillingSource("Skilling: Fishing"));
        assertFalse(manager.isSkillingSource("Fishing"));
        assertFalse(manager.isSkillingSource(null));

        assertEquals("Fishing", manager.stripSkillingPrefix("Skilling: Fishing"));
        assertEquals("Fishing", manager.stripSkillingPrefix("Fishing"));
        assertNull(manager.stripSkillingPrefix(null));
    }

    // ── normalizePickpocketNpc ───────────────────────────────────────────────

    @Test
    public void normalizePickpocketNpc_mappedExactAndPartial() {
        assertEquals("Master Farmer", manager.normalizePickpocketNpc("Master Farmer"));
        assertEquals("Guard", manager.normalizePickpocketNpc("Guard (level-19)"));
        assertEquals("H.A.M. Member", manager.normalizePickpocketNpc("H.A.M. member"));
    }

    @Test
    public void normalizePickpocketNpc_nullEmptyAndUnknown() {
        assertEquals("Unknown", manager.normalizePickpocketNpc(null));
        assertEquals("Unknown", manager.normalizePickpocketNpc(""));
        assertEquals("Some Random Dude", manager.normalizePickpocketNpc("some random dude"));
    }

    // ── isTracked ─────────────────────────────────────────────────────────────

    @Test
    public void isTracked_everythingByDefaultAndGameAnnouncedBossesOtherwise() {
        when(config.trackAllNpcs()).thenReturn(true);
        assertTrue(manager.isTracked("Some Random NPC"));

        when(config.trackAllNpcs()).thenReturn(false);
        assertTrue(manager.isTracked("Zulrah"));
        assertFalse(manager.isTracked("Brand New Boss"));
        manager.parseKillCountMessage("Your Brand New Boss kill count is: 3.");
        assertTrue("a boss is whatever the game counts kills for", manager.isTracked("Brand New Boss"));
    }

    // ── parseKillCountMessage ─────────────────────────────────────────────────

    @Test
    public void parseKillCountMessage_handlesMatchingAndNonMatchingWithoutThrowing() {
        manager.parseKillCountMessage("Your Zulrah kill count is: 1234");
        manager.parseKillCountMessage("Some unrelated chat message");
        // No observable state; the contract is simply that it never throws.
    }
}
