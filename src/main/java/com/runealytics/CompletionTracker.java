package com.runealytics;

import com.google.gson.annotations.SerializedName;

import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.ToIntFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns the game's own "count" and "duration" messages into finished runs, for any
 * boss, raid or activity: the messages name the source, so nothing is listed here.
 * The two messages arrive in either order. Client thread only.
 */
class CompletionTracker {
    /** One finished run. Field names are the wire names; {@code null}s are not sent. */
    static final class Completion {
        @SerializedName("event_id") final String eventId = UUID.randomUUID().toString();
        /** As the game writes it, mode included ("Theatre of Blood: Hard Mode"). */
        @SerializedName("source") String source;
        /** Epoch milliseconds. */
        @SerializedName("completed_at") final long completedAt = System.currentTimeMillis();
        /** The game's own count, not ours. */
        @SerializedName("count") Integer count;
        /** This run's time, never the personal best. */
        @SerializedName("duration_ms") Long durationMs;
        /** Raids that also announce a time including the breaks between rooms. */
        @SerializedName("total_ms") Long totalMs;
        /** The game gave hundredths (its "precise timing" setting). */
        @SerializedName("precise") Boolean precise;
        @SerializedName("personal_best_ms") Long personalBestMs;
        @SerializedName("new_best") Boolean newBest;
        /** "Solo", "3 players", "11-15 players": as announced, or counted by the raid. */
        @SerializedName("team") String team;
        @SerializedName("raid_level") Integer raidLevel;
        /** The kill tracker's name and number for it; absent for activities that aren't kills. */
        @SerializedName("boss") String boss;
        @SerializedName("kill_count") Integer killCount;
        @SerializedName("game_mode") String gameMode;
        @SerializedName("world") Integer world;
    }

    private static final Pattern MARKUP = Pattern.compile("<br>|<[^>]*>|@[a-z_0-9]+@");
    /** A time only counts with the game's verdict on it, which room and wave times don't have. */
    private static final Pattern TIME = Pattern.compile("(?i)(total )?(?:duration|(completion time)|(overall time)|subdued in):? "
            + "([\\d:]+(?:\\.\\d+)?)\\.? *(?:\\(new personal best\\)|personal best: ([\\d:]+(?:\\.\\d+)?))");
    private static final Pattern TEAM = Pattern.compile("Team size: (\\d+(?:\\+|-\\d+)? players?|Solo)");
    /** How long a time waits for its count, when the message doesn't / does say what was finished. */
    static final int WAIT_TICKS = 10;
    static final int WAIT_NAMED_TICKS = 500;

    private final Consumer<Completion> sink;
    /** The run whose count was announced this tick; a time in the same tick is its time. */
    private Completion counted;
    /** A run whose time was announced and whose count has not been yet. */
    private Completion timed;
    private int countedTick;
    private int timedTick;
    private int timedUntil;

    CompletionTracker(Consumer<Completion> sink) {
        this.sink = sink;
    }

    /** @param raidParty members of the raid party for a source that doesn't announce them, 0 if unknown */
    void onMessage(String raw, int tick, ToIntFunction<String> raidParty) {
        String text = MARKUP.matcher(raw.replace("<br>", "\n")).replaceAll("");
        KillCountResolver.Count kc = KillCountResolver.parse(text);
        if (kc != null) {
            onTick(tick);
            Completion c = timed != null && (timed.source == null || sameSource(timed.source, kc.name)) ? timed : new Completion();
            if (c == timed) timed = null;
            if (counted != null) emit(counted);
            c.source = kc.name;
            c.count = kc.count;
            int party = c.team == null ? raidParty.applyAsInt(kc.name) : 0;
            if (party > 0) c.team = party == 1 ? "Solo" : party + " players";
            counted = c;
            countedTick = tick;
            return;
        }

        Matcher m = TIME.matcher(text);
        while (m.find()) onTime(text, m, tick);
    }

    private void onTime(String text, Matcher m, int tick) {
        String source = null;
        if (m.group(2) != null) {
            String line = text.substring(text.lastIndexOf('\n', m.start()) + 1, m.start());
            source = line.replaceAll("(?i)(:| challenge)? *$", "").trim();
        } else if (m.group(3) != null) {
            source = "Hallowed Sepulchre";   // its floors are timed too; only the overall time has no name
        }
        if (source != null && source.isEmpty()) source = null;

        Completion c;
        if (counted != null && countedTick == tick && (source == null || sameSource(source, counted.source))) {
            c = counted;
        } else {
            boolean sameTimed = timed != null && (source != null && timed.source != null
                    ? sameSource(source, timed.source)
                    : timedTick == tick && (m.group(1) != null ? timed.totalMs == null : timed.durationMs == null));
            if (timed != null && !sameTimed) {
                expireTimed();
            }
            if (timed == null) {
                timed = new Completion();
                timedTick = tick;
            }
            c = timed;
            if (c.source == null) c.source = source;
            timedUntil = tick + (c.source != null || text.contains("raid is complete") ? WAIT_NAMED_TICKS : WAIT_TICKS);
        }

        Matcher team = TEAM.matcher(text);
        if (team.find()) c.team = team.group(1);
        long ms = millis(m.group(4));
        if (m.group(1) != null) {
            c.totalMs = ms;
            if (c.durationMs != null) return;
        } else {
            c.durationMs = ms;
        }
        c.precise = m.group(4).indexOf('.') >= 0;
        c.newBest = m.group(5) == null;
        c.personalBestMs = m.group(5) == null ? ms : millis(m.group(5));
    }

    /** Runs are passed on one tick after their count, once every message about them is in. */
    void onTick(int tick) {
        if (counted != null && tick > countedTick) {
            emit(counted);
            counted = null;
        }
        if (timed != null && tick > timedUntil) expireTimed();
    }

    /** Passes on what is waiting (logout). */
    void flush() {
        onTick(Integer.MAX_VALUE);
    }

    /** Its count never came: keep the time if the game said what it was for, never guess. */
    private void expireTimed() {
        if (timed.source != null) emit(timed);
        timed = null;
    }

    private void emit(Completion c) {
        if (c.durationMs == null) {
            c.durationMs = c.totalMs;   // some raids announce only the total
            c.totalMs = null;
        }
        sink.accept(c);
    }

    private static boolean sameSource(String a, String b) {
        String x = a.toLowerCase().replaceFirst("^the ", "");
        String y = b.toLowerCase().replaceFirst("^the ", "");
        return x.startsWith(y) || y.startsWith(x);
    }

    /** "1:23:45.60", "23:45.60" or "45.60" in whole milliseconds. */
    static long millis(String time) {
        String[] parts = time.split("\\.");
        long seconds = 0;
        for (String p : parts[0].split(":")) seconds = seconds * 60 + Long.parseLong(p);
        return seconds * 1000 + (parts.length > 1 ? Long.parseLong((parts[1] + "00").substring(0, 3)) : 0);
    }
}
