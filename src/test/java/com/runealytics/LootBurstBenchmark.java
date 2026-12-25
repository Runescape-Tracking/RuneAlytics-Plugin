package com.runealytics;

import com.google.gson.Gson;
import net.runelite.api.Client;
import net.runelite.api.Hitsplat;
import net.runelite.api.ItemComposition;
import net.runelite.api.NPC;
import net.runelite.api.NPCComposition;
import net.runelite.api.events.ActorDeath;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.HitsplatApplied;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.EventBus;
import net.runelite.client.events.NpcLootReceived;
import net.runelite.client.events.ServerNpcLoot;
import net.runelite.client.game.ItemManager;
import net.runelite.client.game.ItemStack;
import net.runelite.client.plugins.loottracker.LootReceived;
import net.runelite.client.util.Filepath;
import net.runelite.http.api.loottracker.LootRecordType;

import javax.inject.Inject;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * Mass-kill benchmark, run by hand (not a test). Replays the same events through
 * RuneLite's real EventBus with a 50,000-kill history on disk, and prints how long
 * the client thread was held per tick. It compiles against older versions too, so
 * two versions can be compared. Mocked game objects: timings are relative.
 */
public class LootBurstBenchmark {
    private static final int HISTORY_BOSSES = 200;
    private static final int HISTORY_KILLS = Integer.getInteger("history", 250);

    private static <T> T stub(Class<T> type) {
        return mock(type, withSettings().stubOnly());
    }

    /** A mock costs far more than the client's own getters; this answers from a cache after the first call. */
    @SuppressWarnings("unchecked")
    private static <T> T fast(Class<T> type, T mock, int[] tick) {
        java.util.Map<Object, Object> answers = new java.util.concurrent.ConcurrentHashMap<>();
        Object none = new Object();
        return (T) java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (self, method, args) -> {
            switch (method.getName()) {
                case "getTickCount": return tick[0];
                case "equals": return self == args[0];
                case "hashCode": return System.identityHashCode(self);
                default:
            }
            Object key = args == null ? method : Arrays.asList(method, Arrays.deepToString(args));
            Object answer = answers.get(key);
            if (answer == null) {
                answer = method.invoke(mock, args);
                answers.put(key, answer == null ? none : answer);
            }
            return answer == none ? null : answer;
        });
    }

    private static void set(Object target, String name, Object value) throws Exception {
        for (Field f : target.getClass().getDeclaredFields()) {
            if (!f.getName().equals(name)) continue;
            f.setAccessible(true);
            f.set(target, value);
        }
    }

    public static void main(String[] args) throws Exception {
        ((ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("ROOT")).setLevel(ch.qos.logback.classic.Level.INFO);
        Client client = stub(Client.class);
        int[] tick = {100};
        when(client.getTickCount()).thenAnswer(i -> tick[0]);
        RunealyticsConfig config = stub(RunealyticsConfig.class);
        when(config.enableLootTracking()).thenReturn(true);
        when(config.trackAllNpcs()).thenReturn(true);
        when(client.getWorld()).thenReturn(330);
        client = fast(Client.class, client, tick);
        config = fast(RunealyticsConfig.class, config, tick);
        RuneAlyticsState state = stub(RuneAlyticsState.class);
        when(state.getVerifiedUsername()).thenReturn("bench");
        when(state.canSync()).thenReturn(true);
        when(state.tryStartSync()).thenReturn(true);
        when(config.syncLootToServer()).thenReturn(true);
        ItemManager items = stub(ItemManager.class);
        when(items.canonicalize(anyInt())).thenAnswer(i -> i.getArgument(0));
        when(items.getItemPrice(anyInt())).thenReturn(100L);
        ItemComposition item = stub(ItemComposition.class);
        when(item.getName()).thenReturn("Bones");
        when(items.getItemComposition(anyInt())).thenReturn(item);
        ClientThread clientThread = stub(ClientThread.class);
        doAnswer(i -> { ((Runnable) i.getArgument(0)).run(); return null; }).when(clientThread).invoke(any(Runnable.class));
        doAnswer(i -> { ((Runnable) i.getArgument(0)).run(); return null; }).when(clientThread).invokeLater(any(Runnable.class));
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();

        Path dir = Files.createTempDirectory("loot-bench");
        LootStorageManager storage = new LootStorageManager(state, new Gson());
        storage.setDataDirectory(Filepath.Unchecked.getRooted(dir).joinSegment("runealytics").rooted());
        storage.loadData();
        for (int b = 0; b < HISTORY_BOSSES; b++) {
            for (int k = 1; k <= HISTORY_KILLS; k++) {
                List<LootStorageData.DropRecord> drops = new java.util.ArrayList<>();
                for (int d = 0; d < 3; d++) {
                    LootStorageData.DropRecord r = new LootStorageData.DropRecord();
                    r.setItemId(500 + d);
                    r.setItemName("Item " + d);
                    r.setQuantity(k);
                    drops.add(r);
                }
                storage.addKill("History " + b, b, 100, k, 330, 0, drops);
            }
        }
        storage.getCurrentData().getBossKills().values().forEach(b -> b.getKills().forEach(k -> k.setSyncedToServer(true)));
        storage.saveData();
        LootTrackerApiClient api = stub(LootTrackerApiClient.class);
        when(api.bulkSyncKills(any(), any(), any())).thenAnswer(i -> { Thread.sleep(30); return true; });
        LootTrackerManager manager = new LootTrackerManager(client, clientThread, items, config, state, storage,
                api, stub(ConfigManager.class), executor, new Gson());

        RuneAlyticsPlugin plugin = new RuneAlyticsPlugin();
        for (Field f : RuneAlyticsPlugin.class.getDeclaredFields()) {
            if (!f.isAnnotationPresent(Inject.class) || f.getType() == LootTrackerManager.class
                    || java.lang.reflect.Modifier.isFinal(f.getType().getModifiers())) continue;
            f.setAccessible(true);
            f.set(plugin, stub(f.getType()));
        }
        set(plugin, "client", client);
        set(plugin, "config", config);
        set(plugin, "state", state);
        set(plugin, "itemManager", items);
        set(plugin, "clientThread", clientThread);
        set(plugin, "executorService", executor);
        set(plugin, "lootManager", manager);
        set(plugin, "lootStorageManager", storage);
        EventBus bus = new EventBus();
        bus.register(plugin);

        Hitsplat mine = stub(Hitsplat.class);
        when(mine.isMine()).thenReturn(true);
        mine = fast(Hitsplat.class, mine, tick);
        NPC[] npcs = new NPC[250];
        NPCComposition[] comps = new NPCComposition[npcs.length];
        for (int i = 0; i < npcs.length; i++) {
            String name = "Monster " + i % 5;
            npcs[i] = stub(NPC.class);
            comps[i] = stub(NPCComposition.class);
            when(npcs[i].getIndex()).thenReturn(i);
            when(npcs[i].getId()).thenReturn(1000 + i % 5);
            when(npcs[i].getName()).thenReturn(name);
            when(npcs[i].getCombatLevel()).thenReturn(80);
            when(npcs[i].getComposition()).thenReturn(comps[i]);
            when(comps[i].getId()).thenReturn(1000 + i % 5);
            when(comps[i].getName()).thenReturn(name);
            when(comps[i].getCombatLevel()).thenReturn(80);
            comps[i] = fast(NPCComposition.class, comps[i], tick);
            when(npcs[i].getComposition()).thenReturn(comps[i]);
            npcs[i] = fast(NPC.class, npcs[i], tick);
        }
        List<ItemStack> loot = Arrays.asList(new ItemStack(526, 1), new ItemStack(995, 40), new ItemStack(554, 5));

        System.out.println("kills/tick |   p50 ms |   p95 ms |   p99 ms |   max ms | recorded | background caught up after ms (10 s at most)");
        for (int size : args.length > 0 ? new int[]{0, Integer.parseInt(args[0])} : new int[]{0, 1, 9, 10, 25, 50, 100, 250}) {
            boolean warmup = size == 0;
            if (warmup) size = 50;
            int rounds = Integer.getInteger("rounds", 60);
            long[] took = new long[rounds];
            int before = kills(manager);
            Random pause = new Random(7);
            for (int r = 0; r < rounds; r++) {
                tick[0]++;
                long start = System.nanoTime();
                for (int i = 0; i < size; i++) {
                    HitsplatApplied hit = new HitsplatApplied();
                    hit.setActor(npcs[i]);
                    hit.setHitsplat(mine);
                    bus.post(hit);
                    bus.post(new ActorDeath(npcs[i]));
                    bus.post(new NpcLootReceived(npcs[i], loot));
                    bus.post(new ServerNpcLoot(comps[i], loot));
                    bus.post(new LootReceived("Monster " + i % 5, 80, LootRecordType.NPC, loot, 1, null));
                }
                bus.post(new GameTick());
                took[r] = System.nanoTime() - start;
                // Mostly back-to-back ticks, with breaks long enough for a save to start.
                Thread.sleep(r % 5 == 4 ? 480 + pause.nextInt(200) : 20);
            }
            long done = System.nanoTime();
            long lastChange = done;
            for (int last = kills(manager); System.nanoTime() - lastChange < 2_000_000_000L
                    && System.nanoTime() - done < 10_000_000_000L; Thread.sleep(10)) {
                if (kills(manager) != last) lastChange = System.nanoTime();
                last = kills(manager);
            }
            Arrays.sort(took);
            if (!warmup) {
                System.out.printf("%10d | %8.2f | %8.2f | %8.2f | %8.2f | %d of %d | %.0f%n", size,
                        took[rounds / 2] / 1e6, took[rounds * 95 / 100 - 1] / 1e6, took[rounds * 99 / 100 - 1] / 1e6,
                        took[rounds - 1] / 1e6, kills(manager) - before, size * rounds, (lastChange - done) / 1e6);
            }
        }
        System.exit(0);
    }

    private static int kills(LootTrackerManager manager) {
        return manager.getAllBossStats().stream().filter(s -> s.getNpcName().startsWith("Monster"))
                .mapToInt(BossKillStats::getKillCount).sum();
    }
}
