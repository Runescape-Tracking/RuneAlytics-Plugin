package com.runealytics;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;

import javax.inject.Singleton;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

@Singleton
@Getter
@Setter
public class RuneAlyticsState {
    // These flags/tokens are written on the client thread and read from the
    // background executor and OkHttp callback threads, so they are volatile to
    // guarantee cross-thread visibility.
    private volatile boolean loggedIn;
    private volatile boolean verified;
    private volatile String verifiedUsername;
    private volatile String verificationCode;
    /** The character playing now, or last played: trimmed and lowercase. Set whether or not it is linked. */
    private volatile String playerName;
    private int prestige;

    // Additional state for loot tracking
    private volatile boolean syncInProgress;
    private volatile long lastSyncTime;

    /**
     * Session generation number — incremented on each login.
     * Used by async tasks to detect if they belong to a stale account/session.
     * A task that captured sessionGeneration=5 should discard its result if
     * the current sessionGeneration is 6 (account switched).
     */
    private volatile long sessionGeneration = 0;

    /**
     * Server feature flag ({@code "xp_session"}): when {@code true}, the plugin
     * POSTs full XP-session snapshots to {@code /api/plugin/xp/session}. Refreshed
     * from every {@code /plugin/features} fetch. Defaults {@code false} so nothing
     * is sent until the server explicitly enables it.
     */
    private volatile boolean xpSessionSyncEnabled;

    /**
     * Server feature flag ({@code "achievements"}): when {@code true}, quest, diary
     * and combat-achievement progress is uploaded. Defaults {@code false}.
     */
    private volatile boolean achievementSyncEnabled;

    /** Server feature flag ({@code "screenshots"}): the website takes automatic screenshots. */
    private volatile boolean screenshotsEnabled;

    /**
     * Current game mode resolved at the time of the last loot/XP event.
     * Possible values: "regular", "ironman", "leagues", "deadman",
     * "fresh_start", "grid_master".
     */
    private volatile String currentGameMode = "regular";

    /**
     * Current OSRS account subtype for server-side filtering.
     * Possible values: "normal", "ironman", "hardcore_ironman",
     * "ultimate_ironman", "group_ironman", "hardcore_group_ironman",
     * "unranked_group_ironman".
     */
    private volatile String currentAccountSubtype = "normal";

    /**
     * Most recent local-player location, captured on the client thread at each
     * XP gain. Read off-thread by the API client when the 30s XP batch flushes,
     * so it is {@code volatile}. May be {@code null} (e.g. not logged in) in
     * which case the {@code location} field is simply omitted from the payload.
     */
    private volatile PlayerLocationSnapshot currentLocation;

    /**
     * Players the website says the local player is allowed to see on the live
     * map, refreshed from each {@code /plugin/heartbeat} response. Written on the
     * OkHttp callback thread and read on the client thread by
     * {@link LiveMapMinimapOverlay}, hence {@code volatile} + an immutable list.
     */
    private volatile List<MapPlayer> visibleMapPlayers = Collections.emptyList();

    /** Shows the player why the website refused an upload. */
    private volatile Consumer<String> refusalListener;
    @Getter(AccessLevel.NONE) @Setter(AccessLevel.NONE)
    private long refusalShownFor = -1;

    /** Reports an upload answered with 401 or 403, once per login. */
    void uploadRefused(int code, String body) {
        Consumer<String> listener = refusalListener;
        if ((code != 401 && code != 403) || listener == null) return;
        String reason = RuneAlyticsJson.extractMessage(body);
        // Without a message it isn't the website's own answer (e.g. a firewall page).
        if (reason == null || reason.isEmpty()) return;
        synchronized (this) {
            if (!loggedIn || refusalShownFor == sessionGeneration) return;
            refusalShownFor = sessionGeneration;
        }
        listener.accept(reason);
    }

    /**
     * Stores an unmodifiable snapshot so the client-thread overlay can iterate
     * {@link #visibleMapPlayers} without risk of the writing thread mutating the
     * backing list mid-render. Defined explicitly so Lombok's {@code @Setter}
     * does not generate a plain assignment.
     */
    public void setVisibleMapPlayers(List<MapPlayer> players) {
        this.visibleMapPlayers = (players == null || players.isEmpty())
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(players));
    }

    /**
     * Marks {@code rsn} as linked with {@code token}.
     *
     * @return {@code false}, changing nothing, when another character has logged in meanwhile
     *         or the plugin has been reset
     */
    public synchronized boolean link(String rsn, String token) {
        if (playerName == null || !playerName.equals(rsn)) return false;
        verifiedUsername = rsn;
        verificationCode = token;
        verified = true;
        return true;
    }

    /** Forgets the linked character, so nothing more is sent for it. */
    public synchronized void unlink() {
        verified = false;
        verifiedUsername = null;
        verificationCode = null;
    }

    /** Notes who is playing; a link of another character ends at once. */
    public synchronized void playing(String rsn) {
        playerName = rsn;
        if (verifiedUsername != null && !verifiedUsername.equals(rsn)) {
            unlink();
            // What the website allows is per character: ask again for this one.
            xpSessionSyncEnabled = false;
            achievementSyncEnabled = false;
            screenshotsEnabled = false;
        }
    }

    public synchronized void reset() {
        loggedIn = false;
        verified = false;
        verifiedUsername = null;
        verificationCode = null;
        playerName = null;
        syncInProgress = false;
        lastSyncTime = 0;
        xpSessionSyncEnabled = false;
        achievementSyncEnabled = false;
        screenshotsEnabled = false;
        currentGameMode = "regular";
        currentAccountSubtype = "normal";
        currentLocation = null;
        visibleMapPlayers = Collections.emptyList();
        sessionGeneration++;
    }

    /**
     * Get the current session generation number.
     * Async tasks use this to validate that their results belong to the current session.
     */
    public long getSessionGeneration() {
        return sessionGeneration;
    }

    /**
     * Starts a new session generation. Called on logout so async work captured for
     * the previous login (same name or not) is recognised as stale.
     */
    public void nextSessionGeneration() {
        sessionGeneration++;
    }

    public boolean canSync() {
        return loggedIn && verified && !syncInProgress;
    }

    /**
     * Atomically claims the sync slot: returns {@code true} (and marks a sync in
     * progress) only if a sync is allowed and not already running. Callers that
     * succeed MUST call {@link #endSync()} in a {@code finally}. This closes the
     * check-then-act race where two callers both passed {@link #canSync()} and
     * then both started a sync, producing duplicate uploads.
     */
    public synchronized boolean tryStartSync() {
        if (!loggedIn || !verified || syncInProgress) return false;
        syncInProgress = true;
        lastSyncTime = System.currentTimeMillis();
        return true;
    }

    public synchronized void endSync() {
        syncInProgress = false;
    }
}
