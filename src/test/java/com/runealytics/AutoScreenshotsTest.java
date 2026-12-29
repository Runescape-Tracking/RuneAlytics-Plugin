package com.runealytics;

import com.google.gson.Gson;
import net.runelite.api.Client;
import net.runelite.api.Experience;
import net.runelite.api.GameState;
import net.runelite.api.ScriptID;
import net.runelite.api.Skill;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.gameval.VarClientID;
import net.runelite.api.gameval.VarbitID;
import net.runelite.api.widgets.Widget;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.chat.ChatMessageManager;
import net.runelite.client.chat.QueuedMessage;
import net.runelite.client.ui.DrawManager;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.Image;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Consumer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class AutoScreenshotsTest {
    @Mock private Client client;
    @Mock private ClientThread clientThread;
    @Mock private RunealyticsConfig config;
    @Mock private RuneAlyticsState state;
    @Mock private CurrentPlayerIdentityService identity;
    @Mock private RunealyticsApiClient api;
    @Mock private DrawManager drawManager;
    @Mock private ChatMessageManager chat;
    @Mock private ScheduledExecutorService executor;
    @Mock private WebWorker webWorker;
    @InjectMocks private AutoScreenshots screenshots;

    /** The scheduled captures, run by hand with {@link #passTime}. */
    private final List<Runnable> due = new ArrayList<>();
    private final BossKillStats boss = new BossKillStats("Zulrah", 1);

    @Before
    public void setUp() {
        MockitoAnnotations.openMocks(this);
        when(config.screenshots()).thenReturn(true);
        when(config.screenshotDrops()).thenReturn(true);
        when(config.screenshotPets()).thenReturn(true);
        when(config.screenshotCollectionLog()).thenReturn(true);
        when(config.screenshotLevels()).thenReturn(true);
        when(config.screenshotHideChat()).thenReturn(true);
        when(config.screenshotMinValue()).thenReturn(1_000_000);
        when(config.screenshotMinLevel()).thenReturn(90);
        when(state.isScreenshotsEnabled()).thenReturn(true);
        when(state.isVerified()).thenReturn(true);
        when(state.getVerificationCode()).thenReturn("TOKEN");
        when(identity.canSync()).thenReturn(true);
        when(client.getGameState()).thenReturn(GameState.LOGGED_IN);
        when(client.getCanvasWidth()).thenReturn(800);
        when(client.getCanvasHeight()).thenReturn(600);
        when(executor.schedule(any(Runnable.class), anyLong(), any())).thenAnswer(i -> { due.add(i.getArgument(0)); return null; });
        doAnswer(i -> { ((Runnable) i.getArgument(0)).run(); return null; }).when(clientThread).invokeLater(any(Runnable.class));
        doAnswer(i -> { ((Runnable) i.getArgument(0)).run(); return null; }).when(webWorker).execute(any());
        doAnswer(i -> { ((Consumer<Image>) i.getArgument(0)).accept(white(800, 600)); return null; }).when(drawManager).requestNextFrameListener(any());
    }

    private void passTime() {
        List<Runnable> now = new ArrayList<>(due);
        due.clear();
        now.forEach(Runnable::run);
    }

    private static BufferedImage white(int w, int h) {
        BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = image.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, w, h);
        g.dispose();
        return image;
    }

    private static LootStorageData.KillRecord kill(String item, int quantity, long value) {
        LootStorageData.DropRecord drop = new LootStorageData.DropRecord();
        drop.setItemName(item);
        drop.setQuantity(quantity);
        drop.setTotalValue(value);
        LootStorageData.KillRecord kill = new LootStorageData.KillRecord();
        kill.setTimestamp(System.currentTimeMillis());
        kill.setDrops(new ArrayList<>(Collections.singletonList(drop)));
        return kill;
    }

    private void neverSent() {
        passTime();
        verify(api, never()).sendScreenshot(any(), any(), any(), any());
    }

    @Test
    public void aBigDropIsSentOnceEvenWhenItsKillIsReportedAgain() {
        LootStorageData.KillRecord kill = kill("Tanzanite fang", 1, 4_260_000);
        screenshots.onLootUpdated(boss, kill);
        passTime();
        screenshots.onLootUpdated(boss, kill);
        passTime();
        verify(api, times(1)).sendScreenshot(eq("TOKEN"), eq("drop"), eq("Tanzanite fang (4.2M GP) from Zulrah"), any());
    }

    @Test
    public void thingsInTheSameMomentShareOnePicture() {
        screenshots.onPet(() -> "Zulrah");
        screenshots.onLootUpdated(boss, kill("Zulrah's scales", 9000, 2_000_000));
        screenshots.onXp(Skill.RANGED, Experience.getXpForLevel(99) - 5, Experience.getXpForLevel(99));
        passTime();
        verify(api, times(1)).sendScreenshot(any(), eq("drop"),
                eq("New pet from Zulrah + 9000 x Zulrah's scales (2M GP) from Zulrah + Level 99 Ranged"), any());
    }

    @Test
    public void aNewCollectionLogItemCountsWhateverItIsWorth() {
        screenshots.onGameMessage("Your Zulrah kill count is: <col=ff0000>12</col>.");
        assertTrue(due.isEmpty());
        screenshots.onGameMessage("New item added to your collection log: <col=ef1020>Jar of swamp</col>");
        passTime();
        verify(api).sendScreenshot(any(), eq("drop"), eq("New in the collection log: Jar of swamp"), any());
    }

    @Test
    public void thePopUpOfTheGameCountsTooButOnlyForTheCollectionLog() {
        when(client.getVarcStrValue(VarClientID.NOTIFICATION_TITLE)).thenReturn("Combat Task Completed!");
        when(client.getVarcStrValue(VarClientID.NOTIFICATION_MAIN)).thenReturn("New item:<br><col=ffffff>Jar of swamp</col>");
        popUp();
        assertTrue(due.isEmpty());
        when(client.getVarcStrValue(VarClientID.NOTIFICATION_TITLE)).thenReturn("Collection log");
        screenshots.onScript(ScriptID.NOTIFICATION_DELAY);
        assertTrue("not started: an older text", due.isEmpty());
        popUp();
        screenshots.onGameMessage("New item added to your collection log: Jar of swamp");
        passTime();
        verify(api, times(1)).sendScreenshot(any(), eq("drop"), eq("New in the collection log: Jar of swamp"), any());
    }

    private void popUp() {
        screenshots.onScript(ScriptID.NOTIFICATION_START);
        screenshots.onScript(ScriptID.NOTIFICATION_DELAY);
    }

    @Test
    public void noSecondPictureWhenABigDropIsPickedUpAndNoneWhenSwitchedOff() {
        screenshots.onLootUpdated(boss, kill("Tanzanite fang", 1, 4_260_000));
        passTime();
        screenshots.onGameMessage("New item added to your collection log: Tanzanite fang");
        when(config.screenshotCollectionLog()).thenReturn(false);
        screenshots.onGameMessage("New item added to your collection log: Magic fang");
        passTime();
        verify(api, times(1)).sendScreenshot(any(), any(), any(), any());
    }

    @Test
    public void anAnnouncedCountWithoutLootAndThingsMadeAreNoDrops() {
        screenshots.onLootUpdated(boss, null);
        screenshots.onLootUpdated(new BossKillStats(LootTrackerManager.SKILLING_PREFIX + "Crafting", 1), kill("Zenyte", 1, 9_000_000));
        neverSent();
    }

    @Test
    public void lootThatComesLateToItsKillStillCounts() {
        LootStorageData.KillRecord kill = kill("Tanzanite fang", 1, 4_260_000);
        kill.setTimestamp(System.currentTimeMillis() - 60_000);
        kill.setLootAt(System.currentTimeMillis());
        screenshots.onLootUpdated(boss, kill);
        passTime();
        verify(api, times(1)).sendScreenshot(any(), any(), any(), any());
    }

    @Test
    public void aLatePopUpAndAKillReportedAfterAnotherOneGetNoSecondPicture() {
        LootStorageData.KillRecord first = kill("Tanzanite fang", 1, 4_260_000);
        first.setEventId("a");
        LootStorageData.KillRecord reloaded = kill("Tanzanite fang", 1, 4_260_000);
        reloaded.setEventId("a");
        screenshots.onLootUpdated(boss, first);
        passTime();
        screenshots.onLootUpdated(boss, kill("Magic fang", 1, 5_000_000));
        passTime();
        screenshots.onLootUpdated(boss, reloaded);
        screenshots.onGameMessage("New item added to your collection log: Jar of swamp");
        passTime();
        when(client.getVarcStrValue(VarClientID.NOTIFICATION_TITLE)).thenReturn("Collection log");
        when(client.getVarcStrValue(VarClientID.NOTIFICATION_MAIN)).thenReturn("New item:<br>Jar of swamp");
        popUp();
        passTime();
        verify(api, times(3)).sendScreenshot(any(), any(), any(), any());
    }

    @Test
    public void anItemWhoseDropPictureWasNotTakenStillGetsOne() {
        when(client.getVarbitValue(VarbitID.PVP_AREA_CLIENT)).thenReturn(1);
        screenshots.onLootUpdated(boss, kill("Tanzanite fang", 1, 4_260_000));
        neverSent();
        when(client.getVarbitValue(VarbitID.PVP_AREA_CLIENT)).thenReturn(0);
        screenshots.onGameMessage("New item added to your collection log: Tanzanite fang");
        passTime();
        verify(api).sendScreenshot(any(), any(), eq("New in the collection log: Tanzanite fang"), any());
    }

    @Test
    public void nothingGoesToTheNextCharacter() {
        screenshots.onPet(() -> "Zulrah");
        when(state.getVerificationCode()).thenReturn("OTHER");
        neverSent();
        screenshots.onXp(Skill.RANGED, Experience.getXpForLevel(98), Experience.getXpForLevel(101));
        passTime();
        verify(api, times(1)).sendScreenshot(eq("OTHER"), eq("achievement"), eq("Level 99 Ranged"), any());
    }

    @Test
    public void anUploadIsNotTriedAgainOnceSwitchedOff() {
        when(api.sendScreenshot(any(), any(), any(), any())).thenReturn("");
        when(webWorker.schedule(any(Runnable.class), anyLong(), any())).thenAnswer(i -> { due.add(i.getArgument(0)); return null; });
        screenshots.onPet(() -> null);
        passTime();
        when(config.screenshots()).thenReturn(false);
        passTime();
        verify(api, times(1)).sendScreenshot(any(), any(), any(), any());
    }

    @Test
    public void theLevelUpMessageIsNotHidden() throws Exception {
        Widget box = widget(new Rectangle(0, 400, 500, 200), "");
        Widget level = widget(new Rectangle(0, 400, 500, 150), "");
        when(client.getWidget(InterfaceID.Chatbox.UNIVERSE)).thenReturn(box);
        when(client.getWidget(InterfaceID.LevelupDisplay.UNIVERSE)).thenReturn(level);
        screenshots.onXp(Skill.COOKING, Experience.getXpForLevel(90) - 1, Experience.getXpForLevel(90));
        passTime();
        assertLight(sentPicture(), 250, 500);
    }

    @Test
    public void levelsCountFromTheChosenLevelAndOnlyWhenReached() {
        screenshots.onXp(Skill.COOKING, Experience.getXpForLevel(89) - 1, Experience.getXpForLevel(89));
        screenshots.onXp(Skill.COOKING, Experience.getXpForLevel(90), Experience.getXpForLevel(90) + 50);
        screenshots.onXp(Skill.COOKING, Experience.getXpForLevel(100) - 1, Experience.getXpForLevel(100));
        assertTrue(due.isEmpty());
        screenshots.onXp(Skill.COOKING, Experience.getXpForLevel(90) - 1, Experience.getXpForLevel(90));
        passTime();
        verify(api).sendScreenshot(any(), eq("achievement"), eq("Level 90 Cooking"), any());
    }

    @Test
    public void nothingForCheapOldOrUnwantedMoments() {
        screenshots.onLootUpdated(boss, kill("Coins", 1, 999_999));
        LootStorageData.KillRecord old = kill("Tanzanite fang", 1, 4_000_000);
        old.setTimestamp(System.currentTimeMillis() - AutoScreenshots.FRESH_MS - 1000);
        screenshots.onLootUpdated(boss, old);
        when(config.screenshotPets()).thenReturn(false);
        screenshots.onPet(() -> null);
        neverSent();
    }

    @Test
    public void nothingWhileSwitchedOffHereOrOnTheWebsite() {
        when(config.screenshots()).thenReturn(false);
        screenshots.onPet(() -> null);
        when(config.screenshots()).thenReturn(true);
        when(state.isScreenshotsEnabled()).thenReturn(false);
        screenshots.onPet(() -> null);
        when(state.isScreenshotsEnabled()).thenReturn(true);
        when(state.isVerified()).thenReturn(false);
        screenshots.onPet(() -> null);
        neverSent();
    }

    @Test
    public void neverInTheWilderness() {
        when(client.getVarbitValue(VarbitID.INSIDE_WILDERNESS)).thenReturn(1);
        screenshots.onPet(() -> null);
        neverSent();
    }

    @Test
    public void neverWithTheBankOrPinOpenAnotherCharacterOrLoggedOut() {
        Widget open = mock(Widget.class);
        when(client.getWidget(InterfaceID.BANKPIN_KEYPAD, 0)).thenReturn(open);
        screenshots.onPet(() -> null);
        neverSent();
        when(client.getWidget(InterfaceID.BANKPIN_KEYPAD, 0)).thenReturn(null);
        when(client.getWidget(InterfaceID.BANKMAIN, 0)).thenReturn(open);
        screenshots.onPet(() -> null);
        neverSent();
        when(client.getWidget(InterfaceID.BANKMAIN, 0)).thenReturn(null);
        when(identity.canSync()).thenReturn(false);
        screenshots.onPet(() -> null);
        neverSent();
        when(identity.canSync()).thenReturn(true);
        when(client.getGameState()).thenReturn(GameState.LOGIN_SCREEN);
        screenshots.onPet(() -> null);
        neverSent();
    }

    @Test
    public void chatAndPrivateMessagesArePaintedOver() throws Exception {
        Widget box = widget(new Rectangle(0, 400, 500, 200), "");
        Widget pm = widget(new Rectangle(0, 0, 800, 600), "");   // the layer covers the game: only its lines count
        Widget line = widget(new Rectangle(10, 300, 200, 15), "From Bob: hi");
        when(pm.getDynamicChildren()).thenReturn(new Widget[]{line});
        when(client.getWidget(InterfaceID.Chatbox.UNIVERSE)).thenReturn(box);
        when(client.getWidget(InterfaceID.PmChat.CONTAINER)).thenReturn(pm);

        screenshots.onPet(() -> null);
        passTime();
        BufferedImage sent = sentPicture();
        assertDark(sent, 250, 500);
        assertDark(sent, 100, 307);
        assertLight(sent, 400, 100);
        assertLight(sent, 700, 500);
    }

    @Test
    public void hiddenAreasFollowStretchedModeAndTheSmallerSize() throws Exception {
        // The game is 800x600, drawn at 3200x2400, sent at 1600x1200.
        byte[] jpg = AutoScreenshots.encode(white(3200, 2400), new Dimension(800, 600), Collections.singletonList(new Rectangle(0, 400, 500, 200)));
        BufferedImage sent = ImageIO.read(new ByteArrayInputStream(jpg));
        assertEquals(1600, sent.getWidth());
        assertEquals(1200, sent.getHeight());
        assertDark(sent, 990, 1190);
        assertDark(sent, 5, 805);
        assertLight(sent, 1020, 1190);
        assertLight(sent, 5, 780);
    }

    @Test
    public void aBusyPictureStaysSmallEnoughToUpload() throws Exception {
        // Coarse noise: much harder to compress than any game scene.
        BufferedImage noise = new BufferedImage(2560, 1440, BufferedImage.TYPE_INT_RGB);
        Random random = new Random(1);
        for (int y = 0; y < 1440; y += 4) for (int x = 0; x < 2560; x += 4) {
            int rgb = random.nextInt(0x1000000);
            for (int i = 0; i < 16; i++) noise.setRGB(x + i % 4, y + i / 4, rgb);
        }
        int size = AutoScreenshots.encode(noise, new Dimension(2560, 1440), Collections.emptyList()).length;
        assertTrue("was " + size, size <= AutoScreenshots.MAX_BYTES);
    }

    @Test
    public void triesAgainOnlyWhenItMayWorkLater() {
        when(api.sendScreenshot(any(), any(), any(), any())).thenReturn("");
        when(webWorker.schedule(any(Runnable.class), anyLong(), any())).thenAnswer(i -> { due.add(i.getArgument(0)); return null; });
        screenshots.onPet(() -> null);
        for (int i = 0; i < 6; i++) passTime();
        verify(api, times(3)).sendScreenshot(any(), any(), any(), any());
        verify(chat, never()).queue(any());
    }

    @Test
    public void aRefusalIsToldOnce() {
        when(api.sendScreenshot(any(), any(), any(), any())).thenReturn("You have 50 screenshots.");
        screenshots.onPet(() -> null);
        passTime();
        screenshots.onPet(() -> null);
        passTime();
        ArgumentCaptor<QueuedMessage> message = ArgumentCaptor.forClass(QueuedMessage.class);
        verify(chat, times(1)).queue(message.capture());
        assertTrue(message.getValue().getRuneLiteFormattedMessage().contains("You have 50 screenshots."));
    }

    @Test
    public void theRequestAndTheAnswers() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            when(config.apiUrl()).thenReturn(server.url("/api").toString());
            when(config.syncTimeout()).thenReturn(5);
            RunealyticsApiClient real = new RunealyticsApiClient(new OkHttpClient(), config, state, new Gson());
            server.enqueue(new MockResponse().setResponseCode(201).setBody("{}"));
            server.enqueue(new MockResponse().setResponseCode(503));
            server.enqueue(new MockResponse().setResponseCode(422).setBody("{\"message\":\"Too many.\"}"));
            server.enqueue(new MockResponse().setResponseCode(404).setBody("nope"));

            assertNull(real.sendScreenshot("TOKEN", "drop", "Fang", new byte[]{1, 2, 3}));
            okhttp3.mockwebserver.RecordedRequest r = server.takeRequest();
            assertEquals("/api/plugin/v1/accounts/me/screenshots", r.getPath());
            assertEquals("Bearer TOKEN", r.getHeader("Authorization"));
            String body = r.getBody().readUtf8();
            assertTrue(body.contains("name=\"kind\"") && body.contains("Fang") && body.contains("filename=\"screenshot.jpg\"") && body.contains("image/jpeg"));

            assertEquals("", real.sendScreenshot("TOKEN", "drop", "Fang", new byte[]{1}));
            assertEquals("Too many.", real.sendScreenshot("TOKEN", "drop", "Fang", new byte[]{1}));
            assertEquals("it answered with error 404", real.sendScreenshot("TOKEN", "drop", "Fang", new byte[]{1}));
        }
    }

    private static Widget widget(Rectangle bounds, String text) {
        Widget w = mock(Widget.class);
        when(w.getBounds()).thenReturn(bounds);
        when(w.getText()).thenReturn(text);
        return w;
    }

    private BufferedImage sentPicture() throws Exception {
        ArgumentCaptor<byte[]> jpg = ArgumentCaptor.forClass(byte[].class);
        verify(api).sendScreenshot(any(), any(), any(), jpg.capture());
        return ImageIO.read(new ByteArrayInputStream(jpg.getValue()));
    }

    private static void assertDark(BufferedImage image, int x, int y) {
        assertTrue("visible at " + x + "," + y, (image.getRGB(x, y) & 0xFF) < 40);
    }

    private static void assertLight(BufferedImage image, int x, int y) {
        assertTrue("covered at " + x + "," + y, (image.getRGB(x, y) & 0xFF) > 215);
    }
}
