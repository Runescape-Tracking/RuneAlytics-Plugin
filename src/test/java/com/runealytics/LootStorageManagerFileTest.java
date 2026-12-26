package com.runealytics;

import com.google.gson.Gson;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import net.runelite.client.util.Filepath;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Disk coverage for loot persistence: files are written inside the plugin data
 * directory, and loot files from older releases are migrated out of the root
 * of {@code .runelite}.
 */
public class LootStorageManagerFileTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private File legacyDir;
    private File pluginDir;
    private Filepath pluginPath;

    @Before
    public void setUp() throws Exception {
        legacyDir = tmp.newFolder("dot-runelite");
        pluginDir = new File(tmp.getRoot(), "plugin-data");
        pluginDir.mkdirs();
        pluginPath = Filepath.Unchecked.getRooted(pluginDir.toPath()).joinSegment("runealytics").rooted();
    }

    private LootStorageManager managerFor(String username) {
        RuneAlyticsState state = mock(RuneAlyticsState.class);
        when(state.getVerifiedUsername()).thenReturn(username);
        return new LootStorageManager(state, new Gson());
    }

    private static void write(File file, String content) throws Exception {
        Files.write(file.toPath(), content.getBytes(StandardCharsets.UTF_8));
    }

    private static String read(File file) throws Exception {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    @Test
    public void saveAndLoad_roundTripInsidePluginDirectory() {
        LootStorageManager manager = managerFor("Some Player");
        manager.setDataDirectory(pluginPath);
        manager.loadData();
        manager.addKill("Zulrah", 2042, 100, 1, 330, 0, Collections.emptyList());
        manager.saveData();

        File saved = new File(pluginDir, "runealytics/loot-some_player.json");
        assertTrue(saved.isFile());
        assertFalse(new File(pluginDir, "runealytics/loot-some_player.json.tmp").exists());

        LootStorageManager reloaded = managerFor("Some Player");
        reloaded.setDataDirectory(pluginPath);
        LootStorageData data = reloaded.loadData();
        assertNotNull(data.getBossKills().get("Zulrah"));
        assertEquals(1, data.getBossKills().get("Zulrah").getKillCount());
    }

    @Test
    public void noDataDirectory_skipsDiskAndKeepsDataInMemory() {
        LootStorageManager manager = managerFor("player");
        assertNull(manager.getStorageFile("player"));

        manager.loadData();
        manager.addKill("Zulrah", 2042, 100, 1, 330, 0, Collections.emptyList());
        manager.saveData();

        assertEquals(1, manager.getCurrentData().getBossKills().get("Zulrah").getKillCount());
    }

    @Test
    public void migrate_movesLegacyFilesIntoPluginDirectory() throws Exception {
        File legacy = new File(legacyDir, "runealytics-loot-player_one.json");
        write(legacy, "{\"username\":\"player one\"}");

        LootStorageManager.migrateLegacyFiles(legacyDir, pluginPath);

        File migrated = new File(pluginDir, "runealytics/loot-player_one.json");
        assertTrue(migrated.isFile());
        assertEquals("{\"username\":\"player one\"}", read(migrated));
        assertFalse(legacy.exists());
        assertFalse(new File(pluginDir, "runealytics/loot-player_one.json.tmp").exists());
    }

    @Test
    public void migrate_neverOverwritesExistingFile() throws Exception {
        File legacy = new File(legacyDir, "runealytics-loot-player.json");
        write(legacy, "old");
        File existing = new File(pluginDir, "runealytics/loot-player.json");
        existing.getParentFile().mkdirs();
        write(existing, "new");

        LootStorageManager.migrateLegacyFiles(legacyDir, pluginPath);

        assertEquals("new", read(existing));
        assertTrue(legacy.exists());
    }

    @Test
    public void migrate_removesLegacyTempFilesAndIgnoresUnrelatedFiles() throws Exception {
        File legacyTmp = new File(legacyDir, "runealytics-loot-player.json.tmp");
        write(legacyTmp, "partial");
        File unrelated = new File(legacyDir, "settings.properties");
        write(unrelated, "keep");

        LootStorageManager.migrateLegacyFiles(legacyDir, pluginPath);

        assertFalse(legacyTmp.exists());
        assertTrue(unrelated.exists());
        assertFalse(new File(pluginDir, "runealytics").exists());
    }

    @Test
    public void migrate_toleratesMissingLegacyDirectory() {
        LootStorageManager.migrateLegacyFiles(new File(tmp.getRoot(), "missing"), pluginPath);
        LootStorageManager.migrateLegacyFiles(null, pluginPath);
        assertFalse(new File(pluginDir, "runealytics").exists());
    }

    @Test
    public void setDataDirectory_doesNotMigrateLegacyFiles() throws Exception {
        File legacy = new File(legacyDir, "runealytics-loot-player.json");
        write(legacy, "{\"username\":\"player\",\"revision\":7}");

        LootStorageManager manager = managerFor("player");
        manager.setDataDirectory(pluginPath);

        assertTrue(legacy.isFile());
        assertFalse(new File(pluginDir, "runealytics/loot-player.json").exists());
    }

    @Test
    public void migrateLegacyLootFiles_movesIntoPluginDirectory() throws Exception {
        File legacy = new File(legacyDir, "runealytics-loot-player.json");
        write(legacy, "{\"username\":\"player\",\"revision\":3}");

        LootStorageManager manager = managerFor("player");
        manager.setDataDirectory(pluginPath);
        manager.migrateLegacyLootFiles(legacyDir);

        assertFalse(legacy.exists());
        assertEquals(3L, manager.loadData().getRevision());
    }

    @Test
    public void save_afterLoadingLegacy_movesFileAndKeepsRevision() throws Exception {
        LootStorageManager manager = managerFor("player");
        manager.setDataDirectory(pluginPath);
        manager.migrateLegacyLootFiles(legacyDir);

        File legacy = new File(legacyDir, "runealytics-loot-player.json");
        write(legacy, "{\"username\":\"player\",\"revision\":9}");

        assertEquals(9L, manager.loadData().getRevision());
        manager.saveData();

        assertFalse(legacy.exists());
        File saved = new File(pluginDir, "runealytics/loot-player.json");
        assertTrue(saved.isFile());

        LootStorageManager reloaded = managerFor("player");
        reloaded.setDataDirectory(pluginPath);
        assertEquals(9L, reloaded.loadData().getRevision());
    }

    @Test
    public void save_doesNotCreateNewFileWhileLegacyMoveFails() throws Exception {
        File legacy = new File(legacyDir, "runealytics-loot-player.json");
        write(legacy, "{\"username\":\"player\",\"revision\":42}");
        Assume.assumeTrue("legacy file must be unreadable to force the move to fail",
                legacy.setReadable(false));

        try {
            LootStorageManager manager = managerFor("player");
            manager.setDataDirectory(pluginPath);
            manager.migrateLegacyLootFiles(legacyDir);
            manager.loadData();
            manager.saveData();

            assertFalse(new File(pluginDir, "runealytics/loot-player.json").exists());
            assertTrue(legacy.isFile());
        } finally {
            legacy.setReadable(true);
        }
    }

    @Test
    public void save_concurrentSavesAndClearNeverCorruptOrResurrectData() throws Exception {
        LootStorageManager manager = managerFor("player");
        manager.setDataDirectory(pluginPath);
        manager.loadData();

        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(3);
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.List<java.util.concurrent.Future<?>> tasks = new java.util.ArrayList<>();
        for (int t = 0; t < 3; t++) {
            final int id = t;
            tasks.add(pool.submit((java.util.concurrent.Callable<Void>) () -> {
                start.await();
                for (int i = 0; i < 20; i++) {
                    manager.addKill("Vorkath", 8059, 732, id * 20 + i + 1, 301, 0, java.util.Collections.emptyList());
                    manager.saveData();
                }
                return null;
            }));
        }
        start.countDown();
        for (int i = 0; i < 10; i++) manager.flushNow();
        for (java.util.concurrent.Future<?> f : tasks) f.get(10, java.util.concurrent.TimeUnit.SECONDS);

        // Clear while another save is triggered; the cleared state must win on disk.
        java.util.concurrent.Future<?> bgSave = pool.submit(manager::saveData);
        manager.clearData();
        bgSave.get(10, java.util.concurrent.TimeUnit.SECONDS);
        pool.shutdownNow();

        LootStorageManager reloaded = managerFor("player");
        reloaded.setDataDirectory(pluginPath);
        LootStorageData data = reloaded.loadData();
        assertEquals("player", data.getUsername());
        assertTrue("cleared data must not be resurrected by an older save", data.getBossKills().isEmpty());
        assertFalse(new File(pluginDir, "runealytics/loot-player.json.tmp").exists());
    }

    @Test
    public void completionsSent_handlesNullPendingList() {
        LootStorageManager manager = managerFor("player");
        manager.setDataDirectory(pluginPath);
        manager.loadData().setPendingCompletions(null);
        manager.completionsSent(java.util.Collections.singletonList(new CompletionTracker.Completion()));
    }

    // ── characters ───────────────────────────────────────────────────────────

    private void kill(LootStorageManager m) {
        m.addKill("Zulrah", 2042, 100, 1, 330, 0, Collections.emptyList());
    }

    @Test
    public void lootIsKeptForACharacterThatIsNotLinked() {
        RuneAlyticsState state = new RuneAlyticsState();
        LootStorageManager m = new LootStorageManager(state, new Gson());
        m.setDataDirectory(pluginPath);
        state.playing("iron man");
        kill(m);
        m.flushNow();
        m.dropCache();   // logout
        assertEquals(1, m.getCurrentData().getBossKills().get("Zulrah").getKillCount());

        // Linking later keeps the same loot, still marked as not on the website.
        state.link("iron man", "CODE");
        assertTrue(m.isFor("Iron Man"));
        assertEquals(1, m.getAllUnsyncedKills().get("Zulrah").size());
    }

    @Test
    public void aLateSaveGoesToTheCharacterItBelongsTo() {
        RuneAlyticsState state = new RuneAlyticsState();
        LootStorageManager m = new LootStorageManager(state, new Gson());
        m.setDataDirectory(pluginPath);
        state.playing("first");
        kill(m);
        state.playing("second");   // switched before the save
        assertTrue(m.isFor("first"));
        assertFalse(m.isFor("second"));
        m.flushNow();
        assertTrue(new File(pluginDir, "runealytics/loot-first.json").isFile());
        assertFalse(new File(pluginDir, "runealytics/loot-second.json").exists());

        m.dropCache();
        assertTrue(m.isFor("second"));
        assertTrue(m.getCurrentData().getBossKills().isEmpty());
    }

    @Test
    public void aFileThatCannotBeReadIsKeptNotReplaced() throws Exception {
        File dir = new File(pluginDir, "runealytics");
        assertTrue(dir.mkdirs());
        String damaged = "{\"username\":\"player\",\"boss_kills\":{\"Zulrah\":{\"kill_cou";
        write(new File(dir, "loot-player.json"), damaged);

        LootStorageManager manager = managerFor("player");
        manager.setDataDirectory(pluginPath);
        manager.loadData();
        manager.addKill("Vorkath", 8059, 732, 1, 330, 0, Collections.emptyList());
        manager.saveData();

        File[] kept = dir.listFiles((d, name) -> name.startsWith("loot-player.json.damaged-"));
        assertEquals(1, kept.length);
        assertEquals(damaged, read(kept[0]));
        assertTrue("tracking goes on in a new file", read(new File(dir, "loot-player.json")).contains("Vorkath"));
    }
}
