package dev.neoprotect.util;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

public final class BlockStateCodec {
    private BlockStateCodec() {
    }

    public static String encode(BlockState state) {
        StringBuilder value = new StringBuilder(BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString());
        List<Property<?>> properties = new ArrayList<>(state.getProperties());
        properties.sort(Comparator.comparing(Property::getName));
        if (!properties.isEmpty()) {
            value.append('[');

            for (Property<?> property : properties) {
                if (value.charAt(value.length() - 1) != '[') {
                    value.append(',');
                }

                value.append(property.getName()).append('=').append(propertyValue(state, property));
            }

            value.append(']');
        }

        return value.toString();
    }

    public static BlockState decode(String value) {
        if (value != null && !value.isBlank()) {
            int bracket = value.indexOf(91);
            String id = bracket < 0 ? value : value.substring(0, bracket);

            ResourceLocation location;
            try {
                location = ResourceLocation.parse(id);
            } catch (RuntimeException var13) {
                throw new IllegalArgumentException("Invalid block id in audit data: " + id, var13);
            }

            Optional<Block> block = BuiltInRegistries.BLOCK.getOptional(location);
            if (block.isEmpty()) {
                throw new IllegalArgumentException("Block is not registered: " + id);
            } else {
                BlockState state = block.get().defaultBlockState();
                if (bracket < 0) {
                    return state;
                } else if (!value.endsWith("]")) {
                    throw new IllegalArgumentException("Malformed block state: " + value);
                } else {
                    String properties = value.substring(bracket + 1, value.length() - 1);
                    if (properties.isEmpty()) {
                        return state;
                    } else {
                        for (String assignment : properties.split(",")) {
                            int separator = assignment.indexOf(61);
                            if (separator < 1) {
                                throw new IllegalArgumentException("Malformed block property: " + assignment);
                            }

                            Property<?> property = block.get().getStateDefinition().getProperty(assignment.substring(0, separator));
                            if (property == null) {
                                throw new IllegalArgumentException("Unknown property for " + id + ": " + assignment.substring(0, separator));
                            }

                            state = setProperty(state, property, assignment.substring(separator + 1), value);
                        }

                        return state;
                    }
                }
            }
        } else {
            throw new IllegalArgumentException("Missing encoded block state");
        }
    }

    private static <T extends Comparable<T>> String propertyValue(BlockState state, Property<T> property) {
        return property.getName(state.getValue(property));
    }

    private static <T extends Comparable<T>> BlockState setProperty(BlockState state, Property<T> property, String value, String encodedState) {
        return property.getValue(value)
            .map(parsed -> state.setValue(property, parsed))
            .orElseThrow(() -> new IllegalArgumentException("Invalid property value in audit data: " + encodedState));
    }
}
