package com.runealytics;

import net.runelite.api.Client;
import net.runelite.api.InventoryID;
import net.runelite.api.Item;
import net.runelite.api.ItemContainer;
import net.runelite.api.ScriptID;
import net.runelite.api.events.ScriptPreFired;
import net.runelite.api.events.WidgetLoaded;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnitRunner;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Doom of Mokhaiotl loot is recorded when it is claimed, and only then. */
@RunWith(MockitoJUnitRunner.Silent.class)
public class DoomRewardClaimTest {
    private static final int DOM_LOOTPILE = 923;

    @Mock private Client client;
    @Mock private RunealyticsConfig config;
    @Mock private LootTrackerManager lootManager;
    @Mock private DeathRecoveryGuard deathRecoveryGuard;
    @Mock private AutoScreenshots screenshots;
    @InjectMocks private RuneAlyticsPlugin plugin;

    @Before
    public void setUp() {
        when(config.enableLootTracking()).thenReturn(true);
        ItemContainer pile = mock(ItemContainer.class);
        when(pile.getItems()).thenReturn(new Item[] {new Item(4151, 1), new Item(-1, 0), new Item(995, 5000)});
        when(client.getItemContainer(DOM_LOOTPILE)).thenReturn(pile);
    }

    @Test
    public void claimingRecordsTheLootPile() {
        plugin.onScriptPreFired(new ScriptPreFired(ScriptID.DOM_LOOT_CLAIM));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ItemStack>> items = ArgumentCaptor.forClass(List.class);
        verify(lootManager).processPlayerLoot(eq("Doom of Mokhaiotl"), items.capture());
        assertEquals("empty slots are skipped", 2, items.getValue().size());
        assertEquals(4151, items.getValue().get(0).getId());
        assertEquals(5000, items.getValue().get(1).getQuantity());
    }

    @Test
    public void openingTheRewardScreenRecordsNothing() {
        WidgetLoaded opened = new WidgetLoaded();
        opened.setGroupId(net.runelite.api.gameval.InterfaceID.DOM_END_LEVEL_UI);
        plugin.onWidgetLoaded(opened);

        verify(lootManager, never()).processPlayerLoot(any(), any());
        verify(lootManager, never()).readRewardContainer(any(), anyInt());
    }

    @Test
    public void otherScriptsAndLootTrackingOffRecordNothing() {
        plugin.onScriptPreFired(new ScriptPreFired(1));
        verify(screenshots).onScript(1);
        when(config.enableLootTracking()).thenReturn(false);
        plugin.onScriptPreFired(new ScriptPreFired(ScriptID.DOM_LOOT_CLAIM));

        verify(client, never()).getItemContainer(any(InventoryID.class));
        verify(lootManager, never()).processPlayerLoot(any(), any());
    }

    @Test
    public void aMissingLootPileIsIgnored() {
        when(client.getItemContainer(DOM_LOOTPILE)).thenReturn(null);
        plugin.onScriptPreFired(new ScriptPreFired(ScriptID.DOM_LOOT_CLAIM));

        verify(lootManager, never()).processPlayerLoot(any(), any());
    }
}
