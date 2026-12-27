# RoyalContests

Jacob's-style farming contests for the Royal suite. This replaces **JacobsContest** and carries its
data over.

Contests run on a schedule, in the worlds you choose (every RoyalGarden Garden by default), about a
few crops at a time. Each crop is ranked on its own. You reach a bracket by percentile *or* by place,
and rewards wait in `/contests` until you claim them. Every value is in a YAML file.

Targets the same stack as the rest of the suite: **Paper 26.2**, **Java 25**, optional PlaceholderAPI.

## Building

```
mvn clean package      # -> target/RoyalContests.jar
```

CI builds every push (`.github/workflows/build.yml`).

## Files

| File | What it holds |
|---|---|
| `config.yml` | schedule, contest rules, scoring mode, requirements, display, sounds, storage, network |
| `crops.yml` | what counts as each crop: blocks, drops, collection id, points, ripeness and placement rules |
| `events.yml` | the kinds of contest: crops (or N random of them), duration, countdown, worlds, rotation |
| `brackets.yml` | reward brackets, best first: top-percent / top-positions, commands, messages |
| `shop.yml` | what medals buy; off until `enabled: true` |
| `messages.yml` | every player-facing line |
| `menus.yml` | every menu item, title and slot |

`/royalcontests reload` re-reads them all, and lists settings that don't do what they say (a typo in
`schedule.mode`, a requirement without a number). A contest already running keeps the rules, crops and
brackets it started with. A file with a YAML error is not reloaded; its last good copy stays in use.

At startup a YAML error in `config.yml`, `crops.yml`, `events.yml`, `brackets.yml` or `shop.yml` stops the plugin,
so it never opens the wrong database or pays default rewards. The console names the file and line. The
two text files fall back to the shipped text instead.

New settings are added to `config.yml` at startup after an update, with their comments. Your own lines are not changed,
and the file from before is kept next to it as `config.yml.bak-<date>`. The other files are never added to.

## How it works

**Schedule.** `interval` runs contests on the clock (every `schedule.interval`, shifted by `offset`).
Each slot's event and crops are fixed by the slot number, so the calendar is exact and restarts change
nothing. A slot can start up to a minute late (after a restart, or when the contest before it ends just
as it is due); one missed by more, such as during a longer contest, is skipped and left out of the
calendar. `break` waits `schedule.break` after each contest instead. `manual` only runs contests when
an admin starts one. Menus show times in `schedule.timezone` when it is set.

**What counts.** A block counts only if a contest is running in a contest world, the block is one of
that contest's crops, it is fully grown (for crops with an age), no player placed it (for crops
marked `natural-only`), the player isn't in creative, and it isn't inside a RoyalRegen zone (set
`scoring.count-regen-zones: true` to count those). Sugar cane and cactus count the whole
column that falls, without the blocks a player placed. Placed blocks are tracked per chunk and follow pistons.

**Scoring modes.** `blocks`: points per block. `drops`: crop items the block drops, so Fortune
counts. Drops that a plugin puts straight into the inventory or a sack (auto-pickup, telekinesis) count too; so do those of a plugin that switches a
block's drops off, since the two look the same. `placeholder`: how much a collection placeholder (AuroraCollections, EcoCollections…) grows
while the contest runs. A gain counts only within about two seconds of a break that counts itself, so
farming elsewhere adds nothing. A reading adds only what it rose above the highest one so far, and a
RoyalSkyblock profile switch starts a new baseline, so switching to a richer profile adds nothing and
switching to a poorer one takes nothing away. `scoring.max-placeholder-gain` can also leave out any single jump that
is too big to be farming.

**Lock-in.** With `contest.lock-in`, your first scoring crop is the only one you compete in, as on
Hypixel. Without it, you compete in every crop you farm, each ranked separately.

**Brackets.** Each crop is ranked among players who reached `contest.minimum-score`. Tied scores
share a place. You get the first bracket in `brackets.yml` you reach, by `top-percent` or
`top-positions`. "#3/20" is always out of the ranked players.

**Rewards.** A reward is saved with its commands already filled in, all but the player's name. Claiming is atomic in the
database, so a reward pays out once however fast someone clicks. `rewards.auto-claim` gives rewards
straight away to players who are online when the contest ends.

A claim that doesn't finish is put back: the player left before the database answered, the server
stopped first, or none of the reward's commands exist. After a claim the player is saved straight away,
through RoyalSkyblock too when it is installed. If the server crashes in the moment between taking a
reward and running its commands, the reward is listed in the console at the next start and in
`/royalcontests rewards stuck`; check whether the player got it, then `rewards restore <id>` or
`rewards paid <id>`.

If the database refuses a finished contest's results (it is down, say), they are tried again three
times, then kept in `plugins/RoyalContests/unsaved-results/` and saved at the next start. Nobody's
results or rewards are thrown away.

`rewards.remind-on-join` tells players who join that rewards are waiting. `rewards.free-slots` asks for that
many empty inventory slots before a claim. Both are off by default.

**Medals.** A bracket with `medals:` adds gold, silver and bronze medals when its reward is claimed. They are
stored in the database, per RoyalSkyblock profile, and are spent in the medal shop (`shop.yml`) or in other
plugins. Taking the medals and storing the purchase is one step, so a crash can't lose either; a purchase
that can't be handed over waits in `/contests claim`. An existing `brackets.yml` gives no medals until you
add them.

**Next bracket.** The boss bar shows how many more points the next better bracket takes (`%next%` in
`messages.yml`, `display-playing`; add it by hand to an existing file). It is the score of the last player
now in that bracket, so it moves as others score.

**History.** `/contests history` lists a player's latest results. `history.keep-days` drops old ones.

**RoyalSkyblock.** Without it every player has one set of rewards, medals and records. With it, everything goes by the
profile a player is on; see [With RoyalSkyblock](#with-royalskyblock).

**RoyalMayors.** Three perks of a sitting mayor change contests. Without RoyalMayors, or without such a perk,
nothing changes, and they never make anything less (values run from 1 to 10):

| Key | What it multiplies |
|---|---|
| `contest_frequency` | the number of contests, rounded to a whole number. In `interval` mode the extra ones go evenly between the scheduled ones, which keep their times, events and crops; there are never more than fit with the longest event and its countdown. In `break` mode the break gets shorter. |
| `contest_medals` | the medals of every bracket, rounded |
| `contest_brackets` | the `top-percent` of every bracket, up to 100 |

A contest keeps the medals and brackets that applied when it was announced. The calendar counts on the
current mayor.

**EconGuard.** Optional. When [EconGuard](https://github.com/RoyalMCPlugins/EconGuard) and a Vault economy are
installed, the coins a claimed reward pays are reported to it as income, with the player's RoyalSkyblock profile: `contests/reward` for brackets and
`contests/medal-shop` for medal shop purchases. The amount is what the player's Vault balance gained while the
reward's commands ran, so nothing has to be configured. Items, other currencies and commands that pay later are
not reported. Without EconGuard nothing changes.

**Crashes.** The running contest is saved to `running-contest.yml` every 30 seconds. After a crash it
carries on with those scores, or is paid out (or dropped, per `contest.on-shutdown`) if its time is over.

## With RoyalSkyblock

There is nothing to set up. Without RoyalSkyblock nothing here applies. With RoyalSkyblock 2026.52.2 or newer:

- Rewards, medals, shop limits, personal bests and past contests belong to the profile they were earned on. A reward can
  only be claimed there; `/contests` lists the others with the profile to switch to.
- A player competes on one profile per contest: farming on another doesn't add to the score.
- The all-time leaderboards show each player once, with the best of their profiles.
- When a coop member leaves, their rewards and medals follow the coop's rules: they move to the profile that is paid out,
  or to the member who claims the forfeit. Their records go along when their things move to their own profile, and that
  also holds for a contest still running at that moment. With `settlement: forfeit` in RoyalSkyblock the records don't go
  along, and nobody else gets them.
- A deleted profile takes its unclaimed rewards, medals and records along. `/royalcontests rewards restore <id>` gives a reward
  back, on whichever profile the player is; the console names the ids.
- **While RoyalSkyblock is switched off, missing or too old, scores, rewards and medals are closed.** Nobody can tell then
  which profile a player is on. Contests still run on schedule, and the console says what is wrong.

**Adding RoyalSkyblock to a running server.** Rewards, medals and records from before go to the oldest profile each player
owns that isn't Ironman, when they next join (with MySQL not in the first five minutes after RoyalContests first uses the
database with this version or a newer one; until then those players can't score or claim). A player with nothing but Ironman profiles keeps them waiting until they make
another one. `/royalcontests old-data` lists who still has some. A copy of the database (SQLite) or of the changed tables
(MySQL; past contests only get their profile filled in and are not copied) is made before the first move. A server that already had RoyalSkyblock does the same with the records it kept per
player before this update. If a server without RoyalSkyblock used the same MySQL database in the last 30 days, nothing is
moved by itself: the console says so, and staff move each player's with `/royalcontests old-data <player>`. A contest that was running when the server stopped is ended instead of going on.

**Removing RoyalSkyblock for good.** Everything stays closed until you confirm it with
`/royalcontests skyblock-removed confirm` and restart. This counts for all Royal plugins of the server. What players had on
profiles stays stored and hidden; `/royalcontests hand-back <player> <profile>` gives it back. **Only confirm when no
server on that database runs RoyalSkyblock any more.**

Servers that share a MySQL database have to be stopped and updated together.

## One contest on several servers

Off by default. To let the servers of a network compete in the same contest, with one leaderboard and one set
of rewards:

1. Set `storage.type: mysql` on every server, all with the same database.
2. Give them the same `crops.yml`, `events.yml`, `brackets.yml` and `shop.yml`, and the same `schedule`,
   `contest`, `scoring` and `requirements` settings in `config.yml`. Only `contest.worlds` can differ. If you use RoyalMayors
   or RoyalSkyblock, all of them need it, sharing its data too.
3. Set `network.shared-contests: true` on each and restart it.

Whichever server is first starts and ends each contest; no server is special, and any of them can be off. The
servers hear of each other's scores within a second or two. Players keep their entry, crop and score when they
switch servers. `/royalcontests` works on the shared contest from any server.

- A server that stops leaves its scores behind and the contest goes on elsewhere. If all of them are off when it
  ends, the first one back pays it out (or drops it with `contest.on-shutdown: cancel`).
- When time is up, the results wait for every server to send its last scores: usually a second or two, and
  twenty when one crashed or lost its connection. If the database is away, scores are kept and sent once it is
  back, and the twenty seconds only start then. A server that still doesn't answer loses what it could not send.
- If the results can't be stored, the servers keep trying, and no other contest starts until it works or staff run
  `/royalcontests cancel`.
- With placeholder scoring, gains in the first five seconds after joining a server don't count.
- A reward is claimed once, on whichever server the player is, so its commands have to work on all of them.
- The console says when another server has different files.

A contest that was running on a single server when you switch this on is ended at the restart, as
`contest.on-shutdown` says. Turning it off again gives each server its own contests; results, medals and rewards
stay. Run `/royalcontests stop` first: a contest still open then waits, unpaid, until you switch it on again.

## Commands and permissions

| Command | Permission | |
|---|---|---|
| `/contests [claim\|stats\|history\|calendar\|top\|live\|shop]` | `royalcontests.menu` (everyone) | hub, rewards, stats, past contests, calendar, leaderboards, live standings, medal shop |
| `/royalcontests start [event] [now]` | `royalcontests.admin` (op) | start now; `now` skips the countdown |
| `/royalcontests stop` / `cancel` | admin | end and pay out / drop with no results |
| `/royalcontests status` / `calendar` / `reload` | admin | |
| `/royalcontests skip` | admin | leave out the next scheduled contest |
| `/royalcontests disqualify <player>` | admin | out of this contest, scores included; again to let them back in |
| `/royalcontests score <player> set\|add <points> [crop]` | admin | correct a score in this contest |
| `/royalcontests medals <player> [give\|take <medal> <amount>]` | admin | see or change an online player's medals |
| `/royalcontests rewards list <player>` / `reissue <id>` | admin | a player's last ten rewards; give a claimed one once more |
| `/royalcontests rewards stuck` / `restore <id>` / `paid <id>` | admin | settle rewards a crash cut off mid-claim |
| `/royalcontests old-data [player]` | admin | who still has things from before RoyalSkyblock; with a name, move theirs to a profile |
| `/royalcontests skyblock-removed [confirm]` | admin | RoyalSkyblock was removed for good (see [With RoyalSkyblock](#with-royalskyblock)) |
| `/royalcontests hand-back <player> [profile]` | admin | after that, give a player what they had on a profile |

`/jacobscontest` and `/jc` still work as aliases.

## Placeholders

`%royalcontests_<x>%`, also answered as `%jacobscontest_<x>%` for old scoreboards:

`active`, `state`, `event`, `crops`, `time_left`, `crop`, `score`, `position`, `participants`,
`bracket`, `next_event`, `next_crops`, `next_in`, `unclaimed`, `pb_<crop>`, `total_<crop>`,
`contests_<crop>`, `best_bracket_<crop>`, `top_<crop>_<n>_name`, `top_<crop>_<n>_score`, `next_bracket`, `next_bracket_score`, `next_bracket_missing`,
`live_<crop>_<n>_name`, `live_<crop>_<n>_score`, `medals_gold`, `medals_silver`, `medals_bronze`.

## For other plugins

In `com.mystipixel.royalcontests.api`; use everything on the main thread.

- `ContestStartEvent`: a contest began.
- `ContestScoreEvent`: a player is about to score. Cancel it, or change the points for a booster.
- `ContestEndEvent`: a contest ended, with every player's score, place, bracket and RoyalSkyblock profile.
- `RoyalContestsApi`: `isRunning()`, `runningCrops()`, `score(uuid)`, `profile(uuid)` (the one they compete on), `medals(uuid, "gold")`, and
  `takeMedals` / `giveMedals(uuid, gold, silver, bronze)`, whose future says whether it was done.

With `network.shared-contests` the start and end events fire on every server, with the same contest id and results.
If your plugin pays for a result, do it only for players online on its server, or once per contest id
(`RoyalContestsApi.isShared()` tells).

## Coming from JacobsContest

- On first start, `plugins/JacobsContest/data.db` is **copied** to `plugins/RoyalContests/`. The
  tables are shared, so stats and unclaimed rewards carry over. For MySQL, point `storage.mysql` at
  the same database.
- The config files have a new layout and are **not** migrated. The shipped ones reproduce the old
  events and bracket rewards. Brackets are now lowercase ids with `top-percent`, plus the new
  `top-positions`.
- Remove JacobsContest before installing, or both will run contests.
