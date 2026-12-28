package ci.modprobe;

import java.util.Arrays;
import java.util.List;
import net.minecraft.nbt.*;

final class TypedTags {
    // A modded tag can implement virtual presence. The default subclass still
    // exercises the original contains/getTagType path as a reference.
    private static final class Virtual extends CompoundTag {
        @Override public boolean contains(String key, int id) { return false; }
        @Override public byte getTagType(String key) { return 0; }
    }

    static void verify() {
        var tag = new CompoundTag();
        var reference = new CompoundTag() {};
        var hidden = new Virtual();
        var list = new ListTag();
        list.add(IntTag.valueOf(42));
        var nested = new CompoundTag();
        nested.putString("key", "value");
        var values = List.<Tag>of(ByteTag.valueOf((byte)-42), ShortTag.valueOf((short)300), IntTag.valueOf(-4),
                LongTag.valueOf(Long.MAX_VALUE), FloatTag.valueOf(-17.25f), DoubleTag.valueOf(Double.NaN),
                StringTag.valueOf("text"), new ByteArrayTag(new byte[]{1}), new IntArrayTag(new int[]{3}),
                new LongArrayTag(new long[]{9}), nested, new ListTag(), list);
        for (int i = 0; i <= values.size(); ++i) {
            String key = "type" + i;
            if (i < values.size()) {
                var value = values.get(i);
                tag.put(key, value);
                reference.put(key, value);
                hidden.put(key, value);
            }
            if (tag.getByte(key) != reference.getByte(key) || tag.getShort(key) != reference.getShort(key)
                    || tag.getInt(key) != reference.getInt(key) || tag.getLong(key) != reference.getLong(key)
                    || Float.compare(tag.getFloat(key), reference.getFloat(key)) != 0
                    || Double.compare(tag.getDouble(key), reference.getDouble(key)) != 0
                    || !tag.getString(key).equals(reference.getString(key))
                    || !Arrays.equals(tag.getByteArray(key), reference.getByteArray(key))
                    || !Arrays.equals(tag.getIntArray(key), reference.getIntArray(key))
                    || !Arrays.equals(tag.getLongArray(key), reference.getLongArray(key))
                    || !tag.getCompound(key).equals(reference.getCompound(key))
                    || !tag.getList(key, Tag.TAG_INT).equals(reference.getList(key, Tag.TAG_INT))
                    || !tag.getList(key, Tag.TAG_STRING).equals(reference.getList(key, Tag.TAG_STRING))) {
                throw new AssertionError("Mismatched tag access for " + key);
            }
            if (hidden.getInt(key) != 0 || hidden.getDouble(key) != 0 || !hidden.getString(key).isEmpty()
                    || hidden.getByteArray(key).length != 0 || hidden.getLongArray(key).length != 0
                    || !hidden.getList(key, Tag.TAG_INT).isEmpty() || !hidden.getCompound(key).isEmpty()) {
                throw new AssertionError("Bypassed virtual access for " + key);
            }
        }
        if (tag.getCompound("type10") != nested || tag.getList("type12", Tag.TAG_INT) != list
                || tag.getList("type11", Tag.TAG_STRING) != values.get(11)
                || tag.getLongArray("type9") != ((LongArrayTag)values.get(9)).getAsLongArray()) {
            throw new AssertionError("Lost live NBT identity");
        }
    }
}
