package com.runealytics;

import com.google.gson.Gson;
import net.runelite.api.Client;
import net.runelite.api.ItemComposition;
import net.runelite.api.NPC;
import net.runelite.api.NPCComposition;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.events.NpcLootReceived;
import net.runelite.client.events.ServerNpcLoot;
import net.runelite.client.game.ItemManager;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnitRunner;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Yama and Hespori: loot and kill count come from RuneLite's ServerNpcLoot event. */
@RunWith(MockitoJUnitRunner.Silent.class)
public class ServerNpcLootTest {
    @Mock private Client client;
    @Mock private RunealyticsConfig config;
    @Mock private ClientThread clientThread;
    @Mock private ScheduledExecutorService executorService;
    @Mock private RuneAlyticsState state;
    @Mock private InstanceLocationTracker instanceLocations;
    @Mock private PrivacyWarningManager privacyWarnings;
    @Mock private ItemManager itemManager;
    @Mock private DeathRecoveryGuard deathRecoveryGuard;
    @InjectMocks private RuneAlyticsPlugin plugin;

    private LootStorageManager storage;
    private LootTrackerManager manager;

    @Before
    public void setUp() throws Exception {
        when(config.enableLootTracking()).thenReturn(true);
        when(itemManager.canonicalize(anyInt())).thenAnswer(i -> i.getArgument(0));
        ItemComposition item = mock(ItemComposition.class);
        when(item.getName()).thenReturn("Oathplate shards");
        when(itemManager.getItemComposition(anyInt())).thenReturn(item);
        doAnswer(i -> { ((Runnable) i.getArgument(0)).run(); return null; })
                .when(executorService).execute(any(Runnable.class));
        doAnswer(i -> { ((Runnable) i.getArgument(0)).run(); return null; })
                .when(clientThread).invoke(any(Runnable.class));

        storage = new LootStorageManager(state, new Gson());
        manager = new LootTrackerManager(client, clientThread, itemManager, config, state, storage,
                mock(LootTrackerApiClient.class), mock(ConfigManager.class), executorService, new Gson());
        java.lang.reflect.Field f = RuneAlyticsPlugin.class.getDeclaredField("lootManager");
        f.setAccessible(true);
        f.set(plugin, manager);
    }

    private static List<net.runelite.client.game.ItemStack> loot() {
        return Arrays.asList(
                new net.runelite.client.game.ItemStack(30765, 12),
                new net.runelite.client.game.ItemStack(554, 40000));
    }

    private void serverLoot(int id, String name) {
        NPCComposition npc = mock(NPCComposition.class);
        when(npc.getId()).thenReturn(id);
        when(npc.getName()).thenReturn(name);
        plugin.onServerNpcLoot(new ServerNpcLoot(npc, loot()));
    }

    private static NPC npc(int id, String name) {
        NPC npc = mock(NPC.class);
        when(npc.getId()).thenReturn(id);
        when(npc.getName()).thenReturn(name);
        return npc;
    }

    private List<LootStorageData.KillRecord> kills(String boss) {
        return storage.getCurrentData().getBossKills().get(boss).getKills();
    }

    @Test
    public void yamaKillIsRecordedWithItsLoot() {
        serverLoot(14176, "<col=ff0000>Yama</col>");

        assertEquals(1, kills("Yama").size());
        assertEquals(2, kills("Yama").get(0).getDrops().size());
        assertEquals(14176, storage.getCurrentData().getBossKills().get("Yama").getNpcId());
    }

    @Test
    public void gameKillCountIsUsedWhetherItArrivesBeforeOrAfterTheLoot() {
        manager.parseKillCountMessage("Your Yama success count is: <col=ff0000>57</col>.");
        serverLoot(14176, "Yama");
        assertEquals(57, kills("Yama").get(0).getKillNumber());

        serverLoot(14176, "Yama");
        manager.parseKillCountMessage("Your Yama success count is: <col=ff0000>58</col>.");
        assertEquals(2, kills("Yama").size());
        assertEquals(58, kills("Yama").get(1).getKillNumber());
    }

    @Test
    public void deathsAndOtherLootEventsDoNotAddKills() {
        manager.processZeroLootKill(npc(14176, "Yama"));
        manager.processZeroLootKill(npc(14180, "Judge of Yama"));
        plugin.onNpcLootReceived(new NpcLootReceived(npc(14176, "Yama"), loot()));
        assertNull(storage.getCurrentData().getBossKills().get("Yama"));

        serverLoot(14176, "Yama");
        assertEquals(1, kills("Yama").size());
    }

    @Test
    public void hesporiIsRecordedAndOtherNpcsKeepTheirOwnPath() {
        serverLoot(8583, "Hespori");
        serverLoot(2042, "Zulrah");

        assertEquals(1, kills("Hespori").size());
        assertNull(storage.getCurrentData().getBossKills().get("Zulrah"));
    }

    @Test
    public void nothingIsRecordedWhenLootTrackingIsOff() {
        when(config.enableLootTracking()).thenReturn(false);
        serverLoot(14176, "Yama");
        assertNull(storage.getCurrentData().getBossKills().get("Yama"));
    }
}
