package com.mohistmc.youer.chunk;

import java.util.List;
import java.util.Set;
import net.neoforged.fml.loading.LoadingModList;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import org.slf4j.LoggerFactory;

/** Choose a complete backend before transforming any game classes. */
public final class MoonrisePlugin implements IMixinConfigPlugin {
    private static final boolean ENABLED = selectBackend();

    private static boolean selectBackend() {
        if (!Boolean.parseBoolean(System.getProperty("youer.moonrise", "true"))) return false;
        LoadingModList mods = LoadingModList.get();
        for (String id : List.of("c2me", "canary", "starlight", "moonrise")) {
            if (mods != null && mods.getModFileById(id) != null) {
                LoggerFactory.getLogger("Youer").warn("Using the compatibility chunk backend due to {}", id);
                return false;
            }
        }
        return true;
    }

    @Override public boolean shouldApplyMixin(String target, String mixin) { return ENABLED; }
    @Override public void onLoad(String name) {}
    @Override public String getRefMapperConfig() { return null; }
    @Override public List<String> getMixins() { return null; }
    @Override public void acceptTargets(Set<String> mine, Set<String> others) {}
    @Override public void preApply(String target, ClassNode node, String name, IMixinInfo info) {}
    @Override public void postApply(String target, ClassNode node, String name, IMixinInfo info) {}
}
