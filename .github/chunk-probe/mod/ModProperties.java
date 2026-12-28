package ci.modprobe;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Property;
import net.neoforged.neoforge.registries.DeferredRegister;

/** Deliberately equal property keys with different serializations, as permitted by the base class. */
final class ModProperties {
    private static final Mode SIGNAL = new Mode("off", "on");
    private static final Mode VOLUME = new Mode("low", "high");

    private enum Tone { QUIET, LOUD }
    private static final Property<Tone> TONE = new Property<>("tone", Tone.class) {
        @Override public Collection<Tone> getPossibleValues() { return List.of(Tone.QUIET, Tone.LOUD); }
        @Override public String getName(Tone value) { return value == Tone.QUIET ? "soft" : "bright"; }
        @Override public Optional<Tone> getValue(String name) {
            return switch (name) {
                case "soft" -> Optional.of(Tone.QUIET);
                case "bright" -> Optional.of(Tone.LOUD);
                default -> Optional.empty();
            };
        }
    };

    private static final class Mode extends Property<Integer> {
        private final List<String> names;

        Mode(String first, String second) {
            super("mode", Integer.class);
            names = List.of(first, second);
        }

        @Override public Collection<Integer> getPossibleValues() { return List.of(0, 1); }
        @Override public String getName(Integer value) { return names.get(value); }
        @Override public Optional<Integer> getValue(String name) {
            int value = names.indexOf(name);
            return value < 0 ? Optional.empty() : Optional.of(value);
        }
    }

    private abstract static class TestBlock extends Block {
        TestBlock() { super(BlockBehaviour.Properties.of()); }
        abstract Mode mode();
        @Override protected void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> builder) {
            builder.add(mode(), BlockStateProperties.POWERED);
        }
    }

    static void checkFastMap() {
        var state = net.minecraft.world.level.block.Blocks.OAK_STAIRS.defaultBlockState();
        try {
            var method = state.getClass().getMethod("getStateMap");
            Object a = method.invoke(state);
            Object b = method.invoke(state.cycle(BlockStateProperties.HORIZONTAL_FACING));
            if (a == null || a != b || !a.getClass().getName().equals("malte0811.ferritecore.fastmap.FastMap")) {
                throw new AssertionError("FerriteCore did not install shared neighbour lookup");
            }
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("FastMap missing on vanilla states", e);
        }
    }

    static void register(DeferredRegister.Blocks blocks) {
        blocks.register("signal", () -> new TestBlock() { @Override Mode mode() { return SIGNAL; } });
        blocks.register("volume", () -> new TestBlock() { @Override Mode mode() { return VOLUME; } });
        blocks.register("tone", () -> new Block(BlockBehaviour.Properties.of()) {
            @Override protected void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> builder) {
                builder.add(TONE, BlockStateProperties.POWERED);
            }
        });
    }
}
