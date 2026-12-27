package dev.neoprotect.util;

import net.minecraft.core.NonNullList;
import net.minecraft.core.HolderLookup.Provider;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.Container;
import net.minecraft.world.ContainerHelper;
import net.minecraft.world.item.ItemStack;

public final class InventoryCodec {
    private static final String SIZE_KEY = "NeoProtectSize";

    private InventoryCodec() {
    }

    public static byte[] capture(Container container, Provider registries) {
        NonNullList<ItemStack> items = NonNullList.withSize(container.getContainerSize(), ItemStack.EMPTY);

        for (int slot = 0; slot < items.size(); slot++) {
            items.set(slot, container.getItem(slot).copy());
        }

        CompoundTag tag = new CompoundTag();
        tag.putInt("NeoProtectSize", items.size());
        ContainerHelper.saveAllItems(tag, items, registries);
        return NbtCodec.encode(tag);
    }

    public static void restore(Container container, byte[] data, Provider registries) {
        CompoundTag tag = NbtCodec.decode(data);
        if (tag != null) {
            int storedSize = Math.max(0, tag.getInt("NeoProtectSize"));
            NonNullList<ItemStack> items = NonNullList.withSize(storedSize, ItemStack.EMPTY);
            ContainerHelper.loadAllItems(tag, items, registries);

            for (int slot = 0; slot < container.getContainerSize(); slot++) {
                container.setItem(slot, slot < items.size() ? items.get(slot) : ItemStack.EMPTY);
            }

            container.setChanged();
        }
    }
}
