package dev.cogito.compat;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.cogito.bot.Bot;
import net.minecraft.core.NonNullList;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.AbstractCookingRecipe;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.item.crafting.ShapedRecipe;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Minecraft 1.20.1: the server sends every recipe to the client without RecipeHolder wrappers.
 * Non-crafting recipes use raw JSON captured during singleplayer data reload when available, or a synthetic summary
 * from the recipe's ingredients and result. Client thread.
 */
public final class Recipes {
    private static volatile Map<ResourceLocation, JsonObject> rawJson = Map.of();

    private Recipes() {}

    public static void captureRaw(Map<ResourceLocation, JsonElement> recipes) {
        Map<ResourceLocation, JsonObject> copy = new HashMap<>();
        recipes.forEach((id, element) -> {
            if (element != null && element.isJsonObject()) {
                copy.put(id, element.getAsJsonObject());
            }
        });
        rawJson = Map.copyOf(copy);
    }

    /** What the recipes were read from; a new one means the recipes may have changed. */
    public static Object source() {
        return manager();
    }

    /** True when the client holds only some recipes, which grow as the player unlocks more. Never here. */
    public static boolean grows() {
        return false;
    }

    /** Every crafting and plain furnace recipe the player can use. */
    public static void all(Consumer<RecipeView.Crafting> crafting, Consumer<RecipeView.Smelting> smelting) {
        for (Recipe<?> recipe : manager().getRecipes()) {
            if (recipe instanceof CraftingRecipe craftingRecipe) {
                addCrafting(craftingRecipe, crafting);
            } else if (recipe.getType() == RecipeType.SMELTING && recipe instanceof AbstractCookingRecipe cooking) {
                addSmelting(cooking, smelting);
            }
        }
    }

    /** The crafting recipes to list as craftable: every one the client knows. */
    public static List<RecipeView.Crafting> listed() {
        List<RecipeView.Crafting> out = new ArrayList<>();
        for (Recipe<?> recipe : manager().getRecipes()) {
            if (recipe instanceof CraftingRecipe crafting) {
                addCrafting(crafting, out::add);
            }
        }
        return out;
    }

    public static Object machineSource() {
        return manager();
    }

    public static List<RecipeView.Machine> machineRecipes(Object source) {
        RecipeManager manager = (RecipeManager) source;
        boolean useRaw = Bot.mc().getSingleplayerServer() != null;
        Map<ResourceLocation, JsonObject> captured = useRaw ? rawJson : Map.of();
        List<RecipeView.Machine> out = new ArrayList<>();
        for (Recipe<?> recipe : manager.getRecipes()) {
            if (recipe instanceof CraftingRecipe) {
                continue;
            }
            ResourceLocation id = recipe.getId();
            JsonObject json = captured.get(id);
            if (json == null) {
                json = describeRecipe(recipe);
            }
            out.add(new RecipeView.Machine(id.toString(), json));
        }
        return out;
    }

    private static JsonObject describeRecipe(Recipe<?> recipe) {
        JsonObject json = new JsonObject();
        ResourceLocation typeId = BuiltInRegistries.RECIPE_TYPE.getKey(recipe.getType());
        json.addProperty("type", typeId == null ? "unknown" : typeId.toString());
        JsonArray ingredients = new JsonArray();
        for (Ingredient ingredient : recipe.getIngredients()) {
            if (ingredient.isEmpty()) {
                continue;
            }
            ItemStack[] items = ingredient.getItems();
            if (items.length == 1) {
                ingredients.add(BuiltInRegistries.ITEM.getKey(items[0].getItem()).toString());
            } else if (items.length > 1) {
                JsonArray options = new JsonArray();
                for (ItemStack stack : items) {
                    options.add(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
                }
                ingredients.add(options);
            }
        }
        json.add("ingredients", ingredients);
        ItemStack result = recipe.getResultItem(Bot.level().registryAccess());
        if (!result.isEmpty()) {
            JsonObject out = new JsonObject();
            out.addProperty("item", BuiltInRegistries.ITEM.getKey(result.getItem()).toString());
            if (result.getCount() != 1) {
                out.addProperty("count", result.getCount());
            }
            json.add("result", out);
        }
        return json;
    }

    private static RecipeManager manager() {
        return Bot.level().getRecipeManager();
    }

    private static List<ItemStack> options(Ingredient ingredient) {
        return ingredient.isEmpty() ? List.of() : List.copyOf(Arrays.asList(ingredient.getItems()));
    }

    private static void addCrafting(CraftingRecipe recipe, Consumer<RecipeView.Crafting> out) {
        if (recipe.isSpecial()) {
            return;
        }
        ItemStack result = recipe.getResultItem(Bot.level().registryAccess());
        NonNullList<Ingredient> ingredients = recipe.getIngredients();
        if (result.isEmpty() || ingredients.isEmpty()) {
            return;
        }
        List<List<ItemStack>> cells = new ArrayList<>();
        if (recipe instanceof ShapedRecipe shaped) {
            for (Ingredient ingredient : ingredients) {
                cells.add(options(ingredient));
            }
            out.accept(new RecipeView.Crafting(shaped.getWidth(), shaped.getHeight(), cells, result, true));
        } else {
            for (Ingredient ingredient : ingredients) {
                if (!ingredient.isEmpty()) {
                    cells.add(options(ingredient));
                }
            }
            int side = cells.size() <= 4 ? 2 : 3;
            out.accept(new RecipeView.Crafting(side, (cells.size() + side - 1) / side, cells, result, false));
        }
    }

    private static void addSmelting(AbstractCookingRecipe recipe, Consumer<RecipeView.Smelting> out) {
        ItemStack result = recipe.getResultItem(Bot.level().registryAccess());
        List<Item> inputs = new ArrayList<>();
        for (ItemStack stack : options(recipe.getIngredients().get(0))) {
            inputs.add(stack.getItem());
        }
        if (!result.isEmpty() && !inputs.isEmpty()) {
            out.accept(new RecipeView.Smelting(inputs, result));
        }
    }
}
