package com.runealytics;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

/**
 * Covers the mappings added alongside the {@link BossNames} extraction; the
 * legacy rule behaviour is already pinned by {@code LootTrackerManagerTest}
 * through the delegating alias.
 */
public class BossNamesTest {
    @Test
    public void minionsAreNotTheirBoss() {
        for (String s : new String[]{"Scorpia's offspring", "Venenatis spiderling", "Brand New Boss"})
            assertEquals(s, BossNames.normalize(s));
        assertEquals("The Nightmare", BossNames.normalize("Nightmare"));
    }

    @Test
    public void newBossMappings() {
        assertEquals("Phantom Muspah", BossNames.normalize("Phantom Muspah"));
        assertEquals("Moons of Peril", BossNames.normalize("Lunar Chest"));
        assertEquals("Moons of Peril", BossNames.normalize("lunar"));
        assertEquals("Doom of Mokhaiotl", BossNames.normalize("Doom of Mokhaiotl"));
    }

    @Test
    public void matchesLegacyAlias() {
        // The delegating alias and the extracted rules must agree.
        String[] samples = {
                null, "", "cox", "TOB", "Pickpocket: Guard", "Zulrah",
                "  Random Boss  ", "next", "nex", "hard clue",
                "Clue scroll (hard)", "Clue Scroll (beginner)",
        };
        for (String s : samples) {
            assertEquals(LootTrackerManager.normalizeBossName(s), BossNames.normalize(s));
        }
    }

    @Test
    public void clueScrollParentheticalNames_mapToTier() {
        // RuneLite loot-tracker / casket sources use "Clue scroll (tier)",
        // where the tier and "clue" are not adjacent as "hard clue".
        assertEquals("Beginner Clue", BossNames.normalize("Clue Scroll (beginner)"));
        assertEquals("Easy Clue", BossNames.normalize("Clue scroll (easy)"));
        assertEquals("Medium Clue", BossNames.normalize("clue (medium)"));
        assertEquals("Hard Clue", BossNames.normalize("Clue scroll (hard)"));
        assertEquals("Elite Clue", BossNames.normalize("Clue scroll (elite)"));
        assertEquals("Master Clue", BossNames.normalize("Clue Scroll (master)"));
        assertEquals("Hard Clue", BossNames.normalize("hard clue"));
        assertEquals("Master Clue", BossNames.normalize("a master clue scroll"));
    }

    @Test
    public void corruptedGauntletBeatsPlainGauntletAfterReorder() {
        assertEquals("Corrupted Gauntlet", BossNames.normalize("corrupted gauntlet"));
        assertEquals("The Gauntlet", BossNames.normalize("The Gauntlet"));
    }

    @Test
    public void ordinaryMonstersAreNotFiledUnderTheirBossCousins() {
        for (String name : new String[] {"Hydra", "Cave kraken", "Judge of Yama", "Giant toad", "Yama dossier"})
            assertEquals(name, BossNames.normalize(name));
        assertEquals("Alchemical Hydra", BossNames.normalize("Alchemical Hydra"));
        assertEquals("Kraken", BossNames.normalize("Kraken"));
        assertEquals("Yama", BossNames.normalize("<col=ff0000>Yama</col>"));
    }

    @Test
    public void oneNameForBossesTheGameNamesTwoWays() {
        assertEquals("Royal Titans", BossNames.normalize("Branda the Fire Queen"));
        assertEquals("Royal Titans", BossNames.normalize("Royal Titan"));
        assertEquals("Corrupted Gauntlet", BossNames.normalize("Corrupted Hunllef"));
        assertEquals("The Gauntlet", BossNames.normalize("Crystalline Hunllef"));
        assertEquals("Grotesque Guardians", BossNames.normalize("Dusk"));
    }
}
