# RuneAlytics

A RuneLite plugin that tracks your loot, drops and XP while you play. Link your character to [RuneAlytics.com](https://runealytics.com) and your history is kept there permanently, with bank value, wealth graphs, achievements, leaderboards and clan pages.

**The loot and XP trackers work without an account.** Without a link, loot is saved on your computer per character, the XP tab covers your current session, and nothing about your character is sent to the website. If you link later, the loot saved so far is uploaded too.

---

## Features

### 🏆 Loot Tracking
- Automatically records every drop as you play
- Tracks loot from NPCs, bosses, clue scrolls, and skilling activities
- Configurable minimum loot value threshold to filter out junk drops
- Option to track all NPCs or limit tracking to specific sources

### ⚡ XP Tracker
- XP gained, XP per hour, time and XP to the next level, for every skill
- Leaves idle time out of XP per hour (can be switched off)
- With a linked character, your XP history builds up on RuneAlytics.com

### 📊 On RuneAlytics.com (linked characters)
- Full drop history, drop rates, dry streaks and kill counts
- Bank value and wealth over time
- Quest, achievement diary and combat achievement progress
- Slayer tasks, a live map of players who share their position, and clan pages
- News of friends you follow and clan members, shown in your chat box

---

## Setup

1. Install **RuneAlytics** from the RuneLite Plugin Hub. Loot and XP tracking start right away.
2. To keep your history on the website, create a free account at [RuneAlytics.com](https://runealytics.com).
3. There, go to **Account → Link RuneLite** to get a 6-character code.
4. Log in to the game, open the RuneAlytics panel, go to **Settings**, and enter the code.

Each character is linked separately. The plugin remembers them all and switches by itself.

---

## Configuration

The most used settings, by section:

| Setting | Default | What it does |
|---|---|---|
| Enable XP Tracking | On | Send XP gains of a linked character |
| Enable Bank Sync | On | Send your bank when you open it |
| Enable Achievement Sync | On | Send quest, diary and combat achievement progress |
| Share Slayer tasks | On | Send your current task and kills left |
| Share clan roster | On | Send your clan's name and member list |
| Minimum Loot Value | 0 | Ignore drops below this value |
| Sync to RuneAlytics | On | Send your loot |
| Track All NPCs | On | Off = bosses only |
| Track Pickpocketing | On | Include thieving loot |
| Enable XP Tracker | On | The XP tab |
| Ignore AFK Gaps | On | Leave idle time out of XP per hour |
| Auto-sync XP Sessions | On | Send your XP session every minute |
| Bank Visibility | Private | Who can see your bank, inventory and gear on the website |
| Online Status | Public | Who can see that you are online and where you are |
| Friends & Clan News | On | Which news appears in your chat box |
| Take Screenshots | Off | Save pictures of drops (10M and up, you can go down to 100K), pets, new collection log items and levels (99, you can choose lower) on your profile |
| Sync Timeout | 30 s | How long to wait for the website |

"Auth Token" is filled in by the plugin when you link a character. Treat it like a password.

---

## Privacy

> ⚠️ **For linked characters, this plugin sends data to a third-party server:** `https://runealytics.com`.
> As with any website, the server also sees your IP address.

**A character that isn't linked:** no gameplay data is sent.

**A linked character** sends:

| What | When | Switch it off |
|---|---|---|
| Your character name | with everything below | don't link |
| **Loot**: source, items, amounts, values, world and position | after a kill or reward | Sync to RuneAlytics |
| **Finished kills, raids and laps**: kill count, time, personal best, mode and team size from the game's own messages | when you finish one | Sync to RuneAlytics |
| **XP**: skill, amount, game mode and position | up to every 30 seconds while you gain XP | Enable XP Tracking |
| **XP session**: totals and XP per hour | every minute, and at logout | Auto-sync XP Sessions |
| **Bank**, with inventory and worn gear | when you open your bank | Enable Bank Sync |
| **Online status, world and map position** | every 20 seconds while playing | Online Status: Private sends a made-up position instead |
| **Inventory and worn gear** | every 20 seconds while playing | can't be switched off; Bank Visibility decides who sees them |
| **Friends list and ignore list** (names) | every 20 seconds while playing | can't be switched off; used to decide who may see you |
| **Days of membership left** | every 20 seconds while playing | can't be switched off |
| **Clan**: name, your rank, and members' names, ranks and join dates | when it changes, and every few hours | Share clan roster |
| **Quests, diaries and combat achievements** | when they change | Enable Achievement Sync |
| **Slayer task** and kills left | when it changes | Share Slayer tasks |
| **Screenshots** of drops, pets, new collection log items and levels | when one happens, only if you turn it on; never in the Wilderness, in other places where players can attack you, or with your bank open | Take Screenshots (off by default) |
| Your visibility and news settings | when they change, and at login | – |

**Never sent:** your password, bank PIN, payment details, player chat, or raid teammates' names.

**If you turn on screenshots:** a picture shows what is on your screen, so names and overhead text of players near you can be in it. The chat box and private messages are painted over first, unless you turn off "Hide Chat". Only you can see the pictures on RuneAlytics.com until you share them there.

**Who can see it**

- **Bank Visibility** starts at **Private**. To open your bank to everyone, you also have to choose Public on RuneAlytics.com, so it can't happen by accident.
- **Online Status** starts at **Public**. The plugin reminds you, also when you enter the Wilderness. Choose Friends or Private in the panel's Settings tab.

If the website can't be reached, loot stays on your computer until it can. The last hour or so of unsent XP is kept while RuneLite stays open.

All data is processed under the [RuneAlytics Privacy Policy](https://runealytics.com/privacy).

---

## Friends & clan news

For linked characters, the plugin asks for news of players you follow and clan members, and shows it in your chat box.
The "Friends & Clan News" settings choose what you see. They are shared with your notification settings on RuneAlytics.com: change them in either place.
The website only returns what each player shares: by default with their clan and friends who follow them.

Everything is sent from the plugin's own background threads, so a slow website doesn't hold up the game or other plugins.

---

## Troubleshooting

**The panel says "Not linked"**  
→ The trackers still work. To keep your history on the website, get a new code under Account → Link RuneLite and enter it in the panel's Settings tab.

**Bank not syncing**  
→ Link your character, check that "Enable Bank Sync" is on, and open your bank in the game.

**Loot not appearing on the website**  
→ Link your character and check that "Sync to RuneAlytics" is on. Drops can take a few seconds to appear.

**Raid, clue or chest loot missing (monsters and bosses are fine)**  
→ Keep RuneLite's own "Loot Tracker" plugin switched on. RuneAlytics uses it to recognise chests, caskets and other rewards; with it off, only the main raid chests, Barrows, Moons, Colosseum and clue caskets are read.

**DiskLruCache warnings in the console**  
→ These are harmless warnings from a corrupted RuneLite HTTP cache file. Delete the folder at `%USERPROFILE%\.runelite\cache\okhttp` and restart RuneLite to clear them permanently.

---

## Support

- Website: [runealytics.com](https://runealytics.com)
- Issues & feature requests: [GitHub Issues](https://github.com/RuneAlytics/runealytics-plugin/issues)

---

## License

BSD 2-Clause License — see [LICENSE](LICENSE) for details.