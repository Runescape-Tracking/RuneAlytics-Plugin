package com.runealytics;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** The messages are the ones RuneLite's own Chat Commands tests use. */
public class CompletionTrackerTest {
    private final List<CompletionTracker.Completion> done = new ArrayList<>();
    private final CompletionTracker tracker = new CompletionTracker(done::add);
    private int tick = 1;

    private void say(String... messages) {
        for (String m : messages) tracker.onMessage(m, tick, source -> source.contains("Amascut") ? 3 : 0);
        tracker.onTick(++tick);
    }

    private CompletionTracker.Completion only() {
        assertEquals(1, done.size());
        return done.get(0);
    }

    @Test
    public void thisRunsTimeIsKeptApartFromThePersonalBest() {
        say("Your <col=ff0000>Kree'arra</col> kill count is: <col=ff0000>1,004</col>.",
                "Fight duration: <col=ff0000>2:06.40</col>. Personal best: 1:19.20.");
        assertEquals("Kree'arra", only().source);
        assertEquals(1004, (int) only().count);
        assertEquals(126_400L, (long) only().durationMs);
        assertEquals(79_200L, (long) only().personalBestMs);
        assertTrue(only().precise);
        assertFalse(only().newBest);
    }

    @Test
    public void theTimeMayComeBeforeTheCount() {
        say("Fight duration: <col=ff0000>1:36</col> (new personal best)");
        assertTrue("nothing says yet what this was", done.isEmpty());
        say("Your Grotesque Guardians kill count is: <col=ff0000>179</col>.");
        assertEquals(96_000L, (long) only().durationMs);
        assertEquals(96_000L, (long) only().personalBestMs);
        assertTrue(only().newBest);
        assertFalse(only().precise);
    }

    @Test
    public void raidsKeepTheirModeTeamAndBothTimes() {
        say("Challenge complete: The Wardens. Duration: <col=ef1020>9:40</col><br>Tombs of Amascut: Expert Mode challenge completion time: <col=ef1020>19:40</col>. Personal best: 8:31",
                "Tombs of Amascut total completion time: <col=ef1020>24:01</col> (new personal best)");
        say("Your completed Tombs of Amascut: Expert Mode count is: <col=ff0000>1</col>.");
        assertEquals("Tombs of Amascut: Expert Mode", only().source);
        assertEquals(1_180_000L, (long) only().durationMs);
        assertEquals(1_441_000L, (long) only().totalMs);
        assertEquals("3 players", only().team);
        assertFalse(only().newBest);
    }

    @Test
    public void theatreOfBloodWaitsForItsCount() {
        say("Wave 'The Final Challenge' (Normal Mode) complete!<br>Duration: <col=ff0000>2:42.0</col><br>"
                + "Theatre of Blood completion time: <col=ff0000>17:00.20</col> (new personal best)");
        say("Theatre of Blood total completion time: <col=ff0000>24:40.20</col>. Personal best: 20:45.00");
        tick += 100;
        say("Your completed Theatre of Blood count is: <col=ff0000>73</col>.");
        assertEquals(1_020_200L, (long) only().durationMs);
        assertEquals(1_480_200L, (long) only().totalMs);
        assertTrue(only().newBest);
    }

    @Test
    public void announcedTeamSizesAreKeptAsWritten() {
        say("<col=ef20ff>Congratulations - your raid is complete!</col><br>Team size: <col=ff0000>11-15 players</col> "
                + "Duration:</col> <col=ff0000>23:25.40</col> Personal best: </col><col=ff0000>20:19.20</col>");
        say("Your completed Chambers of Xeric Challenge Mode count is: <col=ff0000>52</col>.");
        assertEquals("Chambers of Xeric Challenge Mode", only().source);
        assertEquals("11-15 players", only().team);
        assertEquals(1_405_400L, (long) only().durationMs);
    }

    @Test
    public void onlyATotalIsStillATime() {
        say("Challenge complete: Ocellus. Duration: <col=ef1020>2:54.60</col>. Total: <col=ef1020>2:54.60</col>. Personal best: 2:25.80",
                "The Fractured Archive: Total completion time: <col=ef1020>2:54.60</col>. Personal best: 0:00.60",
                "Your completed Fractured Archive count is: <col=ff0000>3</col>.");
        assertEquals("Fractured Archive", only().source);
        assertEquals(174_600L, (long) only().durationMs);
        assertNull(only().totalMs);
    }

    @Test
    public void otherWordings() {
        say("Your TzKal-Zuk kill count is: <col=ff0000>3</col>.", "Duration: <col=ff0000>172:18</col>. Personal best: 134:52");
        say("Subdued in <col=ef1020>6:35</col> (new personal best).", "Your Tempoross kill count is: <col=ff0000>60</col>.");
        say("Your completion count for TzHaar-Ket-Rak's First Challenge is: <col=ff0000>1</col>.", "Challenge duration: <col=ff0000>1:46</col> (new personal best)");
        say("Your Prifddinas Agility Course lap count is: @mes_hl_red@2</col>.", "Lap duration: @mes_hl_red@1:01.20</col> (new personal best).");
        assertEquals(10_338_000L, (long) done.get(0).durationMs);
        assertEquals("Tempoross", done.get(1).source);
        assertEquals("TzHaar-Ket-Rak's First Challenge", done.get(2).source);
        assertEquals("Prifddinas Agility Course", done.get(3).source);
        assertEquals(61_200L, (long) done.get(3).durationMs);
    }

    @Test
    public void aTimeIsNeverGivenToAnotherKill() {
        say("Fight duration: <col=ff0000>1:36</col> (new personal best)");
        tick += CompletionTracker.WAIT_TICKS + 1;
        say("Your Zulrah kill count is: <col=ff0000>9</col>.");
        assertNull("an old time with no name is dropped, not guessed", only().durationMs);

        say("Theatre of Blood completion time: <col=ff0000>17:00</col> (new personal best)");
        say("Your Zulrah kill count is: <col=ff0000>10</col>.");
        assertNull(done.get(1).durationMs);
    }

    @Test
    public void killsWithoutATimeAndUnrelatedMessages() {
        say("Your Yama kill count is: <col=ff0000>508</col>.");
        assertNull(only().durationMs);
        say("Challenge complete: Path of Het. Duration: <col=ef1020>2:10</col>. Total: <col=ef1020>4:10</col>.", "Your reward is: a cake.");
        assertEquals(1, done.size());
    }

    @Test
    public void unnamedDurationAndNamedTotalOnSameTickMergeIntoOneRun() {
        say("Challenge duration: 18:00.00 (new personal best)",
                "Tombs of Amascut total completion time: 22:00.00. Personal best: 21:00.00");
        say("Your completed Tombs of Amascut count is: 5.");
        assertEquals(1, done.size());
        assertEquals("Tombs of Amascut", only().source);
        assertEquals(5, (int) only().count);
        assertEquals(1_080_000L, (long) only().durationMs);
        assertEquals(1_320_000L, (long) only().totalMs);
        assertTrue(only().newBest);
    }
}
