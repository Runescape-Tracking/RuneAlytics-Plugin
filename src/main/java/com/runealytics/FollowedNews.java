package com.runealytics;

import com.google.gson.Gson;
import com.google.gson.annotations.SerializedName;
import net.runelite.api.ChatMessageType;
import net.runelite.api.Client;
import net.runelite.api.gameval.VarbitID;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.chat.ChatMessageManager;
import net.runelite.client.chat.QueuedMessage;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.util.ColorUtil;
import net.runelite.client.util.Text;

import javax.inject.Inject;
import javax.inject.Singleton;
import java.awt.Color;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Shows drops and achievements of players you follow on RuneAlytics, and of clan mates, in the chat box.
 * The website decides whose news you may see (their privacy, your settings there); the
 * heartbeat reply repeats the last few minutes, and each item is shown once.
 */
@Singleton
public class FollowedNews {
    static final class Item {
        String id;
        String category;
        /** Set when the player is a clan mate; then {@code followed} says whether you follow them too. */
        String clan;
        boolean followed;
        String player;
        String text;
        String item;
        Long gp;
    }

    private static final class Reply {
        @SerializedName("followed") List<Item> followed;
        @SerializedName("news_settings") Settings settings;
    }

    /** Config key to value; the same settings are in the notification settings on RuneAlytics.com. */
    private static final class Settings extends HashMap<String, String> {}

    private static final String GROUP = "runealytics";
    /** Holds what the website last had, so changes made while logged out are still sent. */
    private static final String SYNCED = "followedSynced";

    /** Player, news, drops under 10M, bigger drops and pets: for the see-through and the beige chat box. */
    private static final int[] ON_DARK  = {0x5CC8FF, 0x7CFC7C, 0xFFD700, 0xDC96FF};
    private static final int[] ON_BEIGE = {0x0033CC, 0x005A00, 0x805000, 0x7800B4};

    @Inject private Client client;
    @Inject private ClientThread clientThread;
    @Inject private ChatMessageManager chat;
    @Inject private RunealyticsConfig config;
    @Inject private ConfigManager configManager;
    @Inject private Gson gson;

    /** Ids already shown, oldest dropped first. */
    private final Set<String> shown = Collections.newSetFromMap(new LinkedHashMap<String, Boolean>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > 200;
        }
    });

    /** Settings changed here since the website last answered, for the next heartbeat. */
    synchronized Map<String, String> changes() {
        Map<String, String> changed = new HashMap<>();
        // Empty before the first reply: the website's settings win then.
        synced().forEach((key, value) -> {
            String mine = configManager.getConfiguration(GROUP, key);
            if (mine != null && !mine.equals(value)) changed.put(key, mine);
        });
        return changed;
    }

    private Map<String, String> synced() {
        try {
            Settings saved = gson.fromJson(configManager.getConfiguration(GROUP, SYNCED), Settings.class);
            if (saved != null) return saved;
        } catch (RuntimeException e) {
            // A damaged value counts as none: the website's settings are taken over again.
        }
        return Collections.emptyMap();
    }

    /** Takes over the website's settings, except one changed here after {@code sent} left: that goes next time. */
    private synchronized void sync(Settings site, Map<String, String> sent) {
        Map<String, String> before = synced();
        site.entrySet().removeIf(e -> e.getKey() == null || !e.getKey().startsWith("followed") || e.getKey().equals(SYNCED) || e.getValue() == null);
        site.forEach((key, value) -> {
            String mine = configManager.getConfiguration(GROUP, key);
            String expected = sent.getOrDefault(key, before.get(key));
            if (!value.equals(mine) && (expected == null || expected.equals(mine)))
                configManager.setConfiguration(GROUP, key, value);
        });
        if (!site.equals(before)) configManager.setConfiguration(GROUP, SYNCED, gson.toJson(site));
    }

    /**
     * @param json the heartbeat's reply; websites without this feature send no list
     * @param sent the {@link #changes()} that went with that heartbeat
     */
    void onHeartbeat(String json, Map<String, String> sent) {
        Reply reply = gson.fromJson(json, Reply.class);
        if (reply == null) return;
        if (reply.settings != null) sync(reply.settings, sent);
        List<Item> items = reply.followed;
        if (items == null || items.isEmpty()) return;
        clientThread.invokeLater(() -> {
            for (Item item : items) {
                if (item == null || item.id == null || item.player == null || item.text == null) continue;
                if (shown.add(item.id) && allowed(item)) chat.queue(QueuedMessage.builder()
                        .type(ChatMessageType.CONSOLE).runeLiteFormattedMessage(format(item)).build());
            }
        });
    }

    private boolean allowed(Item item) {
        if (!config.followedChat()) return false;
        if (item.clan != null && !item.followed && !config.followedClan()) return false;
        switch (item.category == null ? "" : item.category) {
            // The website leaves out drops under the minimum value, except very rare ones.
            case "drops": return config.followedDrops();
            case "pets": return config.followedPets();
            case "skills":
            case "totals": return config.followedLevels();
            case "quests": return config.followedQuests();
            case "diaries": return config.followedDiaries();
            case "kc":
            case "prestige": return config.followedKillCounts();
            case "pb": return config.followedBests();
            default: return config.followedOther();
        }
    }

    private String format(Item item) {
        boolean dark = client.isResized() && client.getVarbitValue(VarbitID.CHATBOX_TRANSPARENCY) == 1;
        int[] colors = dark ? ON_DARK : ON_BEIGE;
        int drop = colors[item.gp != null && item.gp < 10_000_000 ? 2 : 3];
        String text = Text.escapeJagex(item.text);
        String name = item.item == null ? "" : Text.escapeJagex(item.item);
        int at = name.isEmpty() ? -1 : text.indexOf(name);
        String news = at < 0 ? paint(text, colors[1]) : paint(text.substring(0, at), colors[1]) + paint(name, drop)
                + paint(text.substring(at + name.length()), colors[1]);
        String value = item.gp == null ? "" : paint(" - " + shortGp(item.gp) + " GP", drop);
        String clan = item.clan == null ? "" : "[" + Text.escapeJagex(item.clan) + "] ";
        return clan + paint(Text.escapeJagex(item.player), colors[0]) + " " + news + value;
    }

    /** 1.6B, 1.4M, 1.4K: rounded down, so a price never reads as more than it is. */
    static String shortGp(long gp) {
        if (gp < 1_000) return String.valueOf(gp);
        long unit = gp >= 1_000_000_000 ? 1_000_000_000 : gp >= 1_000_000 ? 1_000_000 : 1_000;
        long tenths = gp / (unit / 10);
        return tenths / 10 + (tenths % 10 == 0 ? "" : "." + tenths % 10) + (unit == 1_000 ? "K" : unit == 1_000_000 ? "M" : "B");
    }

    private static String paint(String text, int rgb) {
        return ColorUtil.wrapWithColorTag(text, new Color(rgb));
    }
}
