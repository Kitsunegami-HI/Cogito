package dev.cogito.compat;

import net.minecraft.world.item.ItemStack;

/** Brewing rules in force on this Minecraft version, hiding whether PotionBrewing is static or an instance. */
public interface Brewer {
    boolean isIngredient(ItemStack stack);

    ItemStack mix(ItemStack ingredient, ItemStack bottle);
}
