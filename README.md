# Trails

Trails turns frequently walked blocks into configurable paths and can apply a gradual speed bonus on those paths.
This repository is the owner-maintained Kotlin rewrite used by the RusCrafting survival server and published through
the existing Trails Spigot resource.

## Compatibility

- Paper/Purpur 1.21.11
- Java 25
- Existing Trails 1.9 `config.yml`, `players.yml`, and locale files
- Optional CoreProtect and PlaceholderAPI integrations

Claim plugins are supported through cancellable Bukkit events instead of private or reflection-based APIs.

## Configuration

Trails 2.3 uses three versioned operator files:

- `config.yml` contains gameplay, world, storage, command, and integration settings.
- `trails.yml` contains structured, weighted trail definitions and their stages.
- `roads.yml` contains the opt-in Roads safety limits, world allowlist, weighted palettes, periodic forms, and profiles.

Every duration and percentage states its unit in the key. Trail IDs such as `DirtPath` are persisted in the owning
chunk and should not be renamed casually.

When a 1.9 `config.yml` is detected, Trails validates it completely, writes `config.v1.backup.yml`, generates the
current files through temporary files, validates the generated result, and replaces `config.yml` last. Schema v2 is
likewise migrated to the current schema with `config.v2.backup.yml`; obsolete plugin-specific adapter settings are intentionally
dropped. For versioned current-generation configs, missing bundled keys and definitions in `config.yml`, `trails.yml`,
and `roads.yml` are merged forward once without overwriting operator values or removing unknown keys. A failed
migration leaves the old file untouched. `players.yml` is never rewritten by the config migrator.
Legacy per-block `trails:w` / `trails:n` data is intentionally not read or migrated; Trails 2.3 starts block progress
in a compact checksum-protected chunk-PDC v1 store.

Bundled locales use MiniMessage. Existing locale files without a `format` key continue to use legacy ampersand
colors and inherit missing bundled messages without being overwritten. Dynamic values such as player names are
inserted as non-parsing placeholders.

Useful operator commands:

- `/trails admin` shows trail and road availability and permitted maintenance commands to online players with `trails.admin` and the local console.
- `/trails debug` prints a read-only snapshot of storage queues, movement, decay and road activity in the local server console only. It never loads chunks or scans worlds.
- `/trails qa` keeps the `trails.debug` permission for the explicit inspection and test operations below.
- `/trails reload` validates and atomically applies both configuration files.
- `/trails validate` validates files on disk without applying them.
- `/trails status` shows schema versions, world scope, loaded definitions, and integration state.
- `/trails give inspect [player]` gives the tagged inspection stick.
- `/trails give advance [player]` gives the tagged trail-advance shovel.
- `/trails qa inspect [world x y z]` prints stable trail, biome, stage, progress, and decay-edge fields.
- `/trails qa pulse <count> [player]` applies 1–100 real movement samples through the target player's normal gates.
- `/trails qa decay [world x y z]` exercises one protected natural-decay step.
- `/trails qa stats` prints stable loaded-chunk, stage, decay-cycle, protection-veto, and movement-cost counters.
- `/trails build list [profile]` shows localized descriptions for all road profiles or one selected profile.
- `/trails build start <profile> [player]` starts a client-only road preview while the player walks.
- `/trails build commit [player]`, `cancel`, `status`, and `undo` manage the bounded road plan.

Giving tools requires `trails.tools.give` (operator by default). Only items issued by Trails carry the required
persistent tag and activate the listeners, so ordinary sticks and shovels are ignored. Tagged tools can be used by
players with `trails.info-tool` or `trails.trail-tool`; both are granted by default, while protection checks remain
active for the advance tool.

Natural trails can be scoped to worlds and biomes. The bundled catalog includes meadow, forest, mossy, snow, desert,
beach, badlands, mushroom, generic sand, and rocky variants plus a universal fallback, while a persisted trail
identity always wins over later environment selection. Configurable 25/50/75% milestones emit a few player-only block particles, and a quiet gravel step marks a
stage transition without sending chat. The inspection tool shows a compact localized action bar; sneak while using it
for detailed chat output. Fully worn routes can add one protected shoulder on each side after sustained terminal-stage
traffic, but never spread beyond three blocks. Decay waits for a long inactivity window, starts conservatively after a
restart, and prefers route ends before falling back to closed routes.

Forward wear and widening remove short grass and ferns above the changed ground without drops. Tall grass and
large ferns are cleared as a complete matching pair. Each cleared block receives the same protection checks as the
ground, and a veto preserves the whole transition. Flowers, crops and other plants are retained; step counters and
natural decay do not clear vegetation.

Before a player-caused material transition, Trails fires a cancellable `EntityChangeBlockEvent` with the exact target
material. By default it follows with a compatibility `BlockPlaceEvent` for claim plugins that only guard conventional
building; this probe can be disabled under `integrations.protection-events` if a server has an incompatible observer.
Cancellation (or `BlockPlaceEvent.canBuild() == false`) vetoes the transition without a hard dependency. Natural
decay uses `BlockFadeEvent`. Ordinary step-counter increments do not emit world-change events.

Roads are disabled by default. `trails.roads.use` grants a player access to their own road session, while
`trails.roads.manage` remains operator-only and additionally permits targeting another player. Operators also receive
`trails.roads.bypass-protection`, which skips only external claim-plugin probes for road commit and undo; Trails'
block-entity, ore, liquid, unbreakable, and protected-material rules still apply. A fake-block preview is sent
only to the builder and never changes server blocks. Its default budget is 2048 blocks for 10 minutes. Starting a
preview emits one compact apply instruction. Materials without a full-cube collision shape, such as `DIRT_PATH`,
stairs, slabs, fences, and lanterns, are represented by full-height yellow concrete so fake collision cannot trap the
client; commit still places the selected real block data.

Movement samples up to the configured segment distance are connected continuously over the nearest safe surface.
The complete route is rebuilt as one plan, so a later turn removes obsolete cross-sections instead of accumulating
crosses and stair clusters. Bounded Ramer-Douglas-Peucker smoothing removes small steering noise; configure it with
`movement.smoothing.enabled` and `movement.smoothing.tolerance-blocks`, or set the tolerance to `0.0` for the exact
captured centerline. `movement.smoothing.max-grade-run-blocks` also flattens short one-block-high plateaus and
depressions that would otherwise create two nearby transition rows; set it to `0` to preserve them. The effective
tolerance never exceeds half the profile width, so every captured point remains
inside the road; one-block profiles therefore stay exact. Preview updates are coalesced to the road manager tick and
sent as a client-only diff. Flying is captured by default when terrain is within the configured search depth. A
longer jump still paints only its landing
row instead of silently losing the road or rasterizing the gap; teleports cancel the session. `safe-solid` replacement
accepts ordinary solid terrain, including stone, while always excluding block entities, ores, liquids, waterlogged
blocks, unbreakable and technical blocks, plus the configurable protected list. The legacy explicit allowlist mode
remains available. Gentle cross-slopes are graded to one row height, filling supported one-block depressions and
excavating only ordinary replaceable terrain. `limits.max-cross-slope-blocks` bounds that work and prevents wide
profiles from painting detached outer strips on cliffs. Short bounded one-block height spikes or depressions are
flattened, while sustained rises still receive transitions. `clearance.height-blocks` and the strict `clearance.materials`
allowlist remove harmless plants and snow from the walking space; preview, protection checks, compensation, rollback,
and undo cover those removals exactly. A replaceable bottom slab sitting on the current terrain grade is also cleared
instead of being mistaken for a full-block rise; top/double slabs, waterlogged blocks, and protected materials still
block or establish the road grade normally.

Each lane and height transition accepts either one material or a weighted map whose integer percentages total 100,
for example `{COBBLESTONE: 70, MOSSY_COBBLESTONE: 30}`. Surface materials are selected per road cell, while one
transition material is selected for the complete cross-road row so contrasting stairs cannot appear as isolated
teeth. The selection is stable for the lifetime of one preview.
One-block height changes can use bottom slabs or direction-aware bottom stairs; every stair in a cross-road transition
row shares the road segment heading and faces toward the higher end. Lane-local movement at corners cannot rotate a
whole row sideways, including when the route is captured while moving backwards. A height transition is emitted only when the centerline changes height and a lane follows the same step,
which prevents isolated side slopes from producing sideways stair tangles. Periodic forms are reusable rotated
structures with forward, lateral, and vertical offsets. Their interval, side alternation, placements, and weighted
materials are configurable. The bundled `lantern_lane` profile places an alternating cobblestone-wall, fence, and
lantern post every 12 blocks. The bundled catalog now contains 29 profiles. Eight `-big` profiles are seven blocks
wide and add paired lanterns or beacons to royal, forest, harbor, sandstone, Nether, frozen, prismarine, and tuff
themes. Forms must remain outside road lanes
and are skipped as a whole if any target is occupied, lacks solid support, intersects any current or later road column, or the
complete form would exceed the preview limit.

Commit reloads already-previewed generated chunks within a fixed resource bound, rebuilds the plan from current world
state, and then rechecks exact block snapshots, surface safety, headroom, form space, and protection events before
applying the whole plan on the server thread. This accepts ordinary edits and chunk unloads that happened during the
preview without overwriting newly protected blocks. A failed apply is rolled back. Survival builders with
`trails.roads.collect-drops` can receive removed ordinary blocks when the option is enabled; inventory overflow is
dropped at the builder and owner-locked. A compensated commit is deliberately not undoable, preventing item
duplication. Other last commits for up to 10 builders are stored atomically in `road-history.yml`; undo succeeds only
while every road block still exactly matches the committed snapshot, so it cannot overwrite later edits.

## End-to-end tests on Paper

```bash
# Run with the same arc-core checkout as the paper-e2e action pinned in build.yml.
fixture="$PWD/../arc-core/.github/actions/paper-e2e"
PAPER_E2E_ARC=false bash "$fixture/prepare.sh"
set -o pipefail
TEST_TIMEOUT=270000 bash "$fixture/run.sh" build/plugwright --shared-client plugwrightTest
```

The separate E2E suite uses [Plugwright 2.0.4](https://github.com/Drownek/plugwright)
with Paper 26.3 build 277 and native Mineflayer clients using protocol 777. It verifies walking-induced trail wear,
`/trails off` and `/trails on`, and a two-player Roads preview → commit → undo journey.
The Roads check compares both clients and queries the authoritative server block during
preview and after a conflicting edit. Undo must leave both blocks alone until the conflict is resolved.
Existing Kotest/MockBukkit tests remain part of `check`.

Use Java 25 and leave localhost port 25565 available. Gradle downloads checksum-verified
Node.js 22.14.0 and installs the npm dependencies from the lockfile in the pinned `paper-e2e` action.
The configured task accepts the Minecraft EULA for the disposable test server. It binds
only to 127.0.0.1 and stores its world, logs, and plugin data in `build/plugwright/`.
Each run clears the test data while retaining server download caches. Roads is enabled
only in the staged test configuration; packaged gameplay defaults are unchanged.

GitHub Actions runs this suite in the separate `e2e` job on Ubuntu with Java 25.
The `trails-paper-e2e` artifact retains the test console output and Paper logs for seven days,
including failed runs. The CI runner rejects filtered or empty runs.

## Build

NPC integrations use the Java-only `ru.ruscrafting:trails-api:2.3.20` contract with
`compileOnly`, add `softdepend: [Trails]`, and resolve
`ru.ruscrafting.trails.api.TrailsFootTrafficService` through Bukkit's services manager
at the point of use. The Trails runtime owns the API classes; consumers must not shade them.
Call `recordStep(actualNpc, authority, from, to)` on the server thread for each observed
horizontal block crossing, with a real online managing player in the same world.
Native Citizens actors use the existing `Entity` overload. Packet-only actors use
`TrailsFootTrafficActor`, exposing their actual position and lifecycle validity;
retirement or a world change fences any pending step without creating an entity.
Samples over 1.5 blocks and teleports are ignored; reset the previous position after teleporting.
NPC steps reuse ordinary wear, widening, chunk persistence and owner-attributed protection,
with normal walking weight and no player preferences, speed or feedback.
The result describes processing, while the existing chunk journal flush remains asynchronous.
The complete method contract is in
[`TrailsFootTrafficService.java`](src/main/java/ru/ruscrafting/trails/api/TrailsFootTrafficService.java).
Build the contract and its sources with `./gradlew apiJar apiSourcesJar`;
`verifyPluginArtifact` also verifies that the API JAR and runtime contain identical Java contracts.

From API 2.3.22, builders can call `registerSurface(Block)` after their own authorized
road placement. It tracks the current configured stage without replacing the block,
advancing wear, changing player preferences or supplying a custom speed. Dry bottom
stairs inherit their base material's existing multiplier. The service never loads
chunks and rejects a surface changed during asynchronous metadata preparation.
Repeated registration preserves existing counters. Periodic chunk encoding runs off the server thread.

```bash
./gradlew shadowJar
```

For a focused change, run the relevant unit test explicitly, for example
`./gradlew test --tests '*TrailsConfigurationTest' shadowJar`. Full coverage and artifact
verification are opt-in with `./gradlew clean check shadowJar`; the deployable
JAR is written to `build/libs/` with the release version.

The Gradle wrapper is pinned to 9.6.1 with official distribution and wrapper checksums. Dependency and plugin versions
are centralized in `gradle/libs.versions.toml`, resolved versions are committed in Gradle lock files, and Maven
repositories are restricted to the groups they are expected to serve. CI and published classes target Java 25.

Released `arc-core` runtime and test artifacts are resolved anonymously from the public RusCrafting Reposilite
repository. Trails shades and relocates `arc-core-paper` for lifecycle, task ownership, and bounded runtime-health
diagnostics; tests use `arc-core-paper-testing` to own MockBukkit's process-global lifecycle consistently. Production
persistence remains in Trails' narrow adapters. Trail block state is decoded from the chunk's
`trails:block_states_v1` PDC into an in-memory index. Each tick can queue up to eight dirty chunks for background
encoding. The server thread applies current bytes to PDC before Paper saves the world. During unload, Trails can
encode up to 256 tracked block positions directly. Larger chunks retain their last completed PDC update if an
unload interrupts encoding. A clean stop flushes the remaining loaded dirty chunks before Paper saves them.
An abrupt stop can lose recent updates. This release reads trail block state only from PDC, including after an
upgrade from a release that used separate recovery files.

## Architecture

- `domain` — trail parsing, selection, progression, decay, speed decisions, and road geometry without Bukkit.
- `config` — one configuration owner builds complete validated reload candidates from the versioned split files,
  transactional legacy migration, and MiniMessage/legacy localization.
- `storage` — player preferences, chunk-local trail state, and restart-safe road undo history.
- `bukkit` — listeners, commands, safe road preview/commit orchestration, and a runtime-task supervisor that atomically
  replaces reloadable schedulers while owning walk-speed restoration and shutdown cleanup.
- `integration` — generic Bukkit protection events, CoreProtect logging, and PlaceholderAPI.

## License

The Trails source retains the repository's existing [Unlicense](LICENSE). The deployable JAR also contains relocated
third-party libraries under their own licenses; the deployable JAR contains the complete license texts under
`META-INF/licenses/` and the exact inventory in `THIRD_PARTY_NOTICES.txt`.
