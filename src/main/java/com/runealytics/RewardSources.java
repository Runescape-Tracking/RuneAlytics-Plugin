package com.runealytics;

import com.google.common.collect.ImmutableMap;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.gameval.InventoryID;

import java.util.Map;

/**
 * Reward interfaces this plugin reads by itself, only while RuneLite's Loot Tracker is
 * switched off. With it on, {@link RuneAlyticsPlugin#onLootReceived} covers these and
 * every other reward RuneLite knows. NPC and boss loot never comes through here.
 */
public final class RewardSources {
    private RewardSources() {}

    /** Name and inventory container of one reward interface. */
    public static final class Source {
        /** Storage name, or {@code null} for a clue casket (named after its tier). */
        public final String displayName;
        public final int containerId;

        Source(String displayName, int containerId) {
            this.displayName = displayName;
            this.containerId = containerId;
        }
    }

    /** Interface group → what it pays out. */
    public static final Map<Integer, Source> BY_WIDGET = ImmutableMap.<Integer, Source>builder()
            .put(InterfaceID.BARROWS_REWARD,           new Source("Barrows",           InventoryID.TRAIL_REWARDINV))
            .put(InterfaceID.TRAIL_REWARDSCREEN,       new Source(null,                InventoryID.TRAIL_REWARDINV))
            .put(InterfaceID.RAIDS_REWARDS,            new Source("Chambers of Xeric", InventoryID.RAIDS_REWARDS))
            .put(InterfaceID.TOB_CHESTS,               new Source("Theatre of Blood",  InventoryID.TOB_CHESTS))
            .put(InterfaceID.TOA_CHESTS,               new Source("Tombs of Amascut",  InventoryID.TOA_CHESTS))
            .put(InterfaceID.PMOON_REWARD,             new Source("Moons of Peril",    InventoryID.PMOON_REWARDINV))
            .put(InterfaceID.COLOSSEUM_REWARD_CHEST_2, new Source("Fortis Colosseum",  InventoryID.COLOSSEUM_REWARDS))
            .build();
}
