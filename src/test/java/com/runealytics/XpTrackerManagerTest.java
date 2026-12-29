package com.runealytics;

import com.runealytics.RunealyticsApiClient.XpBatch;
import com.runealytics.RunealyticsApiClient.XpBatchResult;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import net.runelite.api.Skill;
import okhttp3.Request;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Coverage for the 30-second XP batching window: filtering, per-skill merge,
 * single-schedule-per-window, non-draining peek, and immediate flush. The
 * scheduled executor is mocked so the flush runnable can be triggered on demand.
 */
public class XpTrackerManagerTest {
    private RunealyticsApiClient apiClient;
    private ScheduledExecutorService executor;
    private ScheduledFuture<?> future;
    private XpTrackerManager manager;

    @Before
    @SuppressWarnings("unchecked")
    public void setUp() {
        apiClient = mock(RunealyticsApiClient.class);
        executor = mock(ScheduledExecutorService.class);
        future = mock(ScheduledFuture.class);
        when(executor.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class)))
                .thenAnswer(inv -> future);
        when(apiClient.xpBatch(any(), any())).thenAnswer(inv -> batch());
        manager = new XpTrackerManager(apiClient, executor);
    }

    private static XpBatch batch() {
        return new XpBatch(b -> new Request.Builder().url("http://localhost/").build());
    }

    /** One 30-second window: gains XP, closes the window, returns the batch it sent. */
    private XpBatch window() {
        manager.onXpGained(Skill.ATTACK, 10, 0);
        manager.flushImmediate();
        return lastSent().batch;
    }

    private static final class Sent {
        XpBatch batch;
        Consumer<XpBatchResult> answer;
    }

    /** The latest upload and the callback for its answer. */
    @SuppressWarnings("unchecked")
    private Sent lastSent() {
        ArgumentCaptor<XpBatch> batches = ArgumentCaptor.forClass(XpBatch.class);
        ArgumentCaptor<Consumer<XpBatchResult>> answers = ArgumentCaptor.forClass(Consumer.class);
        verify(apiClient, atLeastOnce()).sendXpBatch(batches.capture(), answers.capture());
        Sent s = new Sent();
        s.batch = batches.getValue();
        s.answer = answers.getValue();
        return s;
    }

    private void sentInTotal(int n) {
        verify(apiClient, times(n)).sendXpBatch(any(), any());
    }

    private Runnable captureScheduledFlush() {
        ArgumentCaptor<Runnable> captor = ArgumentCaptor.forClass(Runnable.class);
        verify(executor).schedule(captor.capture(), eq(30L), eq(TimeUnit.SECONDS));
        return captor.getValue();
    }

    @Test
    public void onXpGained_ignoresNonPositiveAndOverall() {
        manager.onXpGained(Skill.ATTACK, 0, 0);
        manager.onXpGained(Skill.ATTACK, -5, 0);
        manager.onXpGained(Skill.OVERALL, 100, 0);

        assertTrue(manager.peekPendingGains().isEmpty());
        verify(executor, never()).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
    }

    @Test
    public void onXpGained_mergesPerSkillAndSchedulesWindowOnce() {
        manager.onXpGained(Skill.ATTACK, 10, 0);
        manager.onXpGained(Skill.ATTACK, 5, 0);
        manager.onXpGained(Skill.WOODCUTTING, 50, 0);

        Map<String, Integer> pending = manager.peekPendingGains();
        assertEquals(Integer.valueOf(15), pending.get("attack"));
        assertEquals(Integer.valueOf(50), pending.get("woodcutting"));

        // Only the first gain opens a window / schedules a flush.
        verify(executor, times(1)).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
    }

    @Test
    public void peekPendingGains_doesNotDrainBuffer() {
        manager.onXpGained(Skill.FISHING, 42, 0);
        assertEquals(Integer.valueOf(42), manager.peekPendingGains().get("fishing"));
        // A second peek still sees the data.
        assertEquals(Integer.valueOf(42), manager.peekPendingGains().get("fishing"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void scheduledFlush_sendsBatchAndResetsWindow() {
        manager.onXpGained(Skill.ATTACK, 4, 1004);
        manager.onXpGained(Skill.ATTACK, 6, 1010);
        manager.onXpGained(Skill.STRENGTH, 15, 2015);
        manager.onXpGained(Skill.STRENGTH, 5, 0);   // hopped to a world with other stats
        Runnable flush = captureScheduledFlush();

        flush.run();

        ArgumentCaptor<Map<String, Integer>> payload = ArgumentCaptor.forClass(Map.class);
        verify(apiClient).xpBatch(payload.capture(), eq(Map.of("attack", 1010)));
        sentInTotal(1);
        assertEquals(Integer.valueOf(10), payload.getValue().get("attack"));
        assertEquals(Integer.valueOf(20), payload.getValue().get("strength"));

        // Buffer drained after flush.
        assertTrue(manager.peekPendingGains().isEmpty());

        // Window reset: the next gain schedules a fresh window.
        manager.onXpGained(Skill.MAGIC, 5, 0);
        verify(executor, times(2)).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
    }

    @Test
    public void flushImmediate_cancelsPendingTaskAndSends() {
        manager.onXpGained(Skill.ATTACK, 7, 0);
        when(future.isDone()).thenReturn(false);

        manager.flushImmediate();

        verify(future).cancel(false);
        sentInTotal(1);
        assertTrue(manager.peekPendingGains().isEmpty());
    }

    @Test
    public void flushImmediate_emptyBuffer_doesNotCallApi() {
        manager.flushImmediate();
        sentInTotal(0);
    }

    // ── batches without an answer ────────────────────────────────────────────

    @Test
    public void unansweredBatchIsSentAgainOnceTheWebsiteKnowsBatchIds() {
        XpBatch lost = window();
        lastSent().answer.accept(XpBatchResult.NO_ANSWER);
        sentInTotal(1);   // not yet known whether a repeat would count twice

        window();
        lastSent().answer.accept(XpBatchResult.COUNTED_ONCE);
        sentInTotal(3);
        assertSame("the very same batch, with the same id", lost, lastSent().batch);

        lastSent().answer.accept(XpBatchResult.COUNTED_ONCE);
        sentInTotal(3);
    }

    @Test
    public void anOlderWebsiteNeverGetsARepeat() {
        window();
        lastSent().answer.accept(XpBatchResult.NO_ANSWER);
        window();
        lastSent().answer.accept(XpBatchResult.COUNTED);
        window();
        lastSent().answer.accept(XpBatchResult.COUNTED_ONCE);
        sentInTotal(3);
    }

    @Test
    public void retriesOnItsOwnEveryMinuteWithoutNewXp() {
        window();
        lastSent().answer.accept(XpBatchResult.COUNTED_ONCE);
        XpBatch lost = window();
        lastSent().answer.accept(XpBatchResult.NO_ANSWER);

        ArgumentCaptor<Runnable> retry = ArgumentCaptor.forClass(Runnable.class);
        verify(executor).schedule(retry.capture(), eq(60L), eq(TimeUnit.SECONDS));
        retry.getValue().run();
        assertSame(lost, lastSent().batch);

        lastSent().answer.accept(XpBatchResult.NO_ANSWER);
        verify(executor, times(2)).schedule(any(Runnable.class), eq(60L), eq(TimeUnit.SECONDS));
    }

    @Test
    public void refusedBatchIsDroppedAndTheHeldOnesAreBounded() {
        window();
        lastSent().answer.accept(XpBatchResult.COUNTED_ONCE);
        window();
        lastSent().answer.accept(XpBatchResult.REFUSED);
        sentInTotal(2);

        int extra = 5;
        for (int i = 0; i < XpTrackerManager.MAX_HELD + extra; i++) {
            window();
            lastSent().answer.accept(XpBatchResult.NO_ANSWER);
        }
        int before = 2 + XpTrackerManager.MAX_HELD + extra;
        window();
        for (int i = 0; i <= XpTrackerManager.MAX_HELD; i++) lastSent().answer.accept(XpBatchResult.COUNTED_ONCE);
        sentInTotal(before + 1 + XpTrackerManager.MAX_HELD);
    }

    @Test
    public void nothingIsSentForACharacterThatIsNotLinked() {
        when(apiClient.xpBatch(any(), any())).thenReturn(null);
        manager.onXpGained(Skill.ATTACK, 7, 0);
        manager.flushImmediate();
        sentInTotal(0);
    }

    @Test
    public void shutdownCancelsRetryAndStopsLateAnswersFromRescheduling() {
        window();
        lastSent().answer.accept(XpBatchResult.COUNTED_ONCE);

        // First unanswered batch schedules a 60s retry; shutdown cancels it.
        window();
        lastSent().answer.accept(XpBatchResult.NO_ANSWER);
        verify(executor, times(1)).schedule(any(Runnable.class), eq(60L), eq(TimeUnit.SECONDS));

        // A flush sent right before shutdown whose answer arrives after shutdown must not reschedule.
        window();
        Sent shutdownFlush = lastSent();
        manager.shutdown();
        verify(future, atLeastOnce()).cancel(false);

        shutdownFlush.answer.accept(XpBatchResult.NO_ANSWER);
        verify(executor, times(1)).schedule(any(Runnable.class), eq(60L), eq(TimeUnit.SECONDS));

        // Re-enabling re-arms retries cleanly.
        manager.start();
        window();
        lastSent().answer.accept(XpBatchResult.NO_ANSWER);
        verify(executor, times(2)).schedule(any(Runnable.class), eq(60L), eq(TimeUnit.SECONDS));
    }
}
