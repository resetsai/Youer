package com.mohistmc.youer.bukkit.pluginfix;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.world.level.block.state.properties.Property;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/** Preserve mod property names and their native value types across WorldEdit 7.3's property cache. */
public final class WorldEditAdapterFix {
    private static final String ADAPTER = "com/sk89q/worldedit/bukkit/adapter/impl/v1_21/PaperweightAdapter";
    private static final String PROPERTY = Type.getInternalName(Property.class);
    private static final String ENUM = "com/sk89q/worldedit/registry/state/EnumProperty";
    private static final String FIX = Type.getInternalName(WorldEditAdapterFix.class);
    private static final String STATE = "net/minecraft/world/level/block/state/BlockState";
    private static final String BUILDER = "com/google/common/cache/CacheBuilder";
    private static final String APPLY = "(Lnet/minecraft/world/level/block/state/StateDefinition;L"
            + STATE + ";Ljava/util/Map;)L" + STATE + ";";
    private static final String LOAD = "(L" + PROPERTY + ";)Lcom/sk89q/worldedit/registry/state/Property;";
    private static final String UNSUPPORTED = "WorldEdit needs an update to support ";

    private WorldEditAdapterFix() {}

    public static boolean apply(ClassNode node) {
        if (ADAPTER.equals(node.name)) {
            MethodNode properties = find(node, "applyProperties", APPLY);
            MethodNode initializer = find(node, "<clinit>", "()V");
            if (properties == null || initializer == null) return false;
            MethodInsnNode write = null;
            boolean decoded = false;
            for (AbstractInsnNode n : properties.instructions) {
                if (!(n instanceof MethodInsnNode call)) continue;
                if (FIX.equals(call.owner) && call.name.equals("decode")) decoded = true;
                if (call.getOpcode() != Opcodes.INVOKEVIRTUAL || !call.name.equals("setValue")
                        || !call.desc.startsWith("(L" + PROPERTY + ";Ljava/lang/Comparable;)")) continue;
                if (write != null) return false;
                write = call;
            }
            // Validate both call sites before changing either. An already patched
            // class can pass through a second remapper without a second injection.
            MethodInsnNode builder = cacheBuilder(initializer);
            if (write == null || builder == null) return false;
            if (!decoded) decodeBeforeWrite(properties, write);
            if (!builder.name.equals("weakKeys")) {
                initializer.instructions.insert(builder, new MethodInsnNode(Opcodes.INVOKEVIRTUAL, BUILDER, "weakKeys",
                        "()L" + BUILDER + ";", false));
            }
        } else if (node.name.startsWith(ADAPTER + "$") && "com/google/common/cache/CacheLoader".equals(node.superName)) {
            MethodNode load = find(node, "load", LOAD);
            if (load != null) return convertUnknownProperty(load);
        }
        return true;
    }

    private static MethodNode find(ClassNode node, String name, String descriptor) {
        for (MethodNode method : node.methods) {
            if (method.name.equals(name) && method.desc.equals(descriptor)) return method;
        }
        return null;
    }

    private static boolean unsupportedMessage(AbstractInsnNode node) {
        if (node instanceof LdcInsnNode ldc) return ldc.cst instanceof String text && text.startsWith(UNSUPPORTED);
        if (node instanceof InvokeDynamicInsnNode dynamic) {
            for (Object arg : dynamic.bsmArgs) {
                if (arg instanceof String text && text.startsWith(UNSUPPORTED)) return true;
            }
        }
        return false;
    }

    private static boolean convertUnknownProperty(MethodNode method) {
        // Keep all labels and frames leading to this specific fallback.
        for (AbstractInsnNode n : method.instructions) {
            if (n instanceof MethodInsnNode call && call.owner.equals(FIX) && call.name.equals("names")) return true;
            if (!(n instanceof TypeInsnNode type) || n.getOpcode() != Opcodes.NEW
                    || !type.desc.equals("java/lang/IllegalArgumentException")) continue;
            AbstractInsnNode end = n;
            boolean message = false, constructed = false;
            while (end != null && end.getOpcode() != Opcodes.ATHROW) {
                if (end instanceof JumpInsnNode || end instanceof LabelNode) break;
                message |= unsupportedMessage(end);
                if (end instanceof MethodInsnNode call && type.desc.equals(call.owner)
                        && call.name.equals("<init>") && call.desc.equals("(Ljava/lang/String;)V")) constructed = true;
                end = end.getNext();
            }
            if (!message || !constructed || end == null || end.getOpcode() != Opcodes.ATHROW) continue;
            InsnList code = new InsnList();
            code.add(new TypeInsnNode(Opcodes.NEW, ENUM));
            code.add(new InsnNode(Opcodes.DUP));
            code.add(new VarInsnNode(Opcodes.ALOAD, 1));
            code.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, PROPERTY, "getName", "()Ljava/lang/String;", false));
            code.add(new VarInsnNode(Opcodes.ALOAD, 1));
            code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, FIX, "names", "(L" + PROPERTY + ";)Ljava/util/List;", false));
            code.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, ENUM, "<init>", "(Ljava/lang/String;Ljava/util/List;)V", false));
            code.add(new InsnNode(Opcodes.ARETURN));
            method.instructions.insertBefore(n, code);
            for (AbstractInsnNode at = n; ; ) {
                AbstractInsnNode next = at.getNext();
                method.instructions.remove(at);
                if (at == end) return true;
                at = next;
            }
        }
        return false;
    }

    private static void decodeBeforeWrite(MethodNode method, MethodInsnNode write) {
        // [state, property, value] -> [state, property, property, value]
        InsnList code = new InsnList();
        code.add(new InsnNode(Opcodes.DUP2));
        code.add(new InsnNode(Opcodes.POP));
        code.add(new InsnNode(Opcodes.SWAP));
        code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, FIX, "decode",
                "(L" + PROPERTY + ";Ljava/lang/Comparable;)Ljava/lang/Comparable;", false));
        method.instructions.insertBefore(write, code);
    }

    private static MethodInsnNode cacheBuilder(MethodNode method) {
        // Different blocks can have equal Property keys but incompatible values.
        for (AbstractInsnNode n : method.instructions) {
            if (!(n instanceof FieldInsnNode field) || n.getOpcode() != Opcodes.PUTSTATIC
                    || !field.owner.equals(ADAPTER) || !field.name.equals("PROPERTY_CACHE")
                    || !field.desc.equals("Lcom/google/common/cache/LoadingCache;")) continue;
            boolean build = false;
            for (AbstractInsnNode at = n.getPrevious(); at != null; at = at.getPrevious()) {
                if (at instanceof FieldInsnNode || at instanceof JumpInsnNode) break;
                if (!(at instanceof MethodInsnNode call) || !call.owner.equals(BUILDER)) continue;
                if (call.name.equals("build")) build = true;
                if (build && (call.name.equals("newBuilder") || call.name.equals("weakKeys"))
                        && call.desc.equals("()L" + BUILDER + ";")) return call;
            }
        }
        return null;
    }

    public static <T extends Comparable<T>> List<String> names(Property<T> property) {
        var possible = property.getPossibleValues();
        var values = new ArrayList<String>(possible.size());
        for (T value : possible) values.add(property.getName(value));
        return values;
    }

    public static Comparable<?> decode(Property<?> property, Comparable<?> value) {
        if (!(value instanceof String text)) return value;
        return property.getValue(text).orElseThrow(() ->
                new IllegalArgumentException("Invalid value " + text + " for " + property.getName()));
    }
}
