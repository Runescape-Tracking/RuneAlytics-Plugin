package com.runealytics;

import com.google.gson.JsonObject;
import net.runelite.api.clan.ClanMember;
import net.runelite.api.clan.ClanRank;
import net.runelite.api.clan.ClanSettings;
import net.runelite.api.clan.ClanTitle;
import org.junit.Before;
import org.junit.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class ClanRosterSyncTest {
    private static final long T0 = 1_000_000_000L;

    private final ClanRosterSync sync = new ClanRosterSync();
    private final List<ClanMember> members = new ArrayList<>();
    private ClanSettings clan;

    @Before
    public void setUp() {
        clan = clan("Iron\u00A0Legion", members);
        members.add(member("Clan\u00A0Leader", ClanRank.OWNER, LocalDate.of(2024, 1, 2)));
        members.add(member("Zezima", new ClanRank(10), null));
    }

    static ClanSettings clan(String name, List<ClanMember> members) {
        ClanSettings clan = mock(ClanSettings.class);
        when(clan.getName()).thenReturn(name);
        when(clan.getMembers()).thenReturn(members);
        when(clan.titleForRank(any())).thenReturn(new ClanTitle(1, "Captain"));
        return clan;
    }

    static ClanMember member(String name, ClanRank rank, LocalDate joined) {
        ClanMember m = mock(ClanMember.class);
        when(m.getName()).thenReturn(name);
        when(m.getRank()).thenReturn(rank);
        when(m.getJoinDate()).thenReturn(joined);
        return m;
    }

    @Test
    public void buildsTheFullRosterWithRanksAndPlainSpaces() {
        JsonObject r = sync.next(clan, "clan leader", T0);

        assertEquals("{\"joined_at\":1704153600,\"clan_name\":\"Iron Legion\",\"player_rank\":\"Owner\",\"member_count\":2,"
                + "\"members\":[{\"username\":\"Clan Leader\",\"rank\":\"Owner\",\"joined_at\":1704153600},"
                + "{\"username\":\"Zezima\",\"rank\":\"Captain\"}]}", r.toString());
    }

    @Test
    public void leaderRanksKeepTheNamesTheWebsiteKnows() {
        members.add(member("Dep", ClanRank.DEPUTY_OWNER, null));
        members.add(member("Adm", ClanRank.ADMINISTRATOR, null));

        String r = sync.next(clan, "Zezima", T0).toString();
        assertEquals(true, r.contains("\"Deputy Owner\"") && r.contains("\"Administrator\"") && r.contains("\"player_rank\":\"Captain\""));
    }

    @Test
    public void sendsOnceThenOnlyOnChangeOrAfterSixHours() {
        JsonObject first = sync.next(clan, "Zezima", T0);
        sync.markSent(first, T0);

        assertNull(sync.next(clan, "Zezima", T0 + ClanRosterSync.MIN_GAP_MS));
        assertNotNull(sync.next(clan, "Zezima", T0 + ClanRosterSync.REFRESH_MS));

        members.remove(0);
        assertNull("changes wait for the gap too", sync.next(clan, "Zezima", T0 + ClanRosterSync.REFRESH_MS + 1));
        assertNotNull(sync.next(clan, "Zezima", T0 + ClanRosterSync.REFRESH_MS + ClanRosterSync.MIN_GAP_MS));
    }

    @Test
    public void aFailedSendIsRetriedAfterTheGap() {
        assertNotNull(sync.next(clan, "Zezima", T0));
        assertNull(sync.next(clan, "Zezima", T0 + 20_000));
        assertNotNull(sync.next(clan, "Zezima", T0 + ClanRosterSync.MIN_GAP_MS));
    }

    @Test
    public void sendsNothingWithoutACompleteRosterThatIncludesThePlayer() {
        assertNull("no clan, or not loaded yet", sync.next(null, "Zezima", T0));
        assertNull("not in this clan", sync.next(clan, "Someone Else", T0));
        assertNull("empty roster", sync.next(clan("Empty", new ArrayList<>()), "Zezima", T0));
        assertNotNull("none of those used up the gap", sync.next(clan, "Zezima", T0));
    }

    @Test
    public void blankAndRepeatedNamesAreSkipped() {
        members.add(member(null, new ClanRank(0), null));
        members.add(member(" ", new ClanRank(0), null));
        members.add(member("ZEZIMA", new ClanRank(0), null));

        assertEquals(2, sync.next(clan, "Zezima", T0).get("member_count").getAsInt());
    }

    @Test
    public void logoutForgetsWhatWasSentEvenIfASendWasStillRunning() {
        JsonObject inFlight = sync.next(clan, "Zezima", T0);
        sync.reset();
        sync.markSent(inFlight, T0 + 1);

        assertNotNull(sync.next(clan, "Zezima", T0 + 2));
        assertFalse(inFlight.has("username"));
    }

    @Test
    public void theLogSaysWhatHappenedOnceUntilItChanges() {
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(ClanRosterSync.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> lines = new ch.qos.logback.core.read.ListAppender<>();
        lines.start();
        ch.qos.logback.classic.Level before = logger.getLevel();
        logger.setLevel(ch.qos.logback.classic.Level.DEBUG);
        logger.addAppender(lines);
        try {
            sync.next(null, "Zezima", T0);
            sync.next(null, "Zezima", T0);
            sync.next(clan, "Someone Else", T0);
            sync.markSent(sync.next(clan, "Zezima", T0), T0);
        } finally {
            logger.detachAppender(lines);
            logger.setLevel(before);
        }

        assertEquals(3, lines.list.size());
        assertEquals("[Clan] Nothing to send: Someone Else isn't in the member list of Iron Legion", lines.list.get(1).getFormattedMessage());
        assertEquals("[Clan] Sent 2 members of \"Iron Legion\"", lines.list.get(2).getFormattedMessage());
    }
}
