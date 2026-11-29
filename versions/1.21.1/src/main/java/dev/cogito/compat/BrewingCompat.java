package dev.cogito.compat;

import dev.cogito.bot.ApiError;
import dev.cogito.bot.Bot;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.Potion;
import net.minecraft.world.item.alchemy.PotionBrewing;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.alchemy.Potions;

import java.util.ArrayList;
import java.util.List;

/** Minecraft 1.21.1: potions via DataComponents.POTION_CONTENTS and PotionBrewing. */
public final class BrewingCompat {
    private BrewingCompat() {}

    public static String potionIdOf(ItemStack stack) {
        PotionContents contents = stack.get(DataComponents.POTION_CONTENTS);
        if (contents == null || contents.potion().isEmpty()) {
            return "";
        }
        return contents.potion().get().unwrapKey().map(Mc::key).orElse("");
    }

    private static Holder<Potion> potion(String raw) {
        return Mc.holder(BuiltInRegistries.POTION, raw).map(holder -> (Holder<Potion>) holder)
                .orElseThrow(() -> new ApiError("bad_argument", "no potion named " + raw,
                        "potions() lists the ids; long_ and strong_ kinds are separate"));
    }

    public static ItemStack createPotion(Item formItem, String rawPotionId) {
        return PotionContents.createItemStack(formItem, potion(rawPotionId));
    }

    public static ItemStack waterBottle() {
        return PotionContents.createItemStack(Items.POTION, Potions.WATER);
    }

    public static List<PotionEntry> allPotions() {
        List<PotionEntry> out = new ArrayList<>();
        Mc.holders(BuiltInRegistries.POTION).forEach(holder -> {
            String id = Mc.key(holder.key());
            String name = PotionContents.createItemStack(Items.POTION, holder).getHoverName().getString();
            out.add(new PotionEntry(id, name));
        });
        return out;
    }

    public static Brewer brewer() {
        PotionBrewing brewing = selectBrewing();
        return new Brewer() {
            @Override
            public boolean isIngredient(ItemStack stack) {
                return brewing.isIngredient(stack);
            }

            @Override
            public ItemStack mix(ItemStack ingredient, ItemStack bottle) {
                return brewing.mix(ingredient, bottle);
            }
        };
    }

    private static PotionBrewing selectBrewing() {
        var server = Bot.mc().getSingleplayerServer();
        if (server != null) {
            return server.potionBrewing();
        }
        PotionBrewing fromLevel = Bot.level().potionBrewing();
        if (fromLevel.isIngredient(new ItemStack(Items.NETHER_WART))) {
            return fromLevel;
        }
        return PotionBrewing.bootstrap(Bot.level().enabledFeatures(), Bot.level().registryAccess());
    }
}
