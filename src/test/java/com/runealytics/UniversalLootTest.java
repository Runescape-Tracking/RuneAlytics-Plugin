package com.runealytics;

import com.google.gson.Gson;
import net.runelite.api.ChatMessageType;
import net.runelite.api.Client;
import net.runelite.api.Hitsplat;
import net.runelite.api.ItemComposition;
import net.runelite.api.NPC;
import net.runelite.api.NPCComposition;
import net.runelite.api.Player;
import net.runelite.api.events.ActorDeath;
import net.runelite.api.events.ChatMessage;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.HitsplatApplied;
import net.runelite.api.events.WidgetLoaded;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.gameval.InventoryID;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.events.NpcLootReceived;
import net.runelite.client.events.PlayerLootReceived;
import net.runelite.client.events.ServerNpcLoot;
import net.runelite.client.game.ItemManager;
import net.runelite.client.plugins.PluginManager;
import net.runelite.client.plugins.loottracker.LootReceived;
import net.runelite.client.plugins.loottracker.LootTrackerPlugin;
import net.runelite.http.api.loottracker.LootRecordType;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnitRunner;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Any NPC, boss or reward is recorded once, from RuneLite's events, without being listed anywhere. */
@RunWith(MockitoJUnitRunner.Silent.class)
public class UniversalLootTest {
    @Mock private Client client;
    @Mock private RunealyticsConfig config;
    @Mock private ClientThread clientThread;
    @Mock private ScheduledExecutorService executorService;
    @Mock private RuneAlyticsState state;
    @Mock private InstanceLocationTracker instanceLocations;
    @Mock private PrivacyWarningManager privacyWarnings;
    @Mock private ItemManager itemManager;
    @Mock private DeathRecoveryGuard deathRecoveryGuard;
    @Mock private com.runealytics.progress.ProgressTracker progressTracker;
    @Mock private com.runealytics.slayer.SlayerTaskSync slayerTasks;
    @Mock private PluginManager pluginManager;
    @Mock private AutoScreenshots screenshots;
    @InjectMocks private RuneAlyticsPlugin plugin;

    private LootStorageManager storage;
    private LootTrackerManager manager;
    private int tick = 100;

    @Before
    public void setUp() throws Exception {
        when(config.enableLootTracking()).thenReturn(true);
        when(config.trackAllNpcs()).thenReturn(true);
        when(client.getTickCount()).thenAnswer(i -> tick);
        when(itemManager.canonicalize(anyInt())).thenAnswer(i -> i.getArgument(0));
        ItemComposition item = mock(ItemComposition.class);
        when(item.getName()).thenReturn("Oathplate shards");
        when(itemManager.getItemComposition(anyInt())).thenReturn(item);
        doAnswer(i -> { ((Runnable) i.getArgument(0)).run(); return null; })
                .when(executorService).execute(any(Runnable.class));
        doAnswer(i -> { ((Runnable) i.getArgument(0)).run(); return null; })
                .when(clientThread).invoke(any(Runnable.class));
        doAnswer(i -> { ((Runnable) i.getArgument(0)).run(); return null; })
                .when(clientThread).invokeLater(any(Runnable.class));

        storage = new LootStorageManager(state, new Gson());
        manager = new LootTrackerManager(client, clientThread, itemManager, config, state, storage,
                mock(LootTrackerApiClient.class), mock(ConfigManager.class), executorService, mock(WebWorker.class), new Gson());
        plugin.lootManager = manager;
    }

    private static List<net.runelite.client.game.ItemStack> loot() {
        return Arrays.asList(
                new net.runelite.client.game.ItemStack(30765, 12),
                new net.runelite.client.game.ItemStack(554, 40000));
    }

    private void serverLoot(int id, String name) {
        NPCComposition npc = mock(NPCComposition.class);
        when(npc.getId()).thenReturn(id);
        when(npc.getName()).thenReturn(name);
        when(npc.getCombatLevel()).thenReturn(300);
        plugin.onServerNpcLoot(new ServerNpcLoot(npc, loot()));
    }

    private static NPC npc(int index, String name) {
        NPC npc = mock(NPC.class);
        when(npc.getIndex()).thenReturn(index);
        when(npc.getId()).thenReturn(9_000 + index);
        when(npc.getName()).thenReturn(name);
        when(npc.getCombatLevel()).thenReturn(300);
        return npc;
    }

    /** The player damages an NPC and it dies. */
    private void die(NPC npc) {
        Hitsplat mine = mock(Hitsplat.class);
        when(mine.isMine()).thenReturn(true);
        HitsplatApplied hit = new HitsplatApplied();
        hit.setActor(npc);
        hit.setHitsplat(mine);
        plugin.onHitsplatApplied(hit);
        plugin.onActorDeath(new ActorDeath(npc));
        when(npc.getName()).thenReturn(null);   // it leaves the scene before its loot is settled
    }

    private void ticks(int n) {
        for (int i = 0; i < n; i++) {
            tick++;
            plugin.onGameTick(new GameTick());
        }
    }

    private void chat(String message) {
        ChatMessage event = new ChatMessage();
        event.setType(ChatMessageType.GAMEMESSAGE);
        event.setMessage(message);
        plugin.onChatMessage(event);
    }

    private void reward(String name, LootRecordType type) {
        plugin.onLootReceived(new LootReceived(name, -1, type, loot(), 1, null));
    }

    private int kills(String boss) {
        LootStorageData.BossKillData data = storage.getCurrentData().getBossKills().get(boss);
        return data == null ? 0 : data.getKills().size();
    }

    private LootStorageData.KillRecord lastKill(String boss) {
        List<LootStorageData.KillRecord> all = storage.getCurrentData().getBossKills().get(boss).getKills();
        return all.get(all.size() - 1);
    }

    // ── NPCs ────────────────────────────────────────────────────────────────

    @Test
    public void anNpcNobodyHasHeardOfIsRecordedWithItsLoot() {
        serverLoot(99_999, "<col=ff0000>Boss From The Future</col>");

        assertEquals(1, kills("Boss From The Future"));
        assertEquals(2, lastKill("Boss From The Future").getDrops().size());
        assertEquals(99_999, storage.getCurrentData().getBossKills().get("Boss From The Future").getNpcId());
    }

    @Test
    public void gameKillCountIsUsedWhetherItArrivesBeforeOrAfterTheLoot() {
        chat("Your Yama success count is: <col=ff0000>57</col>.");
        serverLoot(14176, "Yama");
        assertEquals(57, lastKill("Yama").getKillNumber());

        serverLoot(14176, "Yama");
        chat("Your Yama success count is: <col=ff0000>58</col>.");
        assertEquals(2, kills("Yama"));
        assertEquals(58, lastKill("Yama").getKillNumber());
    }

    @Test
    public void bothRuneLiteEventsForOneKillCountOnce() {
        NPC zulrah = npc(1, "Zulrah");
        die(npc(1, "Zulrah"));
        plugin.onNpcLootReceived(new NpcLootReceived(zulrah, loot()));
        serverLoot(2042, "Zulrah");
        ticks(20);
        assertEquals("ground event first", 1, kills("Zulrah"));

        die(npc(1, "Zulrah"));
        serverLoot(2042, "Zulrah");
        plugin.onNpcLootReceived(new NpcLootReceived(zulrah, loot()));
        ticks(20);
        assertEquals("game event first", 2, kills("Zulrah"));
    }

    @Test
    public void twoKillsInOneTickAreTwoKills() {
        die(npc(1, "Dust devil"));
        die(npc(2, "Dust devil"));
        serverLoot(423, "Dust devil");
        serverLoot(423, "Dust devil");
        ticks(20);
        assertEquals(2, kills("Dust devil"));
    }

    @Test
    public void groundLootIsUsedWhenTheGameReportsNothing() {
        plugin.onNpcLootReceived(new NpcLootReceived(npc(1, "Goblin"), loot()));
        assertEquals(0, kills("Goblin"));
        ticks(5);
        assertEquals(1, kills("Goblin"));
    }

    @Test
    public void aPickpocketIsNotAKill() {
        chat("You pick the Master Farmer's pocket.");
        serverLoot(5730, "Master Farmer");
        assertEquals(0, kills("Master Farmer"));

        tick++;
        serverLoot(5730, "Master Farmer");
        assertEquals("killing one still counts", 1, kills("Master Farmer"));
    }

    // ── Kills without drops ─────────────────────────────────────────────────

    @Test
    public void aDryKillCountsOnlyForNpcsKnownToDropLoot() {
        die(npc(1, "Rat"));
        ticks(20);
        assertEquals(0, kills("Rat"));

        serverLoot(1, "Rat");
        die(npc(1, "Rat"));
        ticks(20);
        assertEquals(2, kills("Rat"));
    }

    @Test
    public void bossHelpersAndChestBossesAreNotDryKills() {
        serverLoot(14176, "Yama");
        reward("Lunar Chest", LootRecordType.EVENT);
        die(npc(1, "Judge of Yama"));
        die(npc(2, "Blood Moon"));
        die(npc(3, "Jal-Nib"));
        ticks(20);

        assertEquals(1, kills("Yama"));
        assertEquals(1, kills("Moons of Peril"));
        assertEquals("nothing else is stored", 2, storage.getCurrentData().getBossKills().size());
    }

    @Test
    public void lootTakenFromTheCorpseLaterBelongsToTheSameKill() {
        serverLoot(13668, "Araxxor");
        die(npc(1, "Araxxor"));
        ticks(50);
        assertEquals(2, kills("Araxxor"));
        assertTrue(lastKill("Araxxor").getDrops().isEmpty());

        serverLoot(13668, "Araxxor");
        assertEquals(2, kills("Araxxor"));
        assertEquals(2, lastKill("Araxxor").getDrops().size());
    }

    /** Yama dies and the loot appears seconds later, on either side of the wait for it. */
    @Test
    public void yamaLootThatAppearsSecondsAfterTheDeathIsOneKillAndIsUploaded() {
        chat("Your Yama success count is: <col=ff0000>500</col>.");
        serverLoot(14176, "Yama");
        storage.markKillsSynced(storage.getUnsyncedKills("Yama"));
        for (int delay : new int[] {5, 9, 10, 11, 25}) {
            int before = kills("Yama");
            chat("Your Yama success count is: <col=ff0000>" + (500 + before) + "</col>.");
            die(npc(1, "Yama"));
            ticks(delay);
            // A sync in between marks the still empty kill as done.
            storage.markKillsSynced(storage.getUnsyncedKills("Yama"));
            serverLoot(14176, "Yama");
            ticks(20);

            assertEquals("delay " + delay, before + 1, kills("Yama"));
            assertEquals("delay " + delay, 500 + before, lastKill("Yama").getKillNumber());
            assertEquals("delay " + delay, 2, lastKill("Yama").getDrops().size());
            assertEquals("delay " + delay, 1, storage.getAllUnsyncedKills().get("Yama").size());
            storage.markKillsSynced(storage.getUnsyncedKills("Yama"));
        }
    }

    /** The first Yama kill ever recorded: nothing is known about Yama's loot yet. */
    @Test
    public void theFirstYamaKillWithLateLootIsRecorded() {
        chat("Your Yama success count is: <col=ff0000>508</col>.");
        die(npc(1, "Yama"));
        ticks(15);
        serverLoot(14176, "Yama");
        ticks(20);
        assertEquals(1, kills("Yama"));
        assertEquals(508, lastKill("Yama").getKillNumber());
    }

    // ── Chests and other rewards ────────────────────────────────────────────

    @Test
    public void anyRewardRuneLiteRecognisesIsRecorded() {
        reward("Fractured Archive", LootRecordType.EVENT);
        reward("Clue Scroll (Hard)", LootRecordType.EVENT);
        reward("Clue Scroll (Hard)", LootRecordType.EVENT);

        assertEquals(1, kills("Fractured Archive"));
        assertEquals("two caskets opened together are two rewards", 2, kills("Hard Clue"));
    }

    @Test
    public void npcAndPickpocketLootIsLeftToItsOwnPath() {
        reward("Zulrah", LootRecordType.NPC);
        reward("Master Farmer", LootRecordType.PICKPOCKET);
        reward("Eclectic impling jar", LootRecordType.EVENT);
        assertTrue(storage.getCurrentData().getBossKills().isEmpty());
    }

    @Test
    public void aDefeatedPlayerIsNotAChest() {
        plugin.onPlayerLootReceived(new PlayerLootReceived(mock(Player.class), loot()));
        assertEquals(1, kills("PvP"));
        assertEquals(0, kills("Unknown Chest"));
    }

    @Test
    public void theBuiltInReaderIsUsedOnlyWhileRuneLitesLootTrackerIsOff() {
        LootTrackerManager readers = mock(LootTrackerManager.class);
        plugin.lootManager = readers;
        LootTrackerPlugin core = mock(LootTrackerPlugin.class);
        when(pluginManager.getPlugins()).thenReturn(Collections.singletonList(core));
        WidgetLoaded chest = new WidgetLoaded();
        chest.setGroupId(InterfaceID.TOB_CHESTS);

        when(pluginManager.isPluginActive(core)).thenReturn(true);
        plugin.onWidgetLoaded(chest);
        verify(readers, never()).readRewardContainer(any(), anyInt());

        when(pluginManager.isPluginActive(core)).thenReturn(false);
        plugin.onWidgetLoaded(chest);
        verify(readers).readRewardContainer("Theatre of Blood", InventoryID.TOB_CHESTS);
    }

    @Test
    public void nothingIsRecordedWhenLootTrackingIsOff() {
        when(config.enableLootTracking()).thenReturn(false);
        serverLoot(14176, "Yama");
        reward("Barrows", LootRecordType.EVENT);
        assertTrue(storage.getCurrentData().getBossKills().isEmpty());
    }

    // ── Kills the game counts, and rewards collected later ──────────────────

    private void say(String message) {
        plugin.onChatMessage(new ChatMessage(null, ChatMessageType.GAMEMESSAGE, "", message, null, 0));
    }

    /** The kill count, the same in the panel and on disk. */
    private int counted(String source) {
        int shown = manager.getBossKillStats(source).getKillCount();
        assertEquals(shown, storage.getCurrentData().getBossKills().get(source).getKillCount());
        return shown;
    }

    private long quantity(String source) {
        return manager.getBossKillStats(source).getKillHistory().stream()
                .flatMap(k -> k.getDrops().stream()).mapToLong(LootStorageData.DropRecord::getQuantity).sum();
    }

    @Test
    public void roundsCountWhenWonAndTheirRewardsWhenCollected() {
        String[][] sources = {{"Wintertodt", "Your subdued Wintertodt count is: %d.", "Reward cart (Wintertodt)"},
                {"Tempoross", "Your Tempoross kill count is: %d.", "Reward pool (Tempoross)"}};
        for (String[] s : sources) {
            for (int kc = 246; kc < 256; kc++) {
                say(String.format(s[1], kc));
                ticks(100);
            }
            assertEquals("counted without any loot", 255, counted(s[0]));
            assertEquals(0, quantity(s[0]));
            assertTrue("and shown before any loot", manager.isGameCounted(s[0]));

            reward(s[2], LootRecordType.EVENT);
            reward(s[2], LootRecordType.EVENT);   // identical, but another roll
            assertEquals("collecting is not a kill", 255, counted(s[0]));
            assertEquals(2 * 40012, quantity(s[0]));

            say(String.format(s[1], 256));
            assertEquals(256, counted(s[0]));
        }
    }

    @Test
    public void rewardsEarnedBeforeThePluginWasInstalledAreNotKills() {
        reward("Reward pool (Tempoross)", LootRecordType.EVENT);
        assertEquals(0, counted("Tempoross"));
        assertEquals(40012, quantity("Tempoross"));
    }

    @Test
    public void rewardsThatComeWithSkillXpAreKept() {
        when(config.enableXpTracking()).thenReturn(true);
        when(state.isLoggedIn()).thenReturn(true);
        when(state.isVerified()).thenReturn(true);
        plugin.onStatChanged(new net.runelite.api.events.StatChanged(net.runelite.api.Skill.FISHING, 100, 1, 1));
        reward("Reward pool (Tempoross)", LootRecordType.EVENT);
        assertEquals(40012, quantity("Tempoross"));
    }

    @Test
    public void aRaidChestOpenedLaterBelongsToThatRaid() {
        say("Your completed Theatre of Blood count is: 73.");
        assertEquals(73, counted("Theatre of Blood"));
        reward("Theatre of Blood", LootRecordType.EVENT);
        assertEquals(73, counted("Theatre of Blood"));
        assertEquals(LootStorageData.KC_GAME, lastKill("Theatre of Blood").getKcMode());

        reward("Theatre of Blood", LootRecordType.EVENT);   // nothing was finished since
        assertEquals(73, counted("Theatre of Blood"));
        assertEquals(LootStorageData.KC_CLAIM, lastKill("Theatre of Blood").getKcMode());
    }

    @Test
    public void aChestWhoseCountComesJustAfterIsOneKill() {
        say("Your Barrows chest count is: 5.");
        reward("Barrows", LootRecordType.EVENT);
        reward("Barrows", LootRecordType.EVENT);
        say("Your Barrows chest count is: 6.");
        assertEquals(6, counted("Barrows"));
        assertEquals(LootStorageData.KC_GAME, lastKill("Barrows").getKcMode());
    }

    @Test
    public void raidModesHaveTheirOwnCounts() {
        say("Your completed Theatre of Blood count is: 73.");
        say("Your completed Theatre of Blood: Entry Mode count is: 9.");
        assertEquals(74, counted("Theatre of Blood"));
        say("Your completed Theatre of Blood: Entry Mode count is: 9.");
        assertEquals("the same count again is not another raid", 74, counted("Theatre of Blood"));
    }

    @Test
    public void aCountedKillIsCountedOnceWhetherItDropsOrNot() {
        serverLoot(1, "Vorkath");
        say("Your Vorkath kill count is: 50.");
        for (int kc = 51; kc < 60; kc++) {
            say("Your Vorkath kill count is: " + kc + ".");
            if (kc % 3 != 0) serverLoot(1, "Vorkath");
            ticks(20);
        }
        assertEquals(59, counted("Vorkath"));
    }

    @Test
    public void finishedRunsAreStoredUntilTheWebsiteHasThem() throws Exception {
        when(state.getVerifiedUsername()).thenReturn("player");
        say("Your Yama kill count is: 508.");
        say("Fight duration: 2:31.80. Personal best: 2:20.40");
        ticks(1);
        List<CompletionTracker.Completion> waiting = storage.pendingCompletions(100);
        assertEquals(1, waiting.size());
        assertEquals(151_800L, (long) waiting.get(0).durationMs);
        assertEquals("Yama", waiting.get(0).boss);
        assertEquals(508, (int) waiting.get(0).killCount);

        LootStorageData reloaded = new Gson().fromJson(new Gson().toJson(storage.getCurrentData()), LootStorageData.class);
        assertEquals("a restart sends the same run, not a new one",
                waiting.get(0).eventId, reloaded.getPendingCompletions().get(0).eventId);

        LootTrackerApiClient api = mock(LootTrackerApiClient.class);
        LootTrackerManager uploader = new LootTrackerManager(client, clientThread, itemManager, config, state, storage,
                api, mock(ConfigManager.class), executorService, mock(WebWorker.class), new Gson());
        uploader.uploadUnsyncedKillsBlocking("player");
        assertEquals("kept while the website refuses", 1, storage.pendingCompletions(100).size());
    }

    @Test
    public void concurrentLootAndKillCountMessagesNeverDoubleCount() throws Exception {
        java.util.concurrent.ScheduledExecutorService async = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        try {
            LootTrackerManager concurrent = new LootTrackerManager(client, clientThread, itemManager, config, state, storage,
                    mock(LootTrackerApiClient.class), mock(ConfigManager.class), async, mock(WebWorker.class), new Gson());
            List<ItemStack> drop = Collections.singletonList(new ItemStack(4151, 1));
            for (int kc = 1; kc <= 50; kc++) {
                concurrent.processNpcLootDeferred("Vorkath", 8059, 732, 301, drop, null);
                concurrent.parseKillCountMessage("Your Vorkath kill count is: " + kc + ".");
                // Wait for the background task for this kill to finish before starting the next kill
                async.submit(() -> null).get(5, java.util.concurrent.TimeUnit.SECONDS);
            }
            assertEquals(50, concurrent.getBossKillStats("Vorkath").getKillCount());
            assertEquals(50, storage.getCurrentData().getBossKills().get("Vorkath").getKillCount());
        } finally {
            async.shutdownNow();
        }
    }

    @Test
    public void aPetThatComesWhileItsKillIsBeingSentIsSentToo() throws Exception {
        when(state.getVerifiedUsername()).thenReturn("player");
        serverLoot(1, "Zulrah");
        LootTrackerApiClient api = mock(LootTrackerApiClient.class);
        when(api.bulkSyncKills(any(), any(), any())).thenAnswer(i -> {
            manager.appendPetDrop("Zulrah", new ItemStack(12921, 1));
            return true;
        }).thenReturn(true);
        LootTrackerManager uploader = new LootTrackerManager(client, clientThread, itemManager, config, state, storage,
                api, mock(ConfigManager.class), executorService, mock(WebWorker.class), new Gson());
        uploader.uploadUnsyncedKillsBlocking("player");
        assertEquals("the pet still has to go", 1, storage.getAllUnsyncedKills().size());
        uploader.uploadUnsyncedKillsBlocking("player");
        assertTrue(storage.getAllUnsyncedKills().isEmpty());
    }

    @Test
    public void aPetAfterAReloadIsAddedOnce() {
        serverLoot(1, "Zulrah");
        manager.refreshFromStorage();   // what every sync does
        manager.appendPetDrop("Zulrah", new ItemStack(12921, 1));
        List<LootStorageData.KillRecord> kills = storage.getCurrentData().getBossKills().get("Zulrah").getKills();
        assertEquals(1, kills.get(0).getDrops().stream().filter(d -> d.getItemId() == 12921).count());
    }

    /** Uploads to a website that answers with {@code codes}, one per request; -1 = no answer at all. */
    private okhttp3.mockwebserver.MockWebServer website(int... codes) throws Exception {
        okhttp3.mockwebserver.MockWebServer web = new okhttp3.mockwebserver.MockWebServer();
        for (int code : codes) {
            okhttp3.mockwebserver.MockResponse r = new okhttp3.mockwebserver.MockResponse();
            web.enqueue(code < 0 ? r.setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST)
                    : r.setResponseCode(code).setBody("{\"success\":" + (code == 200) + "}"));
        }
        web.start();
        when(config.apiUrl()).thenReturn(web.url("/api").toString());
        when(config.syncTimeout()).thenReturn(5);
        when(state.getVerifiedUsername()).thenReturn("player");
        return web;
    }

    private LootTrackerManager uploader(LootStorageManager from) {
        okhttp3.OkHttpClient http = new okhttp3.OkHttpClient.Builder().retryOnConnectionFailure(false).build();
        return new LootTrackerManager(client, clientThread, itemManager, config, state, from,
                new LootTrackerApiClient(http, config, state, new Gson(), itemManager, clientThread),
                mock(ConfigManager.class), executorService, mock(WebWorker.class), new Gson());
    }

    @Test
    public void dropsMadeWhileTheWebsiteIsAwayAreKeptAndSentOnceItIsBack() throws Exception {
        serverLoot(1, "Zulrah");
        serverLoot(2, "Vorkath");
        try (okhttp3.mockwebserver.MockWebServer web = website(503, -1, 401, 200)) {
            LootTrackerManager uploader = uploader(storage);
            for (String when : new String[]{"restarting", "down", "login refused"}) {
                uploader.uploadUnsyncedKillsBlocking("player");
                assertEquals(when, 2, storage.getAllUnsyncedKills().size());
            }
            LootStorageData reloaded = new Gson().fromJson(new Gson().toJson(storage.getCurrentData()), LootStorageData.class);
            LootStorageData.KillRecord kept = reloaded.getBossKills().get("Zulrah").getKills().get(0);
            assertFalse("still waiting after a restart of the game", kept.isSyncedToServer());

            uploader.uploadUnsyncedKillsBlocking("player");
            assertTrue(storage.getAllUnsyncedKills().isEmpty());
            String sent = "";
            for (okhttp3.mockwebserver.RecordedRequest r; (r = web.takeRequest(200, java.util.concurrent.TimeUnit.MILLISECONDS)) != null; )
                sent = r.getBody().readUtf8();
            assertTrue(sent.contains("Zulrah") && sent.contains("Vorkath"));
            assertTrue("same id, so the website never counts it twice", sent.contains(kept.getEventId()));
        }
    }

    @Test
    public void onlyWhatWasSentIsTickedOffWhenTheWebsiteStopsHalfway() throws Exception {
        for (int i = 0; i < 120; i++) serverLoot(1, "Dust devil");
        List<LootStorageData.KillRecord> kills = storage.getCurrentData().getBossKills().get("Dust devil").getKills();
        int all = kills.size();
        for (LootStorageData.KillRecord kill : kills) kill.setTimestamp(1_000_000L);   // one barrage, one moment
        try (okhttp3.mockwebserver.MockWebServer web = website(200, 503, 200, 200)) {
            LootTrackerManager uploader = uploader(storage);
            uploader.uploadUnsyncedKillsBlocking("player");
            assertEquals("the first 50 arrived, the rest waits", all - 50, storage.getUnsyncedKills("Dust devil").size());
            assertEquals("no more knocking while it is away", 2, web.getRequestCount());
            uploader.uploadUnsyncedKillsBlocking("player");
            assertTrue(storage.getAllUnsyncedKills().isEmpty());
        }
    }

    @Test
    public void aBatchTheWebsiteCannotHandleDoesNotHoldUpTheOthers() throws Exception {
        for (int i = 0; i < 120; i++) serverLoot(1, "Dust devil");
        int all = storage.getUnsyncedKills("Dust devil").size();
        try (okhttp3.mockwebserver.MockWebServer web = website(500, 200, 200)) {
            uploader(storage).uploadUnsyncedKillsBlocking("player");
            assertEquals(3, web.getRequestCount());
            assertEquals("only the first 50 of " + all + " wait", 50, storage.getUnsyncedKills("Dust devil").size());
        }
    }
}
