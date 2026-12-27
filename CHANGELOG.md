## 2026.52.2 - 2026-12-26

With RoyalSkyblock, personal bests, stats and past contests now belong to the profile, like rewards and medals. Without RoyalSkyblock, contests work as before.

### Before you update
- **Back up `plugins/RoyalContests/` and your database first.** The first start adds new tables and a column. Without RoyalSkyblock you can still go back to 2026.52.1. With RoyalSkyblock, restore your backup to go back.
- Servers that share one database have to be stopped and updated together. On MySQL, the database user needs the rights `CREATE`, `ALTER` and `DROP`.
- **With RoyalSkyblock you need RoyalSkyblock 2026.52.2 or newer**, best 2026.52.4. With an older one, scores, rewards and medals stay closed, and the console says why.
- No new settings. `messages.yml` is not changed, so the help of `/royalcontests` does not list the new commands on existing servers. They work anyway.

**If you already use RoyalSkyblock:** rewards and medals stay on their profiles. Everything that was stored per player, such as personal bests and stats, moves once to the oldest profile the player owns that isn't Ironman. This happens by itself when they join.

**If you add RoyalSkyblock later:** rewards, medals and records from before move the same way.

- These old things never go onto an Ironman profile. Players who only have Ironman profiles get a message, and their things wait until they have another profile.
- A copy is made before the first move: `data.db.before-profiles`, or tables ending in `_before_profiles` on MySQL.
- On MySQL the move starts five minutes after the first start. Until then, players with old data can't score or claim. If some of your servers on that database don't have RoyalSkyblock, start those first.
- Sometimes nothing moves by itself, for example when a server without RoyalSkyblock used the same database in the last 30 days. The console then says so. `/royalcontests old-data` lists the players, and `/royalcontests old-data <player>` moves one.

**If you removed RoyalSkyblock, or remove it one day:** when RoyalSkyblock is missing on a server that used it, scores, rewards and medals stay closed. If you removed it earlier and its folder is still in `plugins`, this can also happen right after this update.

- If it is gone for good, run `/royalcontests skyblock-removed confirm` and restart. This counts for all Royal plugins on that server. Then every player has one set again.
- **Only confirm when no server on that database runs RoyalSkyblock any more.**
- What players had on profiles stays stored. `/royalcontests hand-back <player>` lists the profiles, and `/royalcontests hand-back <player> <profile>` gives one back.

### Features
- With RoyalSkyblock, `/contests` shows the stats, personal bests and past contests of the profile the player is on. The all-time leaderboards show each player once, with their best profile.
- When a player leaves a coop and gets their things on their own profile, their records go along. With `settlement: forfeit` in RoyalSkyblock they don't, and nobody else gets them.
- With EconGuard 2026.52.2, the coins from rewards are reported with the profile. EconGuard stays optional.
- For developers: `RoyalContestsApi.profile(uuid)`, and the profile of each player in `ContestEndEvent`.

### Fixes
- Rewards and medals are handled more safely when a player switches profile, leaves a coop, or the database is away for a moment.

### Not tested
- MariaDB. RoyalSkyblock profiles were tested on SQLite and MySQL 8.4.
- The automatic move of old data on a live server with MySQL. It was tested with SQLite.

## 2026.52.1 - 2026-12-25

### Before you update
- Back up `plugins/RoyalContests/` first.
- New settings are now added to your `config.yml` at startup, with their comments. Your own lines are not changed, and the old file is kept as `config.yml.bak-<date>`. Lines you removed under `sounds` are not added, so those sounds stay silent. The other files are never added to.
- With `scoring.mode: drops`, crops that go straight into the inventory or a sack now count. Scores can be higher than before, so check `contest.minimum-score` and your brackets. The other modes score as before.
- Your database only changes when you turn on `network.shared-contests`. It then gets five new tables that start with `shared_`.

### Features
- One contest on several servers (`network.shared-contests`), with one leaderboard and one set of rewards. Off by default.
- To use it, set `storage.type: mysql` with the same database on every server, put 2026.52.1 on all of them, turn the setting on and restart each one. If you use RoyalMayors or RoyalSkyblock, every one of these servers needs it, and they have to share its data too.
- A contest that is running when you turn sharing on is ended at that restart, as `contest.on-shutdown` says.
- Give those servers the same `crops.yml`, `events.yml`, `brackets.yml` and `shop.yml`, and the same schedule, contest, scoring and requirement settings. Only `contest.worlds` may differ. The console says when another server has different files.
- Players keep their crop and score when they change servers, and claim a reward on whichever server they are. The commands in your rewards have to work on all of them.
- `/royalcontests` works on the shared contest from any server. If a server stops, the contest goes on elsewhere.
- Run `/royalcontests stop` before you turn sharing off again. A contest that is still open then waits, unpaid, until you turn it back on.
- RoyalGarden does not support several servers yet.
- For developers: `RoyalContestsApi.isShared()`. With shared contests, the start and end events fire on every server.

### Fixes
- Drops mode counts crops that another plugin picks up, such as RoyalSacks or Telekinesis.
- Drops mode also counts again when eco, EcoEnchants and RoyalSacks are installed together.

### Not tested
- Shared contests on MariaDB. They were tested on MySQL 8.4.
- Shared contests where players also move their RoyalSkyblock profile between servers.

## 2026.52.0 - 2026-12-24

### Before you update
- Back up `plugins/RoyalContests/` first.
- A YAML error in `config.yml`, `crops.yml`, `events.yml`, `brackets.yml` or `shop.yml` stops the plugin at startup, and the console names the file and line.
- With RoyalSkyblock, a reward is claimed on the profile that earned it, and a player competes on one profile per contest.
- An existing `brackets.yml` gives no medals until you add `medals:` to its brackets, and an existing `messages.yml` doesn't show the next bracket until you add `%next%` to `display-playing`. The medal shop is off until `enabled: true` in `shop.yml`.
- With placeholder scoring, a gain only counts right after the player breaks a crop of that contest. Gains from anything else no longer count.
- New settings are not written into an existing `config.yml`. Copy the ones you want from the default file in the jar.

### Features
- Medals and a medal shop.
- Live standings (`/contests live`), history (`/contests history`) and how far the next bracket is.
- Staff tools to skip a contest, correct a score, disqualify a player, and restore or settle rewards.
- RoyalMayors perks for more contests, more medals and wider brackets.
- Reminders for waiting rewards, and a check for free inventory slots. Off by default.
- Coins paid by rewards are reported to EconGuard when it is installed.
- Events and an API for other plugins.

### Fixes
- A running contest survives reloads and crashes and carries on with its scores.
- Results and rewards are kept when the database is down or a claim is interrupted.
- Every scheduled contest runs, also back to back.
- Placeholder scores are counted more reliably.

## 2026.50.0 - 2026-12-10

### Fixes
- keep top brackets for contests big enough, and add a schedule time zone (#13) (`2992bbf`)
- keep the last good config when a file has a YAML error on reload (#12) (`a04a20c`)
- undo a reward claim when none of its commands can run (#11) (`7002dc3`)
- forget refusal notices on quit and name leaders on the server thread (`2628570`)
- parse entry requirements once and reuse a failed check for a few seconds (`83927db`)
- record a finished contest in one transaction and open SQLite in WAL mode (`6ffedfc`)
- index the leaderboard query (`8c4a88a`)
- remember which worlds a contest counts in instead of compiling regexes (`95a3b7a`)
- read a chunk's placed-crop marks once per break, and skip untracked growth (`3ff0198`)

## 2026.41.1 - 2026-10-11

### Features
- leave RoyalRegen zone harvests out of contest scores (`0699a65`)

## 2026.41.0 - 2026-10-10

### Features
- add an optional command button to the contests hub (`ad3cc9e`)

### Fixes
- treat an unresolved scoring placeholder as no reading (`8a344f7`)

### Refactors
- read the missing menu item text from config (`2fac335`)
- read all player-facing text from config (`4215172`)

### Documentation
- add AGENTS.md with the suite's development standards (`ee2d855`)

## 2026.39.0 — 2026-09-26

### 🐛 Fixes
- correct EcoSkills placeholder from ecoskills_farming_level to ecoskills_farming (`7bb1257`)

### ♻️ Refactors
- rewrite JacobsContest as RoyalContests for the Royal suite (`bc25d43`)

### 🔧 Other
- Add MEMORY.md with project context and status (`501f94c`)
- v1.1.0: MySQL storage support with HikariCP connection pooling (`08f2712`)
- Pluggable scoring modes - AURORA_COLLECTIONS, PLACEHOLDER, DROPS, BLOCK_BREAK. Works standalone or with any plugin. (`ee76719`)
- AuroraCollections-based scoring - snapshot on lock-in, compare throughout contest. Bulletproof with all plugins. (`b9516c1`)
- Hybrid scoring - baseline from getDrops() + upgrade from BlockDropItemEvent, handles virtual bags (`5a5a632`)
- Two-phase drop scoring - captures real drops after all Eco plugins modify them (`88f0e9a`)
- Fix scoring - use block.getDrops() instead of BlockDropItemEvent for reliable drop counting (`5bdd114`)
- Claim All button in rewards menu (`471941c`)
- SQLite storage, player stats + personal bests, pending claim-based rewards, GUI menus (/contests) (`c06007b`)
- Split config into config.yml, lang.yml, brackets.yml, events.yml (`ecad447`)
- Skill requirements, minimum score threshold, auto-rotation with break periods (`c4e91f3`)
- Drop-based scoring - works with Eco enchants, pets, reforges, talismans + configurable point values (`ce83ccf`)
- full plugin build (`edacc9f`)
- Initial spec (`1ffa700`)

