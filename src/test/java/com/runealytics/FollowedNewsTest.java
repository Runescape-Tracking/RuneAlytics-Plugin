package com.runealytics;

import com.google.inject.Guice;
import net.runelite.api.Client;
import net.runelite.api.gameval.VarbitID;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.chat.ChatMessageManager;
import net.runelite.client.chat.QueuedMessage;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.util.List;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class FollowedNewsTest {
    private static final String REPLY = "{\"players\":[],\"followed\":["
            + "{\"id\":\"a\",\"kind\":\"drop\",\"player\":\"Zezima\",\"text\":\"received Tanzanite fang from Zulrah\",\"item\":\"Tanzanite fang\",\"gp\":20000000},"
            + "{\"id\":\"b\",\"kind\":\"drop\",\"player\":\"Zezima\",\"text\":\"got Pet snakeling from Zulrah\",\"gp\":null},"
            + "{\"id\":\"c\",\"kind\":\"achievement\",\"player\":\"B0aty\",\"text\":\"completed <col=ff0000>Dragon Slayer II\"}]}";

    private final Client client = mock(Client.class);
    private final ClientThread clientThread = mock(ClientThread.class);
    private final ChatMessageManager chat = mock(ChatMessageManager.class);
    private final RunealyticsConfig config = mock(RunealyticsConfig.class);
    private FollowedNews news;

    @Before
    public void setUp() {
        doAnswer(i -> { ((Runnable) i.getArgument(0)).run(); return null; }).when(clientThread).invokeLater(any(Runnable.class));
        when(config.followedDrops()).thenReturn(true);
        when(config.followedAchievements()).thenReturn(true);
        news = Guice.createInjector(b -> {
            b.bind(Client.class).toInstance(client);
            b.bind(ClientThread.class).toInstance(clientThread);
            b.bind(ChatMessageManager.class).toInstance(chat);
            b.bind(RunealyticsConfig.class).toInstance(config);
        }).getInstance(FollowedNews.class);
    }

    private List<String> shown() {
        ArgumentCaptor<QueuedMessage> sent = ArgumentCaptor.forClass(QueuedMessage.class);
        verify(chat, atLeast(0)).queue(sent.capture());
        return sent.getAllValues().stream().map(QueuedMessage::getRuneLiteFormattedMessage).collect(Collectors.toList());
    }

    @Test
    public void showsEachItemOnceWithTheNameInItsOwnColour() {
        news.onHeartbeat(REPLY);
        news.onHeartbeat(REPLY);
        assertEquals(3, shown().size());
        assertEquals("<col=0033cc>Zezima</col> <col=005a00>received </col><col=7800b4>Tanzanite fang</col><col=005a00> from Zulrah</col><col=7800b4> - 20M GP value</col>", shown().get(0));
        assertFalse("website text can't add its own tags", shown().get(2).contains("<col=ff0000>"));
    }

    @Test
    public void usesBrightColoursOnTheSeeThroughChatBox() {
        when(client.isResized()).thenReturn(true);
        when(client.getVarbitValue(VarbitID.CHATBOX_TRANSPARENCY)).thenReturn(1);
        news.onHeartbeat(REPLY);
        assertEquals("<col=5cc8ff>Zezima</col> <col=7cfc7c>got Pet snakeling from Zulrah</col>", shown().get(1));
    }

    @Test
    public void colorsTheValueByItsSize() {
        String[] expected = {"9999999", "<col=805000>", "10000000", "<col=7800b4>", "3000000000", "<col=7800b4>"};
        for (int i = 0; i < expected.length; i += 2) {
            news.onHeartbeat("{\"followed\":[{\"id\":\"v" + i + "\",\"kind\":\"drop\",\"player\":\"A\",\"text\":\"x\",\"gp\":" + expected[i] + "}]}");
            String line = shown().get(i / 2);
            assertEquals(line, true, line.contains(expected[i + 1] + " - "));
        }
    }

    @Test
    public void clanMembersStartWithTheClanName() {
        String clan = "{\"followed\":[{\"id\":\"1\",\"kind\":\"drop\",\"clan\":\"Ransacked\",\"followed\":%s,\"player\":\"Genifer\","
                + "\"text\":\"has received Twisted bow from Chambers of Xeric\",\"item\":\"Twisted bow\",\"gp\":2281727183}]}";
        news.onHeartbeat(String.format(clan, "false"));
        assertEquals("off, and not followed", 0, shown().size());

        when(config.followedClan()).thenReturn(true);
        news.onHeartbeat(String.format(clan, "false").replace("\"1\"", "\"2\""));
        assertEquals("[Ransacked] <col=0033cc>Genifer</col> <col=005a00>has received </col><col=7800b4>Twisted bow</col>"
                + "<col=005a00> from Chambers of Xeric</col><col=7800b4> - 2.2B GP value</col>", shown().get(0));
    }

    @Test
    public void obeysTheSettings() {
        when(config.followedMinValue()).thenReturn(50_000_000);
        when(config.followedAchievements()).thenReturn(false);
        news.onHeartbeat(REPLY);
        assertEquals("only the pet, which has no price", 1, shown().size());

        when(config.followedDrops()).thenReturn(false);
        assertFalse(news.wanted());
    }

    @Test
    public void repliesWithoutNewsShowNothing() {
        news.onHeartbeat("{\"players\":[]}");
        Mockito.verifyNoInteractions(chat);
    }

    @Test
    public void valuesAreShortened() {
        long[] gp = {0, 950, 1_000, 1_450, 999_999, 1_400_000, 9_999_999, 1_600_300_000L, 100_000_000_000L};
        String[] text = {"0", "950", "1K", "1.4K", "999.9K", "1.4M", "9.9M", "1.6B", "100B"};
        for (int i = 0; i < gp.length; i++) assertEquals(text[i], FollowedNews.shortGp(gp[i]));
    }
}
