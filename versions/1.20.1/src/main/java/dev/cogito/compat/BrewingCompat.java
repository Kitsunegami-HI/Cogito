package dev.cogito.compat;

import dev.cogito.bot.ApiError;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.Potion;
import net.minecraft.world.item.alchemy.PotionUtils;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraftforge.common.brewing.BrewingRecipeRegistry;

import java.util.ArrayList;
import java.util.List;

/** Minecraft 1.20.1 (Forge): potions via PotionUtils and Forge's BrewingRecipeRegistry. */
public final class BrewingCompat {
    private static final Brewer BREWER = new Brewer() {
        @Override
        public boolean isIngredient(ItemStack stack) {
            return BrewingRecipeRegistry.isValidIngredient(stack);
        }

        @Override
        public ItemStack mix(ItemStack ingredient, ItemStack bottle) {
            // Forge's BrewingRecipeRegistry takes the bottle input first and the ingredient second.
            return BrewingRecipeRegistry.getOutput(bottle, ingredient);
        }
    };

    private BrewingCompat() {}

    public static String potionIdOf(ItemStack stack) {
        Potion potion = PotionUtils.getPotion(stack);
        if (potion == Potions.EMPTY) {
            return "";
        }
        ResourceLocation key = BuiltInRegistries.POTION.getKey(potion);
        return key == null ? "" : key.toString();
    }

    public static ItemStack createPotion(Item formItem, String rawPotionId) {
        Potion potion = BuiltInRegistries.POTION.getOptional(Mc.id(rawPotionId))
                .filter(p -> p != Potions.EMPTY)
                .orElseThrow(() -> new ApiError("bad_argument", "no potion named " + rawPotionId,
                        "potions() lists the ids; long_ and strong_ kinds are separate"));
        return PotionUtils.setPotion(new ItemStack(formItem), potion);
    }

    public static ItemStack waterBottle() {
        return PotionUtils.setPotion(new ItemStack(Items.POTION), Potions.WATER);
    }

    public static List<PotionEntry> allPotions() {
        List<PotionEntry> out = new ArrayList<>();
        for (Potion potion : BuiltInRegistries.POTION) {
            if (potion == Potions.EMPTY) {
                continue;
            }
            ResourceLocation key = BuiltInRegistries.POTION.getKey(potion);
            if (key == null) {
                continue;
            }
            String name = PotionUtils.setPotion(new ItemStack(Items.POTION), potion).getHoverName().getString();
            out.add(new PotionEntry(key.toString(), name));
        }
        return out;
    }

    public static Brewer brewer() {
        return BREWER;
    }
}
