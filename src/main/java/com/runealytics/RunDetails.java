package com.runealytics;

import com.google.gson.annotations.SerializedName;
import net.runelite.api.Client;
import net.runelite.api.NPC;
import net.runelite.api.gameval.NpcID;
import net.runelite.api.gameval.VarPlayerID;
import net.runelite.api.gameval.VarbitID;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * How a raid or run went (points, team, delve, wave), kept until its loot is recorded:
 * the chance of a unique depends on it. Client thread only.
 */
class RunDetails {
    /** Sent as {@code run} with the loot. Field names are the wire names; {@code null}s are not sent. */
    static final class Run {
        /** As the game writes it, mode included ("Theatre of Blood: Hard Mode"). */
        @SerializedName("source") String source;
        @SerializedName("team") String team;
        @SerializedName("raid_level") Integer raidLevel;
        /** The player's own points. */
        @SerializedName("points") Integer points;
        /** The game doesn't show these points; they were worked out from the damage done. */
        @SerializedName("points_estimated") Boolean pointsEstimated;
        @SerializedName("party_points") Integer partyPoints;
        /** Deepest delve finished before the loot was claimed. */
        @SerializedName("delve") Integer delve;
        /** Last wave started before the loot was claimed. */
        @SerializedName("wave") Integer wave;

        boolean known() {
            return source != null || delve != null || wave != null;
        }
    }

    static final String DOOM = "Doom of Mokhaiotl";
    static final String COLOSSEUM = "Fortis Colosseum";
    static final String CHAMBERS = "Chambers of Xeric";
    static final String TOMBS = "Tombs of Amascut";
    static final String THEATRE = "Theatre of Blood";

    /** A raid counted this soon after its chest was opened is the one the loot is from. */
    private static final int LATE_TICKS = 10;
    /** Rooms are changed in between; only this long outside is out of the raid. */
    private static final int LEFT_TICKS = 10;

    private static final Pattern WAVE = Pattern.compile("^Wave: (\\d+)");
    /** Finished levels 1 to 8, then every level below that. */
    private static final int[] DELVES = {
            VarPlayerID.DOM_LEVEL_1_COMPLETIONS, VarPlayerID.DOM_LEVEL_2_COMPLETIONS, VarPlayerID.DOM_LEVEL_3_COMPLETIONS,
            VarPlayerID.DOM_LEVEL_4_COMPLETIONS, VarPlayerID.DOM_LEVEL_5_COMPLETIONS, VarPlayerID.DOM_LEVEL_6_COMPLETIONS,
            VarPlayerID.DOM_LEVEL_7_COMPLETIONS, VarPlayerID.DOM_LEVEL_8_COMPLETIONS, VarPlayerID.DOM_LEVEL_8_PLUS_COMPLETIONS};

    private static final int START_POINTS = 5_000;
    private static final int ROOM_CAP = 20_000;
    private static final int TOTAL_CAP = 64_000;

    private final Map<String, Run> finished = new HashMap<>();
    /** Loot recorded before its raid was counted, and since when it waits. */
    private final Map<String, Run> waiting = new HashMap<>();
    private final Map<String, Integer> waitingSince = new HashMap<>();
    private int tick;
    private int outside;
    private final int[] delveCounts = new int[DELVES.length];
    private boolean delvesKnown;
    private int delve;
    private int wave;
    /** Tombs of Amascut: points of the rooms done, and of the room going on. */
    private double tombs = START_POINTS;
    private double room;

    void onTick(Client client, boolean inTombs) {
        tick++;
        for (int i = 0; i < DELVES.length; i++) {
            int now = client.getVarpValue(DELVES[i]);
            // Only a level that was just finished: at login the counts arrive all at once.
            if (delvesKnown && now == delveCounts[i] + 1) delve = i < 8 ? i + 1 : Math.max(8, delve) + 1;
            delveCounts[i] = now;
        }
        delvesKnown = true;
        outside = inTombs ? 0 : outside + 1;
        if (outside >= LEFT_TICKS) resetTombs();
    }

    void onMessage(String text, int party) {
        Matcher m = WAVE.matcher(text.replaceAll("<[^>]*>", ""));
        if (m.find()) wave = Integer.parseInt(m.group(1));
        if (party > 0 && text.contains("Challenge complete: ")) endRoom(party);
    }

    /** The player's own hit in the Tombs: a point per damage, weighted as the OSRS Wiki lists it. */
    void onTombsHit(NPC npc, int damage) {
        room += damage * weight(npc.getId(), npc.getName());
    }

    void onTombsDeath() {
        tombs = Math.max(0, tombs - Math.max(1_000, tombs * 0.2));
    }

    /** A raid is done: remember it for the chest. */
    void onCompletion(CompletionTracker.Completion c, Client client) {
        String name = BossNames.normalize(c.source);
        boolean late = waiting.containsKey(name) && tick - waitingSince.get(name) <= LATE_TICKS;
        Run run = late ? waiting.get(name) : new Run();
        waiting.remove(name);
        run.source = c.source;
        run.team = c.team;
        run.raidLevel = c.raidLevel;
        if (name.equals(CHAMBERS)) {
            run.points = positive(client.getVarpValue(VarPlayerID.RAIDS_PLAYERSCORE));
            run.partyPoints = positive(client.getVarbitValue(VarbitID.RAIDS_CLIENT_PARTYSCORE));
        } else if (name.equals(TOMBS)) {
            endRoom(0);
            run.points = positive((int) Math.round(tombs) - START_POINTS);
            run.pointsEstimated = run.points == null ? null : true;
            resetTombs();
        } else if (c.team == null) {
            return;   // an ordinary boss: nothing to add
        }
        if (!late) finished.put(name, run);
    }

    /** What is known about the run this loot is from, once; filled in later if its raid is still to be counted. */
    Run take(String name) {
        Run run = finished.remove(name);
        if (name.equals(DOOM) && delve > 0) {
            run = new Run();
            run.delve = delve;
            delve = 0;
        } else if (name.equals(COLOSSEUM) && wave > 0) {
            run = new Run();
            run.wave = wave;
            wave = 0;
        } else if (run == null && (name.equals(CHAMBERS) || name.equals(TOMBS) || name.equals(THEATRE))) {
            run = new Run();
            waiting.put(name, run);
            waitingSince.put(name, tick);
        }
        return run;
    }

    /** Another character may log in. */
    void reset() {
        finished.clear();
        waiting.clear();
        delvesKnown = false;
        delve = wave = 0;
        resetTombs();
    }

    private void endRoom(int party) {
        tombs = Math.min(TOTAL_CAP, tombs + Math.min(ROOM_CAP, room) + (party == 1 ? 300 : 0));   // alone, you are the MVP
        room = 0;
    }

    private void resetTombs() {
        tombs = START_POINTS;
        room = 0;
    }

    private static Integer positive(int n) {
        return n > 0 ? n : null;
    }

    private static double weight(int id, String name) {
        if (id == NpcID.TOA_WARDEN_TUMEKEN_CORE || id == NpcID.TOA_WARDEN_ELIDINIS_CORE) return 0;
        if (id >= NpcID.TOA_PATH_APMEKEN_BABOON_MELEE_1 && id <= NpcID.TOA_PATH_APMEKEN_BABOON_THRALL) return 1.2;
        if (id >= NpcID.TOA_BABA && id <= NpcID.TOA_BABA_DIGGING) return 2;
        if (id >= NpcID.TOA_ZEBAK && id <= NpcID.TOA_ZEBAK_ENRAGED) return 1.5;
        if (id >= NpcID.TOA_KEPHRI_SHIELD_SCARAB && id <= NpcID.TOA_KEPHRI_SCARAB_RANGEKITE) return 0.5;
        if (id == NpcID.TOA_WARDENS_P1_OBELISK_NPC || id == NpcID.TOA_WARDENS_P2_OBELISK_NPC) return 1.5;
        if (id >= NpcID.TOA_WARDEN_ELIDINIS_PHASE2_MAGE && id <= NpcID.TOA_WARDEN_TUMEKEN_PHASE2_EXPOSED) return 2;
        if (id >= NpcID.TOA_WARDEN_ELIDINIS_PHASE3 && id <= NpcID.TOA_WARDEN_TUMEKEN_PHASE3_CHARGING) return 2.5;
        return "Het's Seal".equalsIgnoreCase(name) ? 2.5 : 1;
    }
}
