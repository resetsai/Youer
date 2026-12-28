# AsyncYouer on Minecraft 1.21.1

The dedicated server includes [Moonrise and Starlight](../../LICENCE/Moonrise.md).
The three checkboxes in the root README describe implemented components.
Compatibility depends on the exact plugins, mods, settings and worlds in use.

## Operating the server

1. Stop cleanly and back up the entire installation, including all dimensions,
   region files, player data, configs and plugin data. Keep the matching server JAR.
2. Start a copy first. Check for `Moonrise chunk scheduler, region I/O and Starlight enabled`
   and the configured counts of worker and I/O threads. The former
   `youer.moonrise` system property has no effect.
3. Remove duplicate chunk and light engines from the test installation.
   NeoForge rejects Moonrise, Starlight, ScalableLux, Canary, C2ME and the
   conflicting C2ME chunk, I/O and lighting modules listed in
   [neoforge.mods.toml](../../src/main/resources/META-INF/neoforge.mods.toml).
   The conflict check leaves their files intact. Lithium uses targeted
   compatibility overrides in the same file.
4. Check logins, dimension changes, chunk tickets, machines, inventories,
   entities and light at chunk borders. Save, stop and reopen the same copy.
   Inspect the logs for failed writes or incomplete saves before replacing
   the working installation. Keep the backup until the restart checks pass.
5. For a rollback restore the matching JAR and backup together. Restoring a
   backup discards subsequent changes. Preserve a separate copy of newer data.

The automated tests use Java 21. Put JVM properties before `-jar`.
With no overrides the worker count is half the available processors rounded
down, at least one. I/O uses one thread per eight processors rounded down,
clamped to one through four. On a four-processor runner the defaults are two
workers and one I/O thread.

| Setting | Effect |
| --- | --- |
| `-DMoonrise.WorkerThreadCount=N` | Select a positive worker count. |
| `-DMoonrise.IOThreadCount=N` | Select a positive region I/O thread count. |
| `-Dyouer.parallelPopulation=true` | Opt into parallel population. The default serializes population tasks for compatibility. Validate generators and populators first. |
| `chunks.auto-save-interval` in `paper-world.yml` | Per-world interval in ticks. The default follows the server interval. Zero suspends incremental chunk saves. |
| `chunks.max-auto-save-chunks-per-tick` | Per-world incremental save budget. The default is 24. |
| `-Dyouer.maxAutoSaveChunksPerTick=N` | Explicit process-wide override of the incremental budget. |

Global automatic saving and the world's auto-save flag must both be enabled
for incremental saves. An explicit flush, a scheduled server-wide save or
shutdown may save more chunks than this budget. Full saves retain the existing
Bukkit and NeoForge level events, player data, level metadata, entities and POI.

## Integration boundaries

- [Moonrise sources](../../src/main/java/ca/spottedleaf/moonrise) own scheduling,
  ticket propagation, entity slices, ticking, light propagation and the
  standard server world's vertical bounds. Custom level subclasses retain
  their own dimension and section calculations.
  [Required mixins](../../src/main/resources/youer-moonrise.mixins.json)
  and [NeoForge mixins](../../src/main/resources/youer-moonrise-neoforge.mixins.json)
  apply on the server. Keep source notices on adapted files.
- [Youer integration](../../src/main/java/com/mohistmc/youer/chunk) handles
  Bukkit requests, status views, relighting, diagnostics and the shared region
  cache. A status query observes existing demand. It never acquires a ticket.
  A ticket update listener can subscribe to pending work. Synchronous waiting
  for that work inside the listener is rejected because submission follows the event.
- [Minecraft patches](../../patches/net/minecraft) and CraftBukkit sources
  retain mod data and event ordering. Callers that need a chunk to remain
  loaded should hold and later release their own ticket. Cancelling one view
  leaves another subscriber's request intact.
- A mod may delay delivery with `ChunkHolder.addSendDependency`. Pending light
  updates and dependencies added while a chunk packet is being prepared
  delay its initial send. Other ready chunks can proceed. Existing viewers
  still receive block and light changes. A dimension transfer withdraws
  pending watches before the destination starts sending.
- Some vanilla method bodies and fields remain mixin targets or support
  non-server use. The dedicated server has one chunk scheduler. Replacing
  internal Minecraft classes or reading their private fields is outside the
  plugin API compatibility guarantee.

## Reproducing the checks

Choose **Java CI with Gradle** in GitHub Actions and use **Run workflow**.
The default `build` compiles the server and test fixtures, runs reference
checks and inspects the packaged JAR without launching a game server.
Other suites launch disposable servers and require explicit acceptance of the
[Minecraft EULA](https://aka.ms/MinecraftEULA) for that run.

The [workflow](../workflows/gradle.yml) builds once and checks SHA-256 digests
of the server and six separate fixture JARs in each job. Download the playable
JAR from `Youer-1.21.1-server`. Test drivers and data live in separate
artifacts. A successful build alone does not establish that server checks ran.

| Selection | Coverage |
| --- | --- |
| `integration` | Both `compatibility` and `client`. |
| `compatibility` | Migration, restarts, actual plugin and mod events, region failure and retry, chunk tickets, relighting, packet order, world unload and conflict detection. |
| `client` | [NeoForge development client](../neoclient) on an isolated loopback network. Check registry sync, a biome, block state, cross-border light, mounted logout, restored vehicle UUID and a cancelled restore. |
| `terrain` | Generation stages, structures, climate winners, restart digests, a Bukkit shipwreck transformation and a 512-block-high data-pack dimension. |
| `biomes` | Biomes O' Plenty terrain and block/sky light across two restarts per server. |
| `benchmark`, `benchmark-reverse` | Normal and reversed server and read-phase order on separate runners. |
| `players`, `players-reverse` | Six clients and 1,536 entities, spread and dense layouts, movement, departure and re-pairing. |
| `stream` | Six trials in each release mode. Each rotation runs in both orders, with ticket release alone and with explicit unload requests. |
| `soak` | Sixty minutes of six-client movement, repeated chunk edits, cancellation, light updates, unloads and a restart check over 256 targets. |
| `speed` | Eight alternating JVM pairs for Bukkit chunks, native chunks and Bukkit players. |
| `acceptance` | All 13 server jobs above on the same binaries. The build job runs first. |
| `tickets`, `wide-tickets` | Additional 1, 5 and 20 tick lifetime experiments. A server may return an unloaded chunk or fail to stop. Incomplete runs are invalid comparisons. |
| `profile`, `tune` | Separate diagnostic JFR samples or worker/population experiments. |

The fixtures use WorldEdit 7.3.8, Multiverse-Core 5.9.0, Chunky 1.4.40,
ModernFix 5.26.1, Lithium 0.15.4 and FerriteCore 7.0.3. The biome and
modded-client checks use Biomes O' Plenty 21.1.0.14, TerraBlender 4.1.0.8
and GlitchCore 2.1.0.2. See [pinned downloads](../scripts/server_artifacts.py)
for hashes and [the integration runner](../scripts/test_chunk_server.py)
for exact assertions. Some tests deliberately inject failures. The runner
requires the matching recovery and restart markers.

## Reading performance results

- The [chunk driver](../scripts/benchmark_chunks.py) uses seed 417109, 25
  warmup targets and seven batches of 100 distinct targets. Additional urgent
  requests exercise duplicate callbacks. The support ring is generated outside
  the timed writes and the read checks require zero newly generated chunks.
- Compare Bukkit with Bukkit and native with native. The original
  [bd845b6c](https://github.com/resetsai/Youer/commit/bd845b6c39f225f15e9c7e9c306122712e39193c)
  missed callbacks in [an earlier run](https://github.com/resetsai/Youer/actions/runs/52131541553).
  The Bukkit chunk reference uses the [corrected classic scheduler](https://github.com/resetsai/Youer/commit/d1968c07493aba7a0d336fcdaa8d4fcc256b3eb3).
  Players and native workloads use the unmodified baseline. Cached baseline
  JARs can be rebuilt from those commits with `rebuild_baselines`.
- Paper 133 and Purpur 2329 have default and matched worker configurations.
  Use the two-worker rows to compare equal worker budgets. Stock NeoForge
  21.1.269 runs the same native test mod as Youer. Each timed comparison uses
  a single runner. Absolute numbers from separate jobs can vary with hardware.
- `write` measures generation. `read` measures cold requests with
  short plugin tickets on Bukkit. `direct` issues the same async requests
  without adding plugin tickets. `resident` includes the wait for the full
  entity-ticking ticket footprint. For sustained work prefer the [stream
  results](../scripts/stream_chunks.py) through final unload and check both
  total CPU and main-thread CPU per target.
- A rejected callback fails the job. Inspect the event order and whether the
  world still reported the chunk loaded. For stream comparisons the summary
  pairs the same rotation in both orders. It reports a gain only when at
  least two complete forward/reverse pairs remain. The JSON retains all
  completed sessions, failures and the number of confirmed early unloads.
  A faster incomplete trial cannot become a throughput result.
- `cpu_floor_fraction` divides a measured lower bound on time by elapsed time.
  The bound uses the greater of main-thread CPU and total process CPU divided
  by effective cores for each batch. This estimates headroom for the measured
  work. It does not bound every algorithm, world or hardware configuration.
- [Paired comparisons](../scripts/compare_revisions.py) use one observation
  per JVM pair. A positive gain means more chunks per second or lower moving
  p95 tick time. Inspect all pairs and unadjusted two-sided sign probabilities.
  Multiple workloads and shared hardware limit statistical inference.
  A job can finish with valid samples even when performance regresses.
- Terrain reports distinguish known vanilla bee-nest placement variation
  from block corruption. The three shipwreck chest waterlogging differences
  relative to the original are checked against stock NeoForge. Restart checks
  require the stored results to remain stable.
