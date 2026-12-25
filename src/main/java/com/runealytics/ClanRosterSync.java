package com.runealytics;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.clan.ClanMember;
import net.runelite.api.clan.ClanRank;
import net.runelite.api.clan.ClanSettings;
import net.runelite.api.clan.ClanTitle;

import javax.inject.Singleton;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Decides when the player's in-game clan roster should be sent to the website, and builds it.
 *
 * <p>The website treats a roster as complete: anyone missing from it has left the clan. So only
 * {@link ClanSettings} is read (every member, online or not), never the clan chat, which lists
 * online members only.</p>
 */
@Slf4j
@Singleton
public class ClanRosterSync {
    /** An unchanged roster is confirmed this often, so the website knows it is still right. */
    static final long REFRESH_MS = 6 * 60 * 60_000L;

    /** Least time between attempts, whether the last one worked or not. */
    static final long MIN_GAP_MS = 5 * 60_000L;

    private String sentRoster;
    private long sentAt;
    private long lastAttemptAt;
    private String lastNote;

    /**
     * The roster to send now, or null when there is nothing to send: no clan, not loaded yet,
     * unchanged, or tried too recently. MUST run on the client thread.
     *
     * @param username the linked account, which has to be in the clan itself
     */
    public synchronized JsonObject next(ClanSettings clan, String username, long nowMs) {
        if (clan == null || clan.getName() == null || username == null) {
            note("Nothing to send: this character isn't in a clan, or the clan hasn't loaded yet");
            return null;
        }
        if (lastAttemptAt != 0 && nowMs - lastAttemptAt < MIN_GAP_MS) return null;

        JsonObject roster = build(clan, username);
        if (roster == null) {
            note("Nothing to send: " + username + " isn't in the member list of " + clean(clan.getName()));
            return null;
        }
        if (roster.toString().equals(sentRoster) && nowMs - sentAt < REFRESH_MS) return null;

        lastAttemptAt = nowMs;
        return roster;
    }

    /** The website stored this roster. One that fails is simply tried again after the gap. */
    public synchronized void markSent(JsonObject roster, long nowMs) {
        if (lastAttemptAt == 0) return; // logged out while it was being sent
        sentRoster = roster.toString();
        sentAt = nowMs;
        note("Sent " + roster.get("member_count") + " members of " + roster.get("clan_name"));
    }

    /** Says in the log what happened, once until it changes. */
    synchronized void note(String text) {
        if (text.equals(lastNote)) return;
        lastNote = text;
        log.debug("[Clan] {}", text);
    }

    /** Forget what was sent (logout: the next account may be in another clan). */
    public synchronized void reset() {
        sentRoster = null;
        sentAt = 0;
        lastAttemptAt = 0;
    }

    private static JsonObject build(ClanSettings clan, String username) {
        String clanName = clean(clan.getName());
        List<ClanMember> list = clan.getMembers();
        if (clanName.isEmpty() || list == null) return null;

        String self = clean(username);
        String ownRank = null;
        JsonObject roster = new JsonObject();
        Set<String> seen = new HashSet<>();
        JsonArray members = new JsonArray();
        for (ClanMember member : list) {
            String name = member == null || member.getName() == null ? "" : clean(member.getName());
            if (name.isEmpty() || !seen.add(name.toLowerCase())) continue;

            String rank = rankName(clan, member.getRank());
            JsonObject row = new JsonObject();
            row.addProperty("username", name);
            row.addProperty("rank", rank);
            LocalDate joined = member.getJoinDate();
            if (joined != null) row.addProperty("joined_at", joined.atStartOfDay(ZoneOffset.UTC).toEpochSecond());
            if (name.equalsIgnoreCase(self)) {
                ownRank = rank;
                if (joined != null) roster.add("joined_at", row.get("joined_at"));
            }
            members.add(row);
        }
        if (ownRank == null) return null;

        roster.addProperty("clan_name", clanName);
        roster.addProperty("player_rank", ownRank);
        roster.addProperty("member_count", members.size());
        roster.add("members", members);
        return roster;
    }

    /** The website recognises clan leaders by these three names, so they are sent as is; others use the clan's own title. */
    private static String rankName(ClanSettings clan, ClanRank rank) {
        if (rank == null) return "Member";
        if (rank.equals(ClanRank.OWNER)) return "Owner";
        if (rank.equals(ClanRank.DEPUTY_OWNER)) return "Deputy Owner";
        if (rank.equals(ClanRank.ADMINISTRATOR)) return "Administrator";

        ClanTitle title = clan.titleForRank(rank);
        return title != null && title.getName() != null ? title.getName() : "Rank " + rank.getRank();
    }

    /** Names from the client use non-breaking spaces. */
    private static String clean(String name) {
        return name.replace('\u00A0', ' ').trim();
    }
}
