package dev.cogito.compat;

import baritone.api.utils.BlockOptionalMeta;
import com.mojang.authlib.GameProfile;
import com.mojang.blaze3d.platform.InputConstants;
import dev.cogito.bot.ApiError;
import dev.cogito.mixin.ClientAdvancementsAccessor;
import net.minecraft.advancements.Advancement;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.controls.KeyBindsScreen;
import net.minecraft.client.gui.screens.inventory.BookEditScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.VanillaPackResources;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.server.packs.resources.IoSupplier;
import net.minecraft.tags.TagKey;
import net.minecraft.world.damagesource.CombatRules;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.Equipable;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.pathfinder.PathComputationType;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.common.ForgeHooks;
import net.minecraftforge.common.Tags;
import net.minecraftforge.fml.ModList;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Minecraft 1.20.1 (Forge): the game and loader calls whose names or shapes differ between the supported versions.
 * Every version has a class of this name with the same methods; the shared code calls only these.
 */
public final class Mc {
    public static final String DEFAULT_NAMESPACE = ResourceLocation.DEFAULT_NAMESPACE;
    private static VanillaPackResources vanillaServerPack;

    private Mc() {}

    /** An id from text, "minecraft:" when it names no namespace; a bad_argument error when it is not an id. */
    public static ResourceLocation id(String raw) {
        ResourceLocation parsed = ResourceLocation.tryParse(raw.contains(":") ? raw : "minecraft:" + raw);
        if (parsed == null) {
            throw new ApiError("bad_argument", "'" + raw + "' is not a valid id");
        }
        return parsed;
    }

    /** An id from text, or null when the text is not one. */
    public static ResourceLocation tryId(String text) {
        return ResourceLocation.tryParse(text);
    }

    @SuppressWarnings("removal")
    public static ResourceLocation vanillaId(String path) {
        return new ResourceLocation(DEFAULT_NAMESPACE, path);
    }

    /** A registry key's id as text, such as "minecraft:overworld". */
    public static String key(ResourceKey<?> key) {
        return key.location().toString();
    }

    public static String dimension(Level level) {
        return key(level.dimension());
    }

    public static <T> String keyOf(Holder<T> holder) {
        return holder.unwrapKey().map(Mc::key).orElse("");
    }

    public static <T> Stream<Holder.Reference<T>> holders(Registry<T> registry) {
        return registry.holders();
    }

    /** A registry entry by id, when the registry has one. */
    public static <T> Optional<Holder.Reference<T>> holder(Registry<T> registry, String raw) {
        return registry.getHolder(ResourceKey.create(registry.key(), id(raw)));
    }

    public static HolderLookup.RegistryLookup<Block> blockLookup() {
        return BuiltInRegistries.BLOCK.asLookup();
    }

    public static int selectedSlot(Inventory inventory) {
        return inventory.selected;
    }

    /** The lowest and highest block layer the world can hold, both inclusive. */
    public static int minY(Level level) {
        return level.getMinBuildHeight();
    }

    public static int maxY(Level level) {
        return level.getMaxBuildHeight() - 1;
    }

    /** The overworld's time of day in ticks, counting days (24000 a day). */
    public static long dayTime(Level level) {
        return level.getDayTime();
    }

    public static String profileName(GameProfile profile) {
        return profile.getName();
    }

    public static UUID profileId(GameProfile profile) {
        return profile.getId();
    }

    public static Stream<TagKey<Item>> tags(ItemStack stack) {
        return stack.getTags();
    }

    public static Stream<TagKey<Block>> tags(BlockState state) {
        return state.getTags();
    }

    public static boolean solidRender(BlockState state, BlockGetter level, BlockPos pos) {
        return state.isSolidRender(level, pos);
    }

    /** How much of an entity an explosion at a point can see, 0 to 1, as the game works it out for damage. */
    public static float seenPercent(Vec3 center, Entity entity) {
        return Explosion.getSeenPercent(center, entity);
    }

    /** How long one of this stack's items burns in a furnace, in ticks; 0 when it is no fuel. */
    public static int burnTicks(ItemStack stack) {
        return stack.isEmpty() ? 0 : ForgeHooks.getBurnTime(stack, RecipeType.SMELTING);
    }

    /** The slot an item goes to when worn, or null when it cannot be worn. */
    public static EquipmentSlot equipSlot(ItemStack stack) {
        Equipable equipable = Equipable.get(stack);
        return equipable == null ? null : equipable.getEquipmentSlot();
    }

    /** Sends a container slot click through the game's own handling, as a click on that slot would. */
    public static void click(int containerId, int slot, int button, Click click, Player player) {
        Minecraft.getInstance().gameMode.handleInventoryMouseClick(containerId, slot, button, ClickType.valueOf(click.name()), player);
    }

    /** True while a book and quill shows its signing page (title and Sign and Close), which here is a mode of the edit screen. */
    public static boolean bookSigning(Screen screen) {
        if (!(screen instanceof BookEditScreen)) {
            return false;
        }
        Component finalize = Component.translatable("book.finalizeButton");
        for (var child : screen.children()) {
            if (child instanceof AbstractWidget widget && widget.visible && widget.getMessage().equals(finalize)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isModLoaded(String modId) {
        return ModList.get().isLoaded(modId);
    }

    public static String modVersion(String modId) {
        return ModList.get().getModContainerById(modId)
                .map(mod -> mod.getModInfo().getVersion().toString()).orElse("unknown");
    }

    public static boolean isOre(BlockState state) {
        return state.is(Tags.Blocks.ORES);
    }

    public static Block shortGrassBlock() {
        return Blocks.GRASS;
    }

    public static InputStream vanillaBlockLootTable(String blockPath) throws IOException {
        if (vanillaServerPack == null) {
            vanillaServerPack = ServerPacksSource.createVanillaPackSource();
        }
        ResourceLocation table = vanillaId("loot_tables/blocks/" + blockPath + ".json");
        IoSupplier<InputStream> resource = vanillaServerPack.getResource(PackType.SERVER_DATA, table);
        if (resource != null) {
            return resource.get();
        }
        return Minecraft.class.getResourceAsStream("/data/minecraft/loot_tables/blocks/" + blockPath + ".json");
    }

    public static FoodInfo food(ItemStack stack) {
        FoodProperties props = stack.getFoodProperties(Minecraft.getInstance().player);
        if (props == null) {
            return null;
        }
        // In 1.20.1 saturationModifier is a multiplier; saturation points equal nutrition * modifier * 2.
        float saturation = props.getNutrition() * props.getSaturationModifier() * 2.0f;
        return new FoodInfo(props.getNutrition(), saturation);
    }

    public static boolean isFood(ItemStack stack) {
        return stack.getFoodProperties(Minecraft.getInstance().player) != null;
    }

    public static int bookPages(ItemStack stack) {
        CompoundTag tag = stack.getTag();
        return tag == null ? 0 : tag.getList("pages", Tag.TAG_STRING).size();
    }

    public static String bookTitle(ItemStack stack) {
        CompoundTag tag = stack.getTag();
        return tag != null && tag.contains("title", Tag.TAG_STRING) ? tag.getString("title") : null;
    }

    public static boolean sameItemAndData(ItemStack a, ItemStack b) {
        return ItemStack.isSameItemSameTags(a, b);
    }

    public static double attackDamageBonus(ItemStack stack) {
        double total = 0;
        for (AttributeModifier modifier : stack.getAttributeModifiers(EquipmentSlot.MAINHAND).get(Attributes.ATTACK_DAMAGE)) {
            total += modifier.getAmount();
        }
        return total;
    }

    public static double armorBonus(ItemStack stack, EquipmentSlot slot) {
        double total = 0;
        for (AttributeModifier modifier : stack.getAttributeModifiers(slot).get(Attributes.ARMOR)) {
            total += modifier.getAmount();
        }
        return total;
    }

    public static List<Component> tooltipLines(ItemStack stack, Level level, Player player) {
        return stack.getTooltipLines(player, TooltipFlag.Default.NORMAL);
    }

    public static boolean hasRenderedAllSections(Minecraft mc) {
        return mc.levelRenderer.hasRenderedAllChunks();
    }

    public static String effectId(MobEffectInstance effect) {
        ResourceLocation key = BuiltInRegistries.MOB_EFFECT.getKey(effect.getEffect());
        return key == null ? "unknown" : key.toString();
    }

    public static CompoundTag blockEntityTag(BlockEntity entity, Level level) {
        return entity.saveWithoutMetadata();
    }

    public static float damageAfterArmor(LivingEntity living, float damage, DamageSource source) {
        return CombatRules.getDamageAfterAbsorb(damage, living.getArmorValue(),
                (float) living.getAttributeValue(Attributes.ARMOR_TOUGHNESS));
    }

    public static CompoundTag readCompressedNbt(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return NbtIo.readCompressed(in);
        }
    }

    public static boolean isPathfindableLand(BlockState state) {
        return state.isPathfindable(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, PathComputationType.LAND);
    }

    public static boolean isKeyBindsScreen(Screen screen) {
        return screen instanceof KeyBindsScreen;
    }

    public static boolean isPackConfirmScreen(Screen screen) {
        return screen instanceof ConfirmScreen confirm
                && confirm.getTitle().getContents() instanceof TranslatableContents tc
                && ("multiplayer.requiredTexturePrompt.line1".equals(tc.getKey())
                        || "multiplayer.texturePrompt.line1".equals(tc.getKey()));
    }

    public static Component disconnectLabel() {
        return Component.translatable("menu.disconnect");
    }

    public static double blockReach(LocalPlayer player) {
        return player.getBlockReach();
    }

    public static List<String> doneAdvancements(LocalPlayer player) {
        Map<Advancement, AdvancementProgress> progress = ((ClientAdvancementsAccessor) player.connection.getAdvancements()).cogito$progress();
        List<String> done = new ArrayList<>();
        progress.forEach((advancement, state) -> {
            if (state.isDone() && advancement.getDisplay() != null) {
                done.add(advancement.getId().toString());
            }
        });
        return done;
    }

    public static void prepareBaritoneDrops() {
        BlockOptionalMeta.getManager();
    }

    // NBT reads that give an empty tag or 0 when the value is missing or of another type.

    public static ListTag list(CompoundTag tag, String key) {
        return tag.get(key) instanceof ListTag list ? list : new ListTag();
    }

    public static ListTag list(ListTag list, int index) {
        return list.getList(index);
    }

    public static CompoundTag compound(ListTag list, int index) {
        return list.getCompound(index);
    }

    public static int intAt(ListTag list, int index) {
        return list.getInt(index);
    }

    public static int intOf(CompoundTag tag, String key) {
        return tag.getInt(key);
    }

    public static String stringOf(CompoundTag tag, String key) {
        return tag.getString(key);
    }

    public static java.util.Set<String> keys(CompoundTag tag) {
        return tag.getAllKeys();
    }

    /** A key binding under the controls screen's Miscellaneous heading. */
    public static KeyMapping keyMapping(String name, int key) {
        return new KeyMapping(name, InputConstants.Type.KEYSYM, key, "key.categories.misc");
    }

    /** Client thread. A line in the chat window only: never sent to the server, and not heard as chat. */
    public static void localMessage(net.minecraft.network.chat.Component line) {
        Minecraft.getInstance().gui.getChat().addMessage(line);
    }

    /** Runs {@code hook} once as the game shuts down; 1.20.1 Forge has no client-only stopping event. */
    public static void onClientStopping(Runnable hook) {
        net.minecraftforge.common.MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.event.GameShuttingDownEvent event) -> hook.run());
    }

    /** Leaves no entry of the key binds screen waiting for a key, if that screen is open; anything else is untouched. */
    public static void clearKeyBindSelection(net.minecraft.client.gui.screens.Screen screen) {
        if (screen instanceof net.minecraft.client.gui.screens.controls.KeyBindsScreen keyBinds) {
            keyBinds.selectedKey = null;
        }
    }

    public static InputConstants.Key boundKey(KeyMapping mapping) {
        return mapping.getKey();
    }

    public static Map<String, String> languageData() {
        return net.minecraft.locale.Language.getInstance().getLanguageData();
    }
}
