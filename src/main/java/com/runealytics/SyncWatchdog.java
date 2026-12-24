package com.runealytics;

/**
 * Timeout/watchdog mechanism for long-running sync operations.
 *
 * <p>Tracks the start time of a sync operation and provides methods to check
 * whether the operation has exceeded a timeout threshold. This helps detect
 * stalled or hung sync operations and allows graceful recovery.</p>
 *
 * <p>The watchdog does NOT automatically interrupt or cancel operations — it
 * only detects and reports timeout conditions. Callers must check
 * {@link #hasTimedOut()} periodically during long operations and take
 * appropriate action.</p>
 */
public class SyncWatchdog
{
    /** Maximum time a sync operation is allowed to run (milliseconds). */
    private static final long SYNC_TIMEOUT_MS = 30_000; // 30 seconds

    private final long startTimeMs;

    public SyncWatchdog()
    {
        this.startTimeMs = System.currentTimeMillis();
    }

    /**
     * @return {@code true} if the watchdog has detected a timeout
     */
    public boolean hasTimedOut()
    {
        long elapsedMs = System.currentTimeMillis() - startTimeMs;
        return elapsedMs > SYNC_TIMEOUT_MS;
    }

    /**
     * @return elapsed time since sync start (milliseconds)
     */
    public long getElapsedMs()
    {
        return System.currentTimeMillis() - startTimeMs;
    }
}
