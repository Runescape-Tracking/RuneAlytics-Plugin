package com.runealytics;

import net.runelite.api.Client;
import net.runelite.api.NPC;
import net.runelite.api.gameval.NpcID;
import net.runelite.api.gameval.VarPlayerID;
import net.runelite.api.gameval.VarbitID;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

/** What is sent with raid and run loot, so the website knows the chance it had. */
public class RunDetailsTest {
    private final Client client = mock(Client.class);
    private final RunDetails runs = new RunDetails();

    @Before
    public void loggedIn() {
        for (int i = 0; i < 8; i++) delves(i, 10 - i);
        runs.onTick(client, false);
    }

    private void delves(int index, int count) {
        when(client.getVarpValue(VarPlayerID.DOM_LEVEL_1_COMPLETIONS + index)).thenReturn(count);
    }

    private static CompletionTracker.Completion done(String source, String team) {
        CompletionTracker.Completion c = new CompletionTracker.Completion();
        c.source = source;
        c.team = team;
        return c;
    }

    private static NPC npc(int id, String name) {
        NPC npc = mock(NPC.class);
        when(npc.getId()).thenReturn(id);
        when(npc.getName()).thenReturn(name);
        return npc;
    }

    @Test
    public void chambersPointsComeFromTheGameAndAreUsedOnce() {
        when(client.getVarpValue(VarPlayerID.RAIDS_PLAYERSCORE)).thenReturn(31_250);
        when(client.getVarbitValue(VarbitID.RAIDS_CLIENT_PARTYSCORE)).thenReturn(94_000);
        runs.onCompletion(done("Chambers of Xeric Challenge Mode", "3 players"), client);

        RunDetails.Run run = runs.take("Chambers of Xeric");
        assertEquals(31_250, (int) run.points);
        assertEquals(94_000, (int) run.partyPoints);
        assertNull(run.pointsEstimated);
        assertEquals("3 players", run.team);
        assertEquals("Chambers of Xeric Challenge Mode", run.source);
        assertFalse("the next chest is another raid", runs.take("Chambers of Xeric").known());
    }

    @Test
    public void theatreHasATeamButNoPoints() {
        runs.onCompletion(done("Theatre of Blood: Hard Mode", "4 players"), client);
        RunDetails.Run run = runs.take("Theatre of Blood");
        assertNull(run.points);
        assertEquals("4 players", run.team);
    }

    @Test
    public void tombsPointsAreEstimatedFromDamage() {
        runs.onTick(client, true);
        runs.onTombsHit(npc(NpcID.TOA_BABA, "Ba-Ba"), 1_000);           // x2
        runs.onTombsHit(npc(1, "Het's Seal"), 100);                     // x2.5
        runs.onTombsHit(npc(NpcID.TOA_WARDEN_TUMEKEN_CORE, "Core"), 500);  // nothing
        runs.onMessage("Challenge complete: Ba-Ba. Duration: <col=ef1020>2:10</col>.", 2);
        runs.onTombsHit(npc(2, "Akkha"), 30_000);                       // a room gives 20,000 at most
        runs.onMessage("Challenge complete: Akkha. Duration: <col=ef1020>2:10</col>.", 2);
        runs.onTombsDeath();                                            // 20% of 27,250, the first 5,000 included

        CompletionTracker.Completion c = done("Tombs of Amascut: Expert Mode", "2 players");
        c.raidLevel = 350;
        runs.onCompletion(c, client);
        RunDetails.Run run = runs.take("Tombs of Amascut");
        assertEquals(16_800, (int) run.points);
        assertTrue(run.pointsEstimated);
        assertEquals(350, (int) run.raidLevel);

        // Leaving a raid drops what was counted.
        runs.onTombsHit(npc(2, "Akkha"), 400);
        for (int i = 0; i < 10; i++) runs.onTick(client, false);
        runs.onCompletion(done("Tombs of Amascut", "Solo"), client);
        assertNull(runs.take("Tombs of Amascut").points);
    }

    @Test
    public void doomLootKnowsItsDelve() {
        assertNull("nothing finished yet", runs.take(RunDetails.DOOM));
        delves(0, 11);
        runs.onTick(client, false);
        delves(1, 10);
        runs.onTick(client, false);
        assertEquals(2, (int) runs.take(RunDetails.DOOM).delve);
        assertNull(runs.take(RunDetails.DOOM));

        delves(7, 4);
        runs.onTick(client, false);
        delves(8, 1);
        runs.onTick(client, false);
        delves(8, 2);
        runs.onTick(client, false);
        assertEquals(10, (int) runs.take(RunDetails.DOOM).delve);
    }

    @Test
    public void countsThatArriveAtLoginAreNoDelves() {
        runs.reset();
        for (int i = 0; i < 9; i++) delves(i, 0);
        runs.onTick(client, false);
        for (int i = 0; i < 9; i++) delves(i, 7);
        runs.onTick(client, false);
        assertNull(runs.take(RunDetails.DOOM));
    }

    @Test
    public void colosseumLootKnowsItsWave() {
        runs.onMessage("<col=ff0000>Wave: 1</col>", 0);
        runs.onMessage("Wave: 7", 0);
        assertEquals(7, (int) runs.take(RunDetails.COLOSSEUM).wave);
        assertNull(runs.take(RunDetails.COLOSSEUM));
    }

    @Test
    public void aRaidCountedJustAfterItsChestStillFillsItIn() {
        RunDetails.Run run = runs.take("Theatre of Blood");
        assertFalse(run.known());
        runs.onTick(client, false);
        runs.onCompletion(done("Theatre of Blood", "3 players"), client);
        assertEquals("3 players", run.team);

        // Much later it is another raid.
        RunDetails.Run old = runs.take("Theatre of Blood");
        for (int i = 0; i < 20; i++) runs.onTick(client, false);
        runs.onCompletion(done("Theatre of Blood", "Solo"), client);
        assertFalse(old.known());
        assertEquals("Solo", runs.take("Theatre of Blood").team);
    }

    @Test
    public void ordinaryBossesAddNothing() {
        runs.onCompletion(done("Zulrah", null), client);
        assertNull(runs.take("Zulrah"));
    }
}
