<div align="center">
  <h1 align="center">Youer 1.21.1</h1>
  <h3 align="center">Minecraft NeoForge Hybrid server implementing the Paper/Purpur API</h3>

  <p align="center">
    <a href="https://neoforged.net/">
      <img alt="NeoForge" src="https://img.shields.io/badge/NeoForge-21.1.269-FF8B00?style=flat-square">
    </a>
    <a href="https://www.azul.com/downloads/?version=java-21-lts#zulu">
      <img alt="JDK" src="https://img.shields.io/badge/JDK-21.0.8-007396?logo=java&logoColor=white&style=flat-square">
    </a>
    <a href="https://docs.gradle.org/9.8.1/release-notes.html">
      <img alt="Gradle" src="https://img.shields.io/badge/Gradle-9.8.1-02303A?logo=gradle&logoColor=white&style=flat-square">
    </a>
  </p>
</div>

## 🚀 Features

- Hybrid server combining NeoForge mod support with Paper API compatibility
- Seamless plugin support from Bukkit/Spigot/Paper ecosystem
- Optimized performance and stability for modded environments

## 📊 Progress Status

✅ **Core Integration**
- [x] NeoForge ([84ffa1eea](https://github.com/neoforged/NeoForge/commit/84ffa1eea))
- [x] Bukkit API ([69fa4695](https://hub.spigotmc.org/stash/projects/SPIGOT/repos/bukkit/commits/69fa4695))
- [x] CraftBukkit ([19bf84656](https://hub.spigotmc.org/stash/projects/SPIGOT/repos/craftbukkit/commits/19bf84656))
- [x] Spigot ([a759b629](https://hub.spigotmc.org/stash/projects/SPIGOT/repos/spigot/commits/a759b629))

✅ **In Progress**
- [x] Paper ([3cb8529bd](https://github.com/PaperMC/Paper-archive/commit/3cb8529bd))
  - [x] api (13)
  - [x] server (165)
    - [x] chunk_system (AsyncYouer)
    - [x] chunk_tick_iteration (AsyncYouer)
    - [x] starlight (AsyncYouer)
- [x] PurPur ([803bf624](https://github.com/PurpurMC/Purpur/commit/803bf624))
  - [x] api
  - [x] server (273)

## AsyncYouer

The dedicated server uses Moonrise for chunk scheduling, region I/O, entity
lookup and player-driven tick iteration, with Starlight for lighting. Youer
adapts these paths to NeoForge and Bukkit. The components above are built in.

Back up worlds before testing a new build. See the [operator and test guide](.github/chunk-probe/README.md)
for compatibility limits, worker settings, migration checks and reproducible
benchmarks. [Moonrise source and license](LICENCE/Moonrise.md).

## 📚 Documentation

- [English Documentation](https://mohistmc.com/youer/docs)
- [中文文档](https://www.mohistmc.cn/docs/youer)

## ⚙️ Technical Stack

| Component   | Source                                                              | Purpose                      | Status |
|-------------|---------------------------------------------------------------------|------------------------------|--------|
| NeoForge    | [GitHub](https://github.com/neoforged/NeoForge.git)                 | Mod support                  | ✅     |
| Bukkit      | [Spigot](https://hub.spigotmc.org/stash/scm/spigot/bukkit.git)      | Plugin support               | ✅     |
| CraftBukkit | [Spigot](https://hub.spigotmc.org/stash/scm/spigot/craftbukkit.git) | Plugin support               | ✅     |
| Spigot      | [Spigot](https://hub.spigotmc.org/stash/scm/spigot/spigot.git)      | Plugin support               | ✅     |
| Paper       | [GitHub](https://github.com/PaperMC/Paper.git)                      | Plugin support               | ✅     |
| PurPur      | [GitHub](https://github.com/PurpurMC/Purpur.git)                    | Plugin support               | ✅     |
| Moonrise    | [GitHub](https://github.com/Tuinity/Moonrise/tree/2eae1b1f7318907cd9b6552e59156f6dc619b6cc) | Chunks and lighting | ✅ |
| Arclight    | [GitHub](https://github.com/IzzelAliz/Arclight.git)                 | Plugin Remapping and Message | ✅     |
