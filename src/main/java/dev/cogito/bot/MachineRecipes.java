package dev.cogito.bot;

import dev.cogito.compat.Mc;
import dev.cogito.compat.RecipeView;
import dev.cogito.compat.Recipes;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.List;

/**
 * Every non-crafting recipe, of any mod, read through {@link Recipes}: the JSON shows what the
 * machine takes and makes without knowing the mod. Where the client holds no recipes (a server on
 * Minecraft 26.1 keeps them to itself), the answer says so instead of looking like "no recipe".
 */
final class MachineRecipes {
    private static final int CLIP = 400;

    private static Object cachedFor;
    private static List<RecipeView.Machine> cache = List.of();

    private MachineRecipes() {}

    private static List<RecipeView.Machine> all() {
        Object source = Recipes.machineSource();
        if (source == null) {
            return null;
        }
        if (source != cachedFor) {
            cache = Recipes.machineRecipes(source);
            cachedFor = source;
        }
        return cache;
    }

    private static boolean mentions(JsonObject json, String[] fields, List<String> needles) {
        for (String field : fields) {
            JsonElement value = json.get(field);
            if (value != null) {
                String text = value.toString();
                for (String needle : needles) {
                    if (text.contains(needle)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static JsonObject rows(List<String> needles, String[] fields, int limit) {
        List<RecipeView.Machine> entries = all();
        if (entries == null) {
            return J.obj("machine_recipes", new JsonArray(), "machine_recipes_note",
                    "a server does not share its machine recipes with the client; JEI, the mod's text or the window itself may show them");
        }
        JsonArray out = new JsonArray();
        int total = 0;
        for (RecipeView.Machine entry : entries) {
            if (mentions(entry.json(), fields, needles)) {
                total++;
                if (out.size() < limit) {
                    String text = entry.json().toString();
                    out.add(J.obj("id", entry.id(), "type", J.str(entry.json(), "type", "unknown"),
                            "recipe", text.length() > CLIP ? text.substring(0, CLIP) + "…" : text));
                }
            }
        }
        return J.obj("machine_recipes", out, "machine_recipes_total", total);
    }

    /** Machine recipes whose result is this item. */
    static JsonObject making(Item item, int limit) {
        String id = "\"" + BuiltInRegistries.ITEM.getKey(item) + "\"";
        return rows(List.of(id), new String[] {"results", "result", "output", "outputs"}, limit);
    }

    /** Machine recipes that take this item, directly or through one of its tags. */
    static JsonObject using(Item item, int limit) {
        List<String> needles = new ArrayList<>();
        needles.add("\"" + BuiltInRegistries.ITEM.getKey(item) + "\"");
        Mc.tags(new ItemStack(item)).forEach(tag -> {
            needles.add("\"#" + tag.location() + "\"");
            needles.add("\"" + tag.location() + "\"");
        });
        return rows(needles, new String[] {"ingredients", "ingredient", "input", "inputs", "base", "addition", "template"}, limit);
    }
}
