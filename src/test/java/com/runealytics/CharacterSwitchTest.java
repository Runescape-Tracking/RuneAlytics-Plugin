package com.runealytics;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.Player;
import net.runelite.api.Skill;
import net.runelite.api.WorldType;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.PlayerSpawned;
import net.runelite.api.events.StatChanged;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.MockitoJUnitRunner;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** XP from the first gain on, with or without a link, and never under another character. */
@RunWith(MockitoJUnitRunner.Silent.class)
public class CharacterSwitchTest {
    @Mock private Client client;
    @Mock private RunealyticsConfig config;
    @Mock private net.runelite.client.callback.ClientThread clientThread;
    @Mock private java.util.concurrent.ScheduledExecutorService executorService;
    @Mock private WebWorker webWorker;
    @Spy  private RuneAlyticsState state = new RuneAlyticsState();
    @Mock private InstanceLocationTracker instanceLocations;
    @Mock private PrivacyWarningManager privacyWarnings;
    @Mock private DeathRecoveryGuard deathRecoveryGuard;
    @Mock private ClanRosterSync clanRosterSync;
    @Mock private CurrentPlayerIdentityService currentPlayerIdentity;
    @Mock private com.runealytics.progress.ProgressTracker progressTracker;
    @Mock private com.runealytics.slayer.SlayerTaskSync slayerTasks;
    @Mock private XpTrackerManager xpTrackerManager;
    @Mock private RuneAlyticsXpSessionManager xpSessionManager;
    @Mock private RunealyticsApiClient apiClient;
    @Mock private LootTrackerManager lootManager;
    @Mock private com.google.inject.Injector injector;
    @Mock private AutoScreenshots screenshots;
    @Mock private RuneAlyticsVerificationPanel verification;
    @Mock private RuneAlyticsPanel mainPanel;
    @Mock private LootTrackerPanel lootTrackerPanel;
    @InjectMocks private RuneAlyticsPlugin plugin;

    @Before
    public void setUp() throws Exception {
        when(config.enableXpTracking()).thenReturn(true);
        when(config.enableXpTracker()).thenReturn(true);
        when(injector.getInstance(RuneAlyticsVerificationPanel.class)).thenReturn(verification);
        when(injector.getInstance(RuneAlyticsSettingsPanel.class)).thenReturn(mock(RuneAlyticsSettingsPanel.class));
        doAnswer(i -> { ((Runnable) i.getArgument(0)).run(); return null; }).when(webWorker).execute(any());
        when(webWorker.submit(any(Runnable.class))).thenAnswer(i -> { ((Runnable) i.getArgument(0)).run(); return null; });
    }

    private void gameState(GameState gs) {
        GameStateChanged e = new GameStateChanged();
        e.setGameState(gs);
        plugin.onGameStateChanged(e);
    }

    private void login(String name) {
        when(client.getLocalPlayer()).thenReturn(null);
        gameState(GameState.LOGGED_IN);
        Player p = mock(Player.class);
        when(p.getName()).thenReturn(name);
        when(client.getLocalPlayer()).thenReturn(p);
        plugin.onPlayerSpawned(new PlayerSpawned(p));
    }

    private void xp(int total) {
        plugin.onStatChanged(new StatChanged(Skill.MAGIC, total, 1, 1));
    }

    private static Map<String, Boolean> flags(boolean on) {
        Map<String, Boolean> m = new HashMap<>();
        for (String k : new String[]{"loot_tracker", "xp_tracker", "xp_session"}) m.put(k, on);
        return m;
    }

    private void swing() throws Exception {
        javax.swing.SwingUtilities.invokeAndWait(() -> { });
    }

    @Test
    public void firstGainAfterLoginCountsEvenBeforeTheLinkIsConfirmed() {
        xp(1000);   // sent by the game while still loading
        login("Zezima");
        when(client.getWorldType()).thenReturn(EnumSet.of(WorldType.MEMBERS));
        xp(1040);
        xp(1100);
        verify(xpTrackerManager).onXpGained(Skill.MAGIC, 40, 1040);
        verify(xpTrackerManager).onXpGained(Skill.MAGIC, 60, 1100);
        // The stats of a Leagues character are not this character's.
        when(client.getWorldType()).thenReturn(EnumSet.of(WorldType.MEMBERS, WorldType.SEASONAL));
        xp(5000);
        verify(xpTrackerManager, never()).onXpGained(Skill.MAGIC, 3900, 0);
        xp(5050);
        verify(xpTrackerManager).onXpGained(Skill.MAGIC, 50, 0);
        // Hopping sends what was gained before the world changes.
        gameState(GameState.HOPPING);
        verify(xpTrackerManager).flushImmediate();
    }

    @Test
    public void bothTrackersWorkWithoutALink() throws Exception {
        login("Zezima");
        xp(1000);
        xp(1040);
        swing();
        verify(xpSessionManager).recordXp(Skill.MAGIC, 1040);
        verify(executorService).execute(any());   // the character's loot is loaded
        verify(mainPanel).showVerificationOnly();
        verify(apiClient, never()).fetchFeatureFlags(any());
    }

    @Test
    public void logoutSendsTheLastXpWithTheOldLoginAndASwitchEndsTheLink() throws Exception {
        when(verification.loadAccountToken("zezima")).thenReturn("CODE");
        when(apiClient.verifyToken("CODE", "zezima")).thenReturn(true);
        login("Zezima");
        assertTrue(state.isVerified());

        doAnswer(i -> { assertEquals("zezima", state.getVerifiedUsername()); return null; })
                .when(xpTrackerManager).flushImmediate();
        gameState(GameState.LOGIN_SCREEN);
        InOrder order = inOrder(xpTrackerManager, state);
        order.verify(xpTrackerManager).flushImmediate();
        order.verify(state).setLoggedIn(false);

        login("Other");
        assertFalse(state.isVerified());
        assertNull(state.getVerificationCode());
        assertEquals("other", state.getPlayerName());
    }

    @Test
    public void aLateAnswerForThePreviousCharacterIsIgnored() throws Exception {
        when(verification.loadAccountToken("zezima")).thenReturn("CODE");
        java.util.List<Runnable> waiting = new java.util.ArrayList<>();
        doAnswer(i -> waiting.add(i.getArgument(0))).when(webWorker).execute(any());
        when(apiClient.verifyToken("CODE", "zezima")).thenReturn(true);
        login("Zezima");
        gameState(GameState.LOGIN_SCREEN);
        login("Other");
        waiting.forEach(Runnable::run);
        assertFalse(state.isVerified());
    }

    @Test
    public void aFailedFlagCheckKeepsTheLastKnownFlags() throws Exception {
        when(verification.loadAccountToken("zezima")).thenReturn("CODE");
        when(apiClient.verifyToken("CODE", "zezima")).thenReturn(true);
        when(apiClient.fetchFeatureFlags("zezima")).thenReturn(flags(true), (Map<String, Boolean>) null);
        login("Zezima");
        plugin.pollFeatureFlags();
        swing();
        assertTrue(state.isXpSessionSyncEnabled());
        verify(mainPanel, times(1)).showMainFeatures(true, true);
        verify(mainPanel, never()).showMainFeatures(true, false);

        // Unlinked on the website: uploads stop, the XP tab stays.
        when(apiClient.fetchFeatureFlags("zezima")).thenReturn(flags(false));
        plugin.pollFeatureFlags();
        swing();
        assertFalse(state.isXpSessionSyncEnabled());
        verify(mainPanel, never()).showMainFeatures(true, false);

        // Switched off by the website for a linked character.
        Map<String, Boolean> xpOff = flags(true);
        xpOff.put("xp_tracker", false);
        when(apiClient.fetchFeatureFlags("zezima")).thenReturn(xpOff);
        plugin.pollFeatureFlags();
        swing();
        verify(mainPanel).showMainFeatures(true, false);
    }

    @Test
    public void banksStartPrivateAndVersionsAgree() throws Exception {
        RunealyticsConfig defaults = mock(RunealyticsConfig.class, org.mockito.Mockito.CALLS_REAL_METHODS);
        assertEquals(PrivacySetting.PRIVATE, defaults.bankPrivacy());
        String gradle = new String(Files.readAllBytes(Paths.get("build.gradle")), StandardCharsets.UTF_8);
        assertTrue(gradle.contains("version = '" + RuneAlyticsSettingsPanel.VERSION + "'"));
    }

    @Test
    public void webWorkerRunsQueuedAndDelayedWorkOnItsOwnThread() throws Exception {
        WebWorker w = new WebWorker();
        String name = w.schedule(() -> Thread.currentThread().getName(), 20, TimeUnit.MILLISECONDS).get(5, TimeUnit.SECONDS);
        assertEquals("RuneAlytics-Web", name);
        assertEquals(Collections.emptyList(), w.shutdownNow());
    }

    @Test
    public void earlyLoggedInDoesNotFetchPreviousCharacterFlags() throws Exception {
        when(verification.loadAccountToken("zezima")).thenReturn("CODE");
        when(apiClient.verifyToken("CODE", "zezima")).thenReturn(true);
        when(apiClient.fetchFeatureFlags("zezima")).thenReturn(flags(true));
        login("Zezima");
        verify(apiClient, times(1)).fetchFeatureFlags("zezima");

        gameState(GameState.LOGIN_SCREEN);
        when(client.getLocalPlayer()).thenReturn(null);
        gameState(GameState.LOGGED_IN);

        // Must not re-fetch Zezima's flags before the new character has spawned.
        verify(apiClient, times(1)).fetchFeatureFlags("zezima");
    }

    @Test
    public void loggedInFollowedByPlayerSpawnedDoesNotVerifyTwice() throws Exception {
        when(verification.loadAccountToken("zezima")).thenReturn("CODE");
        when(apiClient.verifyToken("CODE", "zezima")).thenReturn(true);
        Player p = mock(Player.class);
        when(p.getName()).thenReturn("Zezima");
        when(client.getLocalPlayer()).thenReturn(p);

        gameState(GameState.LOGGED_IN);
        plugin.onPlayerSpawned(new PlayerSpawned(p));

        verify(apiClient, times(1)).verifyToken("CODE", "zezima");
    }

    @Test
    public void lateVerifyAfterResetDoesNotRelink() {
        state.playing("zezima");
        state.reset();
        assertFalse(state.link("zezima", "CODE"));
        assertFalse(state.isVerified());
    }

    @Test
    public void manualAccountLinkFetchesFlagsAndUploadsSavedLoot() throws Exception {
        when(config.syncLootToServer()).thenReturn(true);
        when(apiClient.fetchFeatureFlags("zezima")).thenReturn(flags(true));
        login("Zezima");
        assertTrue(state.link("zezima", "CODE"));

        plugin.onManualAccountLinked();
        swing();

        verify(apiClient).fetchFeatureFlags("zezima");
        verify(lootTrackerPanel).setSyncEnabled(true);
        verify(lootManager).uploadUnsyncedKills();
    }

    @Test
    public void nullNamePlayerSpawnedOnReloginDoesNotSkipVerification() throws Exception {
        when(verification.loadAccountToken("zezima")).thenReturn("CODE");
        when(apiClient.verifyToken("CODE", "zezima")).thenReturn(true);
        when(apiClient.fetchFeatureFlags("zezima")).thenReturn(flags(true));
        login("Zezima");
        verify(apiClient, times(1)).verifyToken("CODE", "zezima");

        // Re-login: an early PlayerSpawned arrives before the player's name is populated.
        gameState(GameState.LOGIN_SCREEN);
        when(client.getLocalPlayer()).thenReturn(null);
        gameState(GameState.LOGGED_IN);

        Player unnamed = mock(Player.class);
        when(unnamed.getName()).thenReturn(null);
        when(client.getLocalPlayer()).thenReturn(unnamed);
        plugin.onPlayerSpawned(new PlayerSpawned(unnamed));

        // Subsequent spawn with the real name must still verify and refresh flags.
        Player named = mock(Player.class);
        when(named.getName()).thenReturn("Zezima");
        when(client.getLocalPlayer()).thenReturn(named);
        plugin.onPlayerSpawned(new PlayerSpawned(named));

        verify(apiClient, times(2)).verifyToken("CODE", "zezima");
        verify(apiClient, times(2)).fetchFeatureFlags("zezima");
    }

    @Test
    public void reloginViaPlayerSpawnedSchedulesLoginLootReconcileOnce() throws Exception {
        when(config.syncLootToServer()).thenReturn(true);
        when(verification.loadAccountToken("zezima")).thenReturn("CODE");
        when(apiClient.verifyToken("CODE", "zezima")).thenReturn(true);
        when(apiClient.fetchFeatureFlags("zezima")).thenReturn(flags(true));

        login("Zezima");
        gameState(GameState.LOGIN_SCREEN);
        login("Zezima");

        verify(executorService, times(2)).schedule(
                any(Runnable.class),
                org.mockito.ArgumentMatchers.eq(6_000L),
                org.mockito.ArgumentMatchers.eq(TimeUnit.MILLISECONDS));
    }
}
