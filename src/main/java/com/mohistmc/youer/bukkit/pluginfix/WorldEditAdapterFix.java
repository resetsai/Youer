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
import org.objectweb.asm.tree.JumpInsnNode;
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

    private WorldEditAdapterFix() {}

    public static void apply(ClassNode node) {
        if (node.name.equals(ADAPTER)) {
            for (MethodNode method : node.methods) {
                if (method.name.equals("applyProperties")) renameValues(method);
                if (method.name.equals("<clinit>")) identityCache(method);
            }
        } else if (node.name.startsWith(ADAPTER + "$")) {
            for (MethodNode method : node.methods) {
                if (method.name.equals("load") && method.desc.equals("(L" + PROPERTY + ";)Lcom/sk89q/worldedit/registry/state/Property;")) {
                    convertUnknownProperty(method);
                }
            }
        }
    }

    private static void convertUnknownProperty(MethodNode method) {
        // Keep all labels and frames leading to the fallback. Construct the
        // WorldEdit type in its defining loader, with no reflective lookup.
        for (AbstractInsnNode n : method.instructions) {
            if (!(n instanceof TypeInsnNode type) || n.getOpcode() != Opcodes.NEW
                    || !type.desc.equals("java/lang/IllegalArgumentException")) continue;
            AbstractInsnNode end = n;
            while (end != null && end.getOpcode() != Opcodes.ATHROW) {
                if (end instanceof JumpInsnNode || end instanceof LabelNode) return;
                end = end.getNext();
            }
            if (end == null) return;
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
                if (at == end) return;
                at = next;
            }
        }
    }

    private static void renameValues(MethodNode method) {
        for (AbstractInsnNode n : method.instructions) {
            if (!(n instanceof MethodInsnNode call) || call.getOpcode() != Opcodes.INVOKEVIRTUAL
                    || !call.name.equals("setValue") || !call.desc.startsWith("(L" + PROPERTY + ";Ljava/lang/Comparable;)")) continue;
            // [state, property, value] -> [state, property, property, value]
            InsnList code = new InsnList();
            code.add(new InsnNode(Opcodes.DUP2));
            code.add(new InsnNode(Opcodes.POP));
            code.add(new InsnNode(Opcodes.SWAP));
            code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, FIX, "decode",
                    "(L" + PROPERTY + ";Ljava/lang/Comparable;)Ljava/lang/Comparable;", false));
            method.instructions.insertBefore(n, code);
            return;
        }
    }

    private static void identityCache(MethodNode method) {
        // Property.equals can treat two blocks' unrelated properties as equal
        // when they have the same name and value class. Guava weakKeys uses ==.
        for (AbstractInsnNode n : method.instructions) {
            if (!(n instanceof FieldInsnNode field) || n.getOpcode() != Opcodes.PUTSTATIC
                    || !field.owner.equals(ADAPTER) || !field.name.equals("PROPERTY_CACHE")) continue;
            for (AbstractInsnNode at = n.getPrevious(); at != null; at = at.getPrevious()) {
                if (at instanceof FieldInsnNode) return;
                if (at instanceof MethodInsnNode call && call.owner.equals("com/google/common/cache/CacheBuilder")
                        && call.name.equals("newBuilder")) {
                    method.instructions.insert(at, new MethodInsnNode(Opcodes.INVOKEVIRTUAL, call.owner, "weakKeys",
                            "()Lcom/google/common/cache/CacheBuilder;", false));
                    return;
                }
            }
        }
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
