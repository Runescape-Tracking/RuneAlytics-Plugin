package com.runealytics;

import com.google.gson.Gson;
import com.google.gson.annotations.SerializedName;
import net.runelite.api.ChatMessageType;
import net.runelite.api.Client;
import net.runelite.api.gameval.VarbitID;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.chat.ChatMessageManager;
import net.runelite.client.chat.QueuedMessage;
import net.runelite.client.util.ColorUtil;
import net.runelite.client.util.Text;

import javax.inject.Inject;
import javax.inject.Singleton;
import java.awt.Color;
import java.util.Collections;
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
        String kind;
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
    }

    /** Player, news, drops under 10M, bigger drops and pets: for the see-through and the beige chat box. */
    private static final int[] ON_DARK  = {0x5CC8FF, 0x7CFC7C, 0xFFD700, 0xDC96FF};
    private static final int[] ON_BEIGE = {0x0033CC, 0x005A00, 0x805000, 0x7800B4};

    @Inject private Client client;
    @Inject private ClientThread clientThread;
    @Inject private ChatMessageManager chat;
    @Inject private RunealyticsConfig config;
    @Inject private Gson gson;

    /** Ids already shown, oldest dropped first. */
    private final Set<String> shown = Collections.newSetFromMap(new LinkedHashMap<String, Boolean>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > 200;
        }
    });

    boolean wanted() {
        return config.followedDrops() || config.followedAchievements();
    }

    /** @param reply the heartbeat's JSON reply; websites without this feature send no list */
    void onHeartbeat(String reply) {
        List<Item> items = gson.fromJson(reply, Reply.class).followed;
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
        if (item.clan != null && !item.followed && !config.followedClan()) return false;
        if (!"drop".equals(item.kind)) return config.followedAchievements();
        // A drop without a price (a pet, an untradeable) can't be judged by value.
        return config.followedDrops() && (item.gp == null || item.gp >= config.followedMinValue());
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
        String value = item.gp == null ? "" : paint(" - " + shortGp(item.gp) + " GP value", drop);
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
