# Moonrise

The chunk scheduler, region I/O, tick iteration, entity lookup and Starlight
lighting implementation under `src/main/java/ca/spottedleaf/moonrise` includes
code from [Tuinity/Moonrise, Minecraft 1.21.1](https://github.com/Tuinity/Moonrise/tree/2eae1b1f7318907cd9b6552e59156f6dc619b6cc),
by Spottedleaf and the Moonrise contributors. The code is distributed under
the [GNU General Public License, version 3](GPL.md).

Youer integrates the server-side sources with its NeoForge hooks, Bukkit
lifecycle and Paper settings. It selects a backend at startup, uses access
transformers for the relevant server members and maintains a separate
compatibility path for mods that replace chunk internals. The source headers
identify the upstream revision and the files adapted in this port.
