package dev.neoprotect.util;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import net.minecraft.core.HolderLookup.Provider;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.entity.BlockEntity;

public final class NbtCodec {
    private static final long MAX_DECODED_BYTES = 67108864L;

    private NbtCodec() {
    }

    public static byte[] capture(BlockEntity blockEntity, Provider registries) {
        return blockEntity == null ? null : encode(blockEntity.saveWithFullMetadata(registries));
    }

    public static byte[] capture(Entity entity) {
        CompoundTag tag = new CompoundTag();
        return entity.save(tag) ? encode(tag) : null;
    }

    public static byte[] encode(CompoundTag tag) {
        try {
            byte[] var2;
            try (ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                NbtIo.writeCompressed(tag, output);
                var2 = output.toByteArray();
            }

            return var2;
        } catch (IOException var6) {
            throw new IllegalStateException("Unable to encode NBT", var6);
        }
    }

    public static CompoundTag decode(byte[] data) {
        if (data != null && data.length != 0) {
            try {
                CompoundTag var2;
                try (ByteArrayInputStream input = new ByteArrayInputStream(data)) {
                    var2 = NbtIo.readCompressed(input, NbtAccounter.create(67108864L));
                }

                return var2;
            } catch (IOException var6) {
                throw new IllegalStateException("Unable to decode NBT", var6);
            }
        } else {
            return null;
        }
    }
}
