package com.runealytics;

import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.gameval.InventoryID;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

/** The reward interfaces read while RuneLite's Loot Tracker is off. */
public class RewardSourcesTest {
    @Test
    public void raidsReadTheirOwnChest() {
        RewardSources.Source toa = RewardSources.BY_WIDGET.get(InterfaceID.TOA_CHESTS);
        assertEquals("Tombs of Amascut", toa.displayName);
        assertEquals(InventoryID.TOA_CHESTS, toa.containerId);
    }

    @Test
    public void clueCasketsAreNamedAfterTheirTier() {
        assertNull(RewardSources.BY_WIDGET.get(InterfaceID.TRAIL_REWARDSCREEN).displayName);
    }

    @Test
    public void unrelatedScreensAreNotRewards() {
        // These were once listed as reward screens: a fade effect, the world map, a message box.
        for (int id : new int[] {InterfaceID.FADE_OVERLAY, InterfaceID.WORLDMAP, InterfaceID.MESSAGEBOX})
            assertFalse(RewardSources.BY_WIDGET.containsKey(id));
    }
}
