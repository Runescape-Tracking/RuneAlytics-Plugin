package com.runealytics;

import com.runealytics.RunealyticsApiClient.XpBatch;
import com.runealytics.RunealyticsApiClient.XpBatchResult;
import net.runelite.api.Skill;

import javax.inject.Inject;
import javax.inject.Singleton;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Batches XP gains and sends them to the RuneAlytics server every 30 seconds.
 *
 * <h2>Batch window behaviour</h2>
 * <ol>
 *   <li>First call to {@link #onXpGained} opens a 30-second window and schedules
 *       {@link #flushBatch()} via the executor.</li>
 *   <li>All subsequent gains within that window are accumulated in {@link #xpBuffer}
 *       using a simple merge (skill → total gained).</li>
 *   <li>At T+30 s {@link #flushBatch()} drains the buffer atomically and calls
 *       {@link RunealyticsApiClient#sendXpBatch}.</li>
 *   <li>The window flag is reset so the <em>next</em> XP gain opens a fresh window.</li>
 * </ol>
 *
 * <h2>When the website doesn't answer</h2>
 * The batch is held and sent again with the same id, so it counts once even if
 * the first try did arrive. That needs a website that knows batch ids: until one
 * has confirmed that, held batches wait, and an older website never gets repeats.
 *
 * <h2>Thread-safety</h2>
 * {@code ConcurrentHashMap.merge} is atomic per-key, so {@link #xpBuffer} is safe
 * for concurrent writes from {@link #onXpGained} (client thread) and reads from
 * {@link #flushBatch()} (executor thread).  {@link #windowOpen} is an
 * {@link AtomicBoolean} so the compare-and-set that opens a new window is race-free.
 *
 * @see RuneAlyticsPlugin#onStatChanged  (calls {@link #onXpGained})
 * @see RuneAlyticsPlugin#shutDown       (calls {@link #flushImmediate})
 */
@Singleton
public class XpTrackerManager {
    /** Length of one accumulation window in seconds */
    private static final int BATCH_WINDOW_SECONDS = 30;

    // ── Dependencies ──────────────────────────────────────────────────────────

    private final RunealyticsApiClient apiClient;
    /** Shared executor injected by RuneLite — never create a new one here */
    private final ScheduledExecutorService executor;

    // ── Buffer ────────────────────────────────────────────────────────────────

    /**
     * Accumulates XP gained per skill within the current 30-second window.
     *
     * <p>Key:   {@link Skill} enum constant (never OVERALL).</p>
     * <p>Value: total XP gained for that skill during the current window.</p>
     *
     * <p>Using {@link ConcurrentHashMap} so both the client thread (writing via
     * {@link #onXpGained}) and the executor thread (reading in {@link #flushBatch})
     * can access it without an explicit lock.</p>
     */
    private final ConcurrentHashMap<Skill, Integer> xpBuffer = new ConcurrentHashMap<>();
    /** The XP the game shows for the skills in {@link #xpBuffer}, where it is the character's own. */
    private final ConcurrentHashMap<Skill, Integer> totals = new ConcurrentHashMap<>();

    /**
     * {@code true} while a 30-second flush is already scheduled.
     * {@link AtomicBoolean#compareAndSet} guarantees only one window is ever open.
     */
    private final AtomicBoolean windowOpen = new AtomicBoolean(false);

    /**
     * Handle to the pending flush task.
     * Kept so {@link #flushImmediate()} can cancel it on shutdown.
     */
    private volatile ScheduledFuture<?> flushTask;

    // ── Unanswered batches ────────────────────────────────────────────────────

    /** An hour of non-stop training; the oldest go first past this. */
    static final int MAX_HELD = 120;
    private static final long MAX_HELD_MS = TimeUnit.DAYS.toMillis(1);
    private static final int RETRY_SECONDS = 60;

    /** Batches without an answer, oldest first. Also guards the fields below. */
    private final Deque<XpBatch> held = new ArrayDeque<>();
    /** The website has shown that it recognises a repeated batch. */
    private boolean repeatsAreSafe;
    private boolean retryScheduled;
    private ScheduledFuture<?> retryTask;
    private boolean stopped;

    // ── Constructor ───────────────────────────────────────────────────────────

    @Inject
    public XpTrackerManager(RunealyticsApiClient apiClient, ScheduledExecutorService executor) {
        this.apiClient = apiClient;
        this.executor  = executor;
    }

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Record a single XP gain event.
     *
     * <p>Call this from {@code RuneAlyticsPlugin.onStatChanged} every time the
     * local player gains XP in a skill.  This method is safe to call from the
     * RuneLite client thread.</p>
     *
     * <p>If no batch window is currently open this will open one and schedule
     * {@link #flushBatch()} to run in {@value #BATCH_WINDOW_SECONDS} seconds.
     * Subsequent calls within the same window just accumulate into the buffer.</p>
     *
     * @param skill     the skill that gained XP (must not be {@link Skill#OVERALL})
     * @param xpGained  the raw XP amount gained this tick (must be &gt; 0)
     * @param totalXp   the skill's XP after it, or 0 when it isn't the character's own (Leagues and such)
     */
    public void onXpGained(Skill skill, int xpGained, int totalXp) {
        if (xpGained <= 0 || skill == Skill.OVERALL) return;

        // Before the gain: a window that closes in between then sends a total that is ahead,
        // which the website evens out with the next batch.
        if (totalXp > 0) totals.put(skill, totalXp);
        else totals.remove(skill);

        // Thread-safe accumulation: atomically adds xpGained to the existing value
        // (or sets it if this is the first gain for this skill in the window).
        xpBuffer.merge(skill, xpGained, Integer::sum);

        // Open a new window on the first gain — compareAndSet is atomic,
        // so only one caller ever transitions false → true and schedules the task.
        if (windowOpen.compareAndSet(false, true)) {
            flushTask = executor.schedule(this::flushBatch, BATCH_WINDOW_SECONDS, TimeUnit.SECONDS);
        }
    }

    /**
     * Non-destructive snapshot of XP accumulated in the <em>current</em>
     * 30-second window, for embedding in the live-map heartbeat as a preview.
     *
     * <p>Unlike {@link #flushBatch()}, this does NOT drain {@link #xpBuffer} or
     * touch {@link #windowOpen} — the authoritative 30-second flush to
     * {@code /xp/batch} is
     * completely unaffected by this method existing or being called. The
     * heartbeat is a read-only passenger on this data, not a second writer.</p>
     *
     * @return skill-name (lowercase) → XP gained so far in the open window;
     *         empty map if no window is currently open
     */
    public Map<String, Integer> peekPendingGains() {
        Map<String, Integer> snapshot = new HashMap<>();
        for (Map.Entry<Skill, Integer> e : xpBuffer.entrySet()) {
            if (e.getValue() != null && e.getValue() > 0)
                snapshot.put(e.getKey().getName().toLowerCase(), e.getValue());
        }
        return snapshot;
    }

    /**
     * Flush any pending XP immediately (e.g. on plugin shutdown or logout).
     *
     * <p>Cancels the scheduled flush task (if any) and calls {@link #flushBatch()}
     * synchronously on the <em>calling</em> thread.  Safe to call from any thread.</p>
     */
    public void flushImmediate() {
        // Cancel the 30-second task so it does not double-send
        ScheduledFuture<?> task = flushTask;
        if (task != null && !task.isDone()) {
            task.cancel(false);
            flushTask = null;
        }

        if (!xpBuffer.isEmpty()) {
            flushBatch();
        }
    }

    /** Re-arms retry scheduling when the plugin is enabled again. */
    public void start() {
        synchronized (held) {
            stopped = false;
        }
    }

    /**
     * Stops background retry scheduling and discards held batches on plugin
     * shutdown so nothing fires on RuneLite's shared executor after disable.
     */
    public void shutdown() {
        ScheduledFuture<?> task = flushTask;
        if (task != null && !task.isDone()) {
            task.cancel(false);
            flushTask = null;
        }
        windowOpen.set(false);
        synchronized (held) {
            stopped = true;
            if (retryTask != null) {
                retryTask.cancel(false);
                retryTask = null;
            }
            retryScheduled = false;
            held.clear();
        }
    }

    // ── Internal ──────────────────────────────────────────────────────────────

    /**
     * Drains {@link #xpBuffer}, resets {@link #windowOpen}, and dispatches a
     * single POST to {@code /api/xp/batch}.
     *
     * <p>Runs on the {@link ScheduledExecutorService} thread — never on the
     * RuneLite client thread — so blocking I/O here is safe.</p>
     */
    private void flushBatch() {
        // Reset the window flag BEFORE draining the buffer so that any XP events
        // that arrive while we are building `toSend` open a new window rather than
        // being silently dropped.
        windowOpen.set(false);

        if (xpBuffer.isEmpty()) {
            return;
        }

        // Drain: remove each skill from the live map so concurrent writes during
        // drain go into a fresh bucket (they will trigger a new window via
        // compareAndSet above because windowOpen is already false).
        // Convert Skill enum keys to lowercase name strings so RunealyticsApiClient
        // has no dependency on the RuneLite API Skill type.
        Map<String, Integer> toSend = new HashMap<>();
        Map<String, Integer> totalXp = new HashMap<>();
        for (Skill skill : Skill.values()) {
            Integer gained = xpBuffer.remove(skill);
            if (gained == null || gained <= 0) continue;
            String name = skill.getName().toLowerCase();
            toSend.put(name, gained);
            Integer total = totals.get(skill);
            if (total != null) totalXp.put(name, total);
        }

        if (toSend.isEmpty()) return;

        send(apiClient.xpBatch(toSend, totalXp));
    }

    private void send(XpBatch batch) {
        if (batch != null) apiClient.sendXpBatch(batch, result -> onAnswer(batch, result));
    }

    private void onAnswer(XpBatch batch, XpBatchResult result) {
        XpBatch next = null;
        synchronized (held) {
            if (stopped) return;
            if (result == XpBatchResult.COUNTED_ONCE) repeatsAreSafe = true;
            if (result == XpBatchResult.COUNTED) {
                repeatsAreSafe = false;
                held.clear();
            }
            if (result == XpBatchResult.NO_ANSWER) {
                held.addLast(batch);
                if (held.size() > MAX_HELD) held.pollFirst();
                if (repeatsAreSafe && !retryScheduled) {
                    retryScheduled = true;
                    retryTask = executor.schedule(this::retry, RETRY_SECONDS, TimeUnit.SECONDS);
                }
            } else {
                next = nextHeld();
            }
        }
        send(next);
    }

    private void retry() {
        XpBatch next;
        synchronized (held) {
            retryScheduled = false;
            retryTask = null;
            if (stopped) return;
            next = nextHeld();
        }
        send(next);
    }

    /** Takes the oldest batch that may be sent again, or {@code null}. Caller holds {@link #held}. */
    private XpBatch nextHeld() {
        if (!repeatsAreSafe) return null;
        held.removeIf(b -> System.currentTimeMillis() - b.madeAt > MAX_HELD_MS);
        return held.pollFirst();
    }
}
