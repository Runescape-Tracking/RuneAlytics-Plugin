package com.runealytics;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.runelite.api.Item;
import net.runelite.api.ItemContainer;
import net.runelite.client.game.ItemManager;

/**
 * Shared helpers for converting RuneLite {@link ItemContainer}s and
 * {@link ItemStack} lists into the {@code [{id, qty}, ...]} JSON shape used
 * everywhere the plugin POSTs item data (bank sync, heartbeat gear,
 * wealth snapshots, etc).
 *
 * <p>Consolidated here so {@link BankDataManager} and the heartbeat do not each
 * carry their own near-identical copy of the conversion code.</p>
 *
 * <p>The "valued" variants additionally embed per-item GE value resolved via
 * {@link ItemValueResolver} so the server doesn't have to look up prices
 * itself, and so untradeable / charged variants (Scythe, Sanguinesti, etc.)
 * count toward the player's reported wealth.</p>
 */
public final class RuneAlyticsItemJson {
    private RuneAlyticsItemJson() {}

    /**
     * Every filled slot as {@code [{slot, id, qty}, ...]}, or an empty array for a null container.
     * The slot lets the website lay items out as in game (gaps included) and identify the weapon.
     */
    public static JsonArray fromContainer(ItemContainer container) {
        JsonArray arr = new JsonArray();
        if (container == null) return arr;

        Item[] items = container.getItems();
        if (items == null) return arr;

        for (int slot = 0; slot < items.length; slot++) {
            Item item = items[slot];
            if (item == null) continue;
            if (item.getId() <= 0 || item.getQuantity() <= 0) continue;

            JsonObject entry = new JsonObject();
            entry.addProperty("slot", slot);
            entry.addProperty("id",   item.getId());
            entry.addProperty("qty",  item.getQuantity());
            arr.add(entry);
        }
        return arr;
    }

    /**
     * Every item (without its slot), with {@code ge_per} and
     * {@code total} — including untradeable / charged variants
     * resolved via {@link ItemValueResolver}.
     */
    public static JsonArray fromContainerWithValues(ItemContainer container, ItemManager itemManager) {
        JsonArray arr = new JsonArray();
        if (container == null) return arr;

        Item[] items = container.getItems();
        if (items == null) return arr;

        for (Item item : items) {
            if (item == null) continue;
            if (item.getId() <= 0 || item.getQuantity() <= 0) continue;

            int gePer = ItemValueResolver.perItemGeValue(itemManager, item.getId());
            long total = (long) gePer * item.getQuantity();

            JsonObject entry = new JsonObject();
            entry.addProperty("id",     item.getId());
            entry.addProperty("qty",    item.getQuantity());
            entry.addProperty("ge_per", gePer);
            entry.addProperty("total",  total);
            arr.add(entry);
        }
        return arr;
    }

    /**
     * Sum total GE value (with decomposition) of every item in {@code container}.
     * Returns 0 for a null/empty container.
     */
    public static long containerTotalValue(ItemContainer container, ItemManager itemManager) {
        if (container == null) return 0L;
        Item[] items = container.getItems();
        if (items == null) return 0L;

        long total = 0L;
        for (Item item : items) {
            if (item == null) continue;
            if (item.getId() <= 0 || item.getQuantity() <= 0) continue;
            total += (long) ItemValueResolver.perItemGeValue(itemManager, item.getId()) * item.getQuantity();
        }
        return total;
    }
}
