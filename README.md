# Archaeology

A Paper plugin that adds two things to brushing suspicious sand and gravel: buried ruins that an admin places, and small wild nests that appear on their own.

Needs Paper 26.1.2 or 26.2 and Java 25. PlaceholderAPI is optional and only used for season rules.

## Ruins

There are five fixed ruins, one per town defined in `config.yml`. An admin places one with `/ruin generate <town> [size] [seed]`. It's buried a few blocks under the ground and built from the town's own materials, then partly broken down so it looks old. Each town picks a shape (`standard`, `sunken`, `round-tower`, `two-styles`, `sparse`, `watchtower`, `well`, `cellar` or `graveyard`), a depth, how many suspicious blocks it holds, and how decayed it is.

- Every suspicious block rolls its contents when the ruin is placed, from the town's common, uncommon and rare lists. The seed only changes the layout, so no two ruins hold the same finds.
- Each town has one legendary find, in one block of one ruin, as long as it hasn't been found and isn't in another ruin.
- A few small signs can show above a buried ruin (a pillar, a boulder, a patch of different ground), so a careful player can tell something lies underneath. They're part of the ruin's saved snapshot, so `/ruin undo` puts the ground back exactly as it was.
- A town can also use a datapack loot table instead of the lists, with `loot-table`.
- Blocks are placed a few hundred per tick (`ruins.blocks-per-tick`), so a big ruin doesn't stall the server.

## Nests

Nests are small pockets of suspicious sand or gravel that appear without any admin work, in desert, badlands and beach biomes, and optionally in soil in warm open biomes (plains, savanna).

- A chunk gets a nest attempt the first time it loads (`nests.chunk-chance`), and more are placed over time in loaded chunks.
- Nests keep their distance from each other, from spawn, from ruins, from players and from anything built (planks, bricks, glass, chests, rails and so on), so one never turns up inside a base. There are caps per 512x512 region and per world. An untouched nest is put back to plain ground after 14 days.
- A nest can have a few small plants on the surface above it, such as a dead bush where nothing else grows.
- A nest block holds a common, uncommon or rare find, a seed or a pottery sherd for example. At most one nest in a region holds a sniffer egg at a time, so eggs stay slow to come by.
- A nest block can instead hold an Eggshell Fragment. It can't be grown or crafted, and the Pitcher Filter in [Thirst](https://github.com/itskorvael/Thirst) is recharged with it, so clean water keeps needing trips to nests. The item and its marker key must match Thirst's `filter.recharge` settings.
- Seasons: with PlaceholderAPI and a season plugin such as RealisticSeasons, nests are only laid in the seasons you allow (spring and summer by default), egg chances change by season, and unbrushed nests wash away in winter. Without the placeholder, nests behave the same all year.

### The Dowsing Rod

A crafted tool (two sticks and two copper ingots by default) that finds nests, never ruins. Right-click and you get a sound, particles and a short message that grow stronger the closer a nest is within `nests.rod.range` blocks. It never gives a direction or a distance. Each use costs one of its 30 uses, and the last breaks it. Using it needs `archaeology.rod.use`, which everyone has by default.

## Commands

| Command | What it does | Permission |
|---|---|---|
| `/ruin generate <town> [size] [seed]` | Place a ruin where you're standing | `archaeology.ruin.admin` (op) |
| `/ruin site`, `undo`, `list`, `tp`, `check`, `reload` | Outlying sites, undo, list, teleport, inspect, reload config | `archaeology.ruin.admin` |
| `/nests list`, `here`, `remove`, `replace`, `prune` | See and manage nests | `archaeology.nest.admin` (op) |
| `/nests rod [player]`, `/nests fragment [player] [amount]` | Give a Dowsing Rod or Eggshell Fragments | `archaeology.nest.admin` |
| `/nests reload` | Reload the config | `archaeology.nest.admin` |

## Configuration

Everything is in `config.yml`, with comments on each setting. Run `/ruin reload` or `/nests reload` after editing it. Changes to ruins only affect ruins placed afterwards.

The ruin towns, their materials, names, lore and loot lists are the part you'll want to replace with your own. Names and lore in the default config are plain text in an invented language.

## Building

You need Java 25. The default build targets Paper 26.2:

```bash
./gradlew build
```

For Paper 26.1.2:

```bash
./gradlew build -PmcVersion=26.1.2 -PpaperApi=26.1.2.build.74-stable -PapiVersion=26.1
```

Jars are written to `build/libs/`.

## Tests

`tests/run-probes.sh` builds the plugin with a probe, starts a scratch Paper server twice with a restart in between, and prints one PASS or FAIL line per check. It copies a Paper server folder you point it at (`PAPER_DIR=...`) and never touches the original. Use `MC=26.2` to test on 26.2 instead of the default 26.1.2. The probe drives the plugin without a real client, so anything about how it looks or sounds still has to be tried in game.

## Licence

All rights reserved. Archaeology is free to use: you can download it and run it on your own server, including one that takes donations. You can't redistribute it, publish modified versions or sell it. See [LICENSE](LICENSE) for the full terms.
