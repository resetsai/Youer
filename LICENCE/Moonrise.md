# Moonrise

The chunk scheduler, region I/O, tick iteration, height bounds, entity lookup,
palette access and Starlight lighting implementation under `src/main/java/ca/spottedleaf/moonrise` includes
code from [Tuinity/Moonrise, Minecraft 1.21.1](https://github.com/Tuinity/Moonrise/tree/2eae1b1f7318907cd9b6552e59156f6dc619b6cc),
by Spottedleaf and the Moonrise contributors. The code is distributed under
the [GNU General Public License, version 3](GPL.md).

Youer integrates the server-side sources with its NeoForge hooks, Bukkit
lifecycle and Paper settings. The server requires these mixins and their
access transformers. NeoForge reports conflicting chunk engines before
server startup. The source headers identify the upstream revision and the
files adapted in this port.

The water and lava state tables in `FlowingFluid.java.patch` adapt the
lookup strategy in Moonrise's `mixin/fluid/FlowingFluidMixin.java` at the
same revision. Youer resolves the provider on each call and caches only
the built-in fluids, preserving custom NeoForge fluid properties.

The bounded cache for missing regions in Youer's `RegionFileCache` is
adapted from Moonrise's `mixin/chunk_system/RegionFileStorageMixin.java`
at the revision above. The synchronous and scheduled paths share the cache.
