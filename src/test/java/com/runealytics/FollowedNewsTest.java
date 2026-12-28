package com.runealytics;

import com.google.inject.Guice;
import net.runelite.api.Client;
import net.runelite.api.gameval.VarbitID;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.chat.ChatMessageManager;
import net.runelite.client.chat.QueuedMessage;
import net.runelite.client.config.ConfigManager;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class FollowedNewsTest {
    private static final String REPLY = "{\"players\":[],\"followed\":["
            + "{\"id\":\"a\",\"category\":\"drops\",\"player\":\"Zezima\",\"text\":\"received Tanzanite fang from Zulrah\",\"item\":\"Tanzanite fang\",\"gp\":20000000},"
            + "{\"id\":\"b\",\"category\":\"pets\",\"player\":\"Zezima\",\"text\":\"got Pet snakeling from Zulrah\",\"gp\":null},"
            + "{\"id\":\"c\",\"category\":\"quests\",\"player\":\"B0aty\",\"text\":\"completed <col=ff0000>Dragon Slayer II\"}]}";

    private final Client client = mock(Client.class);
    private final ClientThread clientThread = mock(ClientThread.class);
    private final ChatMessageManager chat = mock(ChatMessageManager.class);
    private final RunealyticsConfig config = mock(RunealyticsConfig.class);
    private final ConfigManager configManager = mock(ConfigManager.class);
    private final Map<String, String> saved = new HashMap<>();
    private FollowedNews news;

    @Before
    public void setUp() {
        doAnswer(i -> { ((Runnable) i.getArgument(0)).run(); return null; }).when(clientThread).invokeLater(any(Runnable.class));
        when(configManager.getConfiguration(anyString(), anyString())).thenAnswer(i -> saved.get(i.<String>getArgument(1)));
        doAnswer(i -> saved.put(i.getArgument(1), i.getArgument(2))).when(configManager).setConfiguration(anyString(), anyString(), anyString());
        when(config.followedChat()).thenReturn(true);
        when(config.followedDrops()).thenReturn(true);
        when(config.followedPets()).thenReturn(true);
        when(config.followedQuests()).thenReturn(true);
        news = Guice.createInjector(b -> {
            b.bind(Client.class).toInstance(client);
            b.bind(ClientThread.class).toInstance(clientThread);
            b.bind(ChatMessageManager.class).toInstance(chat);
            b.bind(RunealyticsConfig.class).toInstance(config);
            b.bind(ConfigManager.class).toInstance(configManager);
        }).getInstance(FollowedNews.class);
    }

    private List<String> shown() {
        ArgumentCaptor<QueuedMessage> sent = ArgumentCaptor.forClass(QueuedMessage.class);
        verify(chat, atLeast(0)).queue(sent.capture());
        return sent.getAllValues().stream().map(QueuedMessage::getRuneLiteFormattedMessage).collect(Collectors.toList());
    }

    @Test
    public void showsEachItemOnceWithTheNameInItsOwnColour() {
        news.onHeartbeat(REPLY, Collections.emptyMap());
        news.onHeartbeat(REPLY, Collections.emptyMap());
        assertEquals(3, shown().size());
        assertEquals("<col=0033cc>Zezima</col> <col=005a00>received </col><col=7800b4>Tanzanite fang</col><col=005a00> from Zulrah</col><col=7800b4> - 20M GP</col>", shown().get(0));
        assertFalse("website text can't add its own tags", shown().get(2).contains("<col=ff0000>"));
    }

    @Test
    public void usesBrightColoursOnTheSeeThroughChatBox() {
        when(client.isResized()).thenReturn(true);
        when(client.getVarbitValue(VarbitID.CHATBOX_TRANSPARENCY)).thenReturn(1);
        news.onHeartbeat(REPLY, Collections.emptyMap());
        assertEquals("<col=5cc8ff>Zezima</col> <col=7cfc7c>got Pet snakeling from Zulrah</col>", shown().get(1));
    }

    @Test
    public void colorsTheValueByItsSize() {
        String[] expected = {"9999999", "<col=805000>", "10000000", "<col=7800b4>", "3000000000", "<col=7800b4>"};
        for (int i = 0; i < expected.length; i += 2) {
            news.onHeartbeat("{\"followed\":[{\"id\":\"v" + i + "\",\"category\":\"drops\",\"player\":\"A\",\"text\":\"x\",\"gp\":" + expected[i] + "}]}", Collections.emptyMap());
            String line = shown().get(i / 2);
            assertEquals(line, true, line.contains(expected[i + 1] + " - "));
        }
    }

    @Test
    public void clanMembersStartWithTheClanName() {
        String clan = "{\"followed\":[{\"id\":\"1\",\"category\":\"drops\",\"clan\":\"Ransacked\",\"followed\":%s,\"player\":\"Genifer\","
                + "\"text\":\"has received Twisted bow from Chambers of Xeric\",\"item\":\"Twisted bow\",\"gp\":2281727183}]}";
        news.onHeartbeat(String.format(clan, "false"), Collections.emptyMap());
        assertEquals("off, and not followed", 0, shown().size());

        when(config.followedClan()).thenReturn(true);
        news.onHeartbeat(String.format(clan, "false").replace("\"1\"", "\"2\""), Collections.emptyMap());
        assertEquals("[Ransacked] <col=0033cc>Genifer</col> <col=005a00>has received </col><col=7800b4>Twisted bow</col>"
                + "<col=005a00> from Chambers of Xeric</col><col=7800b4> - 2.2B GP</col>", shown().get(0));
    }

    @Test
    public void obeysTheSettings() {
        when(config.followedChat()).thenReturn(false);
        news.onHeartbeat(REPLY, Collections.emptyMap());
        assertEquals("the main switch", 0, shown().size());
    }

    private void reply(String levels, Map<String, String> sent) {
        news.onHeartbeat("{\"news_settings\":{\"followedLevels\":" + levels + ",\"followedMinValue\":10000000,\"syncTimeout\":1}}", sent);
    }

    @Test
    public void settingsFollowTheWebsite() {
        saved.put("followedLevels", "true");
        saved.put("followedMinValue", "0");
        assertEquals("nothing to send before the first reply", 0, news.changes().size());
        reply("false", Collections.emptyMap());
        assertEquals("false", saved.get("followedLevels"));
        assertEquals("10000000", saved.get("followedMinValue"));
        assertFalse("only the news settings", saved.containsKey("syncTimeout"));
        assertEquals("not echoed back", 0, news.changes().size());
        reply("true", Collections.emptyMap());
        assertEquals("true", saved.get("followedLevels"));
    }

    @Test
    public void settingsChangedHereAreSentAndKept() {
        saved.put("followedLevels", "true");
        reply("true", Collections.emptyMap());

        saved.put("followedLevels", "false");
        reply("true", Collections.emptyMap());
        assertEquals("a reply to an older heartbeat can't undo it", "false", saved.get("followedLevels"));
        Map<String, String> sent = news.changes();
        assertEquals(Collections.singletonMap("followedLevels", "false"), sent);
        reply("false", sent);
        assertEquals("saved there", 0, news.changes().size());

        saved.put("followedMinValue", "5");
        sent = news.changes();
        reply("false", sent);
        assertEquals("the website didn't accept 5", "10000000", saved.get("followedMinValue"));
        assertEquals(0, news.changes().size());
    }

    @Test
    public void eachTypeHasItsOwnSwitch() {
        when(config.followedDrops()).thenReturn(false);
        when(config.followedPets()).thenReturn(false);
        when(config.followedQuests()).thenReturn(false);
        String[] types = {"drops", "pets", "skills", "totals", "quests", "diaries", "kc", "prestige", "pb", "events", "something new"};
        assertEquals("all off", 0, shownOf(types, 0));

        when(config.followedLevels()).thenReturn(true);
        assertEquals("skills and totals", 2, shownOf(types, 1));
        when(config.followedLevels()).thenReturn(false);
        when(config.followedKillCounts()).thenReturn(true);
        assertEquals("kill counts and prestige", 2 + 2, shownOf(types, 2));
        when(config.followedKillCounts()).thenReturn(false);
        when(config.followedDiaries()).thenReturn(true);
        assertEquals(4 + 1, shownOf(types, 3));
        when(config.followedDiaries()).thenReturn(false);
        when(config.followedBests()).thenReturn(true);
        assertEquals(5 + 1, shownOf(types, 4));
        when(config.followedBests()).thenReturn(false);
        when(config.followedOther()).thenReturn(true);
        assertEquals("events and types added later", 6 + 2, shownOf(types, 5));
    }

    /** Sends one item of each type; returns how many lines have been shown so far. */
    private int shownOf(String[] types, int round) {
        for (String type : types)
            news.onHeartbeat("{\"followed\":[{\"id\":\"" + type + round + "\",\"category\":\"" + type + "\",\"player\":\"A\",\"text\":\"x\"}]}", Collections.emptyMap());
        return shown().size();
    }

    @Test
    public void repliesWithoutNewsShowNothing() {
        news.onHeartbeat("{\"players\":[]}", Collections.emptyMap());
        news.onHeartbeat("", Collections.emptyMap());
        news.onHeartbeat("null", Collections.emptyMap());
        Mockito.verifyNoInteractions(chat);
    }

    @Test
    public void nullSettingValuesAreIgnoredWithoutBreakingNews() {
        saved.put("followedDrops", "true");
        news.onHeartbeat("{\"news_settings\":{\"followedDrops\":null,\"followedLevels\":false},"
                + "\"followed\":[{\"id\":\"n1\",\"category\":\"drops\",\"player\":\"Zezima\",\"text\":\"got loot\"}]}",
                Collections.emptyMap());
        assertEquals("true", saved.get("followedDrops"));
        assertEquals("false", saved.get("followedLevels"));
        assertEquals(1, shown().size());
    }

    @Test
    public void valuesAreShortened() {
        long[] gp = {0, 950, 1_000, 1_450, 999_999, 1_400_000, 9_999_999, 1_600_300_000L, 100_000_000_000L};
        String[] text = {"0", "950", "1K", "1.4K", "999.9K", "1.4M", "9.9M", "1.6B", "100B"};
        for (int i = 0; i < gp.length; i++) assertEquals(text[i], FollowedNews.shortGp(gp[i]));
    }

    @Test
    public void aDamagedSavedValueDoesNotStopTheHeartbeat() {
        saved.put("followedSynced", "{\"followedDrops\":");
        assertEquals(Collections.emptyMap(), news.changes());
    }
}
