package ci.modprobe;

import com.mohistmc.youer.bukkit.pluginfix.WorldEditAdapterFix;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

/** Test matching without loading a second copy of the real WorldEdit classes. */
final class AdapterShapes implements Opcodes {
    private static final String NAME = "com/sk89q/worldedit/bukkit/adapter/impl/v1_21/PaperweightAdapter";
    private static final String PROPERTY = "Lnet/minecraft/world/level/block/state/properties/Property;";
    private static final String STATE = "net/minecraft/world/level/block/state/BlockState";
    private static final String CACHE = "com/google/common/cache/CacheBuilder";

    static void verify() {
        var node = new ClassNode();
        node.name = NAME;
        var init = new MethodNode(ACC_STATIC, "<clinit>", "()V", null, null);
        node.methods.add(init);
        init.visitMethodInsn(INVOKESTATIC, CACHE, "newBuilder", "()L" + CACHE + ";", false);
        init.visitMethodInsn(INVOKEVIRTUAL, CACHE, "build",
                "(Lcom/google/common/cache/CacheLoader;)Lcom/google/common/cache/LoadingCache;", false);
        init.visitFieldInsn(PUTSTATIC, NAME, "PROPERTY_CACHE", "Lcom/google/common/cache/LoadingCache;");
        var props = new MethodNode(ACC_PRIVATE, "applyProperties",
                "(Lnet/minecraft/world/level/block/state/StateDefinition;L" + STATE + ";Ljava/util/Map;)L" + STATE + ";", null, null);
        node.methods.add(props);
        if (WorldEditAdapterFix.apply(node) || init.instructions.size() != 3) throw new AssertionError("Partial cache rewrite");
        props.visitMethodInsn(INVOKEVIRTUAL, STATE, "setValue", "(" + PROPERTY + "Ljava/lang/Comparable;)Ljava/lang/Object;", false);
        for (int pass = 0; pass < 2; ++pass) {
            if (!WorldEditAdapterFix.apply(node) || init.instructions.size() != 4 || props.instructions.size() != 5) {
                throw new AssertionError("Non-idempotent cache rewrite " + pass);
            }
        }
        var nested = new ClassNode();
        nested.name = NAME + "$1";
        nested.superName = "com/google/common/cache/CacheLoader";
        var method = new MethodNode(ACC_PUBLIC, "load", "(" + PROPERTY
                + ")Lcom/sk89q/worldedit/registry/state/Property;", null, null);
        nested.methods.add(method);
        addFailure(method, "Unrelated precondition");
        if (WorldEditAdapterFix.apply(nested) || method.instructions.size() != 5) throw new AssertionError("Replaced unrelated failure");
        addFailure(method, "WorldEdit needs an update to support Probe");
        for (int pass = 0; pass < 2; ++pass) {
            if (!WorldEditAdapterFix.apply(nested) || method.instructions.size() != 13
                    || method.instructions.get(4).getOpcode() != ATHROW
                    || method.instructions.getLast().getOpcode() != ARETURN) throw new AssertionError("Changed fallback " + pass);
        }
    }

    private static void addFailure(MethodNode method, String message) {
        method.visitTypeInsn(NEW, "java/lang/IllegalArgumentException");
        method.visitInsn(DUP);
        method.visitLdcInsn(message);
        method.visitMethodInsn(INVOKESPECIAL, "java/lang/IllegalArgumentException", "<init>", "(Ljava/lang/String;)V", false);
        method.visitInsn(ATHROW);
    }
}
