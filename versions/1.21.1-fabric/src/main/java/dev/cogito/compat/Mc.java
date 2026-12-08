package dev.cogito.compat;

import baritone.api.utils.BlockOptionalMeta;
import dev.cogito.bot.ApiError;
import com.mojang.authlib.GameProfile;
import com.mojang.blaze3d.platform.InputConstants;
import dev.cogito.bot.Bot;
import dev.cogito.mixin.ClientAdvancementsAccessor;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.controls.KeyBindsScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.Registry;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.resources.IoSupplier;
import net.minecraft.tags.TagKey;
import net.minecraft.world.damagesource.CombatRules;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.Equipable;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.registry.FuelRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.pathfinder.PathComputationType;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Minecraft 1.21.1 (Fabric): the game calls whose names or shapes differ between the supported versions.
 * Every version has a class of this name with the same methods; the shared code calls only these.
 * Ids come back as the version's own id type, so callers keep them in {@code var} or pass them straight on.
 */
public final class Mc {
    public static final String DEFAULT_NAMESPACE = ResourceLocation.DEFAULT_NAMESPACE;
    private static final TagKey<Block> ORES = TagKey.create(Registries.BLOCK, ResourceLocation.fromNamespaceAndPath("c", "ores"));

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

    public static ResourceLocation vanillaId(String path) {
        return ResourceLocation.withDefaultNamespace(path);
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
    public static <T> java.util.Optional<Holder.Reference<T>> holder(Registry<T> registry, String raw) {
        return registry.getHolder(id(raw));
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
        if (stack.isEmpty()) {
            return 0;
        }
        Integer ticks = FuelRegistry.INSTANCE.get(stack.getItem());
        return ticks == null ? 0 : ticks;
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
    public static boolean bookSigning(net.minecraft.client.gui.screens.Screen screen) {
        if (!(screen instanceof net.minecraft.client.gui.screens.inventory.BookEditScreen)) {
            return false;
        }
        net.minecraft.network.chat.Component finalize = net.minecraft.network.chat.Component.translatable("book.finalizeButton");
        for (var child : screen.children()) {
            if (child instanceof net.minecraft.client.gui.components.AbstractWidget widget && widget.visible && widget.getMessage().equals(finalize)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isModLoaded(String modId) {
        return FabricLoader.getInstance().isModLoaded(modId);
    }

    public static String modVersion(String modId) {
        return FabricLoader.getInstance().getModContainer(modId)
                .map(mod -> mod.getMetadata().getVersion().getFriendlyString()).orElse("unknown");
    }

    public static boolean isOre(BlockState state) {
        return state.is(ORES);
    }

    public static Block shortGrassBlock() {
        return Blocks.SHORT_GRASS;
    }

    public static @Nullable InputStream vanillaBlockLootTable(String blockPath) throws IOException {
        IoSupplier<InputStream> resource = Bot.mc().getVanillaPackResources()
                .getResource(PackType.SERVER_DATA, vanillaId("loot_table/blocks/" + blockPath + ".json"));
        return resource == null ? null : resource.get();
    }

    public static @Nullable FoodInfo food(ItemStack stack) {
        FoodProperties props = stack.get(DataComponents.FOOD);
        return props == null ? null : new FoodInfo(props.nutrition(), props.saturation());
    }

    public static boolean isFood(ItemStack stack) {
        return stack.has(DataComponents.FOOD);
    }

    public static int bookPages(ItemStack stack) {
        var written = stack.get(DataComponents.WRITTEN_BOOK_CONTENT);
        var draft = stack.get(DataComponents.WRITABLE_BOOK_CONTENT);
        return written != null ? written.pages().size() : draft != null ? draft.pages().size() : 0;
    }

    public static @Nullable String bookTitle(ItemStack stack) {
        var written = stack.get(DataComponents.WRITTEN_BOOK_CONTENT);
        return written == null ? null : written.title().raw();
    }

    public static boolean sameItemAndData(ItemStack a, ItemStack b) {
        return ItemStack.isSameItemSameComponents(a, b);
    }

    public static double attackDamageBonus(ItemStack stack) {
        double[] total = {0};
        stack.forEachModifier(EquipmentSlot.MAINHAND, (attribute, modifier) -> {
            if (attribute.is(Attributes.ATTACK_DAMAGE)) {
                total[0] += modifier.amount();
            }
        });
        return total[0];
    }

    public static double armorBonus(ItemStack stack, EquipmentSlot slot) {
        double[] total = {0};
        stack.forEachModifier(slot, (attribute, modifier) -> {
            if (attribute.is(Attributes.ARMOR)) {
                total[0] += modifier.amount();
            }
        });
        return total[0];
    }

    public static List<Component> tooltipLines(ItemStack stack, Level level, Player player) {
        return stack.getTooltipLines(Item.TooltipContext.of(level), player, TooltipFlag.NORMAL);
    }

    public static boolean hasRenderedAllSections(Minecraft mc) {
        return mc.levelRenderer.hasRenderedAllSections();
    }

    public static String effectId(MobEffectInstance effect) {
        return effect.getEffect().unwrapKey().map(Mc::key).orElse("unknown");
    }

    public static CompoundTag blockEntityTag(BlockEntity entity, Level level) {
        return entity.saveWithoutMetadata(level.registryAccess());
    }

    public static float damageAfterArmor(LivingEntity living, float damage, DamageSource source) {
        return CombatRules.getDamageAfterAbsorb(living, damage, source, living.getArmorValue(),
                (float) living.getAttributeValue(Attributes.ARMOR_TOUGHNESS));
    }

    public static CompoundTag readCompressedNbt(Path file) throws IOException {
        return NbtIo.readCompressed(file, NbtAccounter.unlimitedHeap());
    }

    public static boolean isPathfindableLand(BlockState state) {
        return state.isPathfindable(PathComputationType.LAND);
    }

    public static boolean isKeyBindsScreen(@Nullable Screen screen) {
        return screen instanceof KeyBindsScreen;
    }

    public static boolean isPackConfirmScreen(@Nullable Screen screen) {
        return screen instanceof ConfirmScreen && screen.getClass().getSimpleName().contains("PackConfirm");
    }

    public static Component disconnectLabel() {
        return CommonComponents.GUI_DISCONNECT;
    }

    public static double blockReach(LocalPlayer player) {
        return player.blockInteractionRange();
    }

    public static List<String> doneAdvancements(LocalPlayer player) {
        Map<AdvancementHolder, AdvancementProgress> progress = ((ClientAdvancementsAccessor) player.connection.getAdvancements()).cogito$progress();
        List<String> done = new ArrayList<>();
        progress.forEach((holder, state) -> {
            if (state.isDone() && holder.value().display().isPresent()) {
                done.add(holder.id().toString());
            }
        });
        return done;
    }

    public static void prepareBaritoneDrops() {
        BlockOptionalMeta.ServerLevelStub.fastCreate().registryAccess();
    }

    // NBT reads that give an empty tag or 0 when the value is missing or of another type.

    public static net.minecraft.nbt.ListTag list(net.minecraft.nbt.CompoundTag tag, String key) {
        return tag.get(key) instanceof net.minecraft.nbt.ListTag list ? list : new net.minecraft.nbt.ListTag();
    }

    public static net.minecraft.nbt.ListTag list(net.minecraft.nbt.ListTag list, int index) {
        return list.getList(index);
    }

    public static net.minecraft.nbt.CompoundTag compound(net.minecraft.nbt.ListTag list, int index) {
        return list.getCompound(index);
    }

    public static int intAt(net.minecraft.nbt.ListTag list, int index) {
        return list.getInt(index);
    }

    public static int intOf(net.minecraft.nbt.CompoundTag tag, String key) {
        return tag.getInt(key);
    }

    public static String stringOf(net.minecraft.nbt.CompoundTag tag, String key) {
        return tag.getString(key);
    }

    public static java.util.Set<String> keys(net.minecraft.nbt.CompoundTag tag) {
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

    /** Runs {@code hook} once as the client is stopping, before it leaves the world it is in. */
    public static void onClientStopping(Runnable hook) {
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> hook.run());
    }

    /** Leaves no entry of the key binds screen waiting for a key, if that screen is open; anything else is untouched. */
    public static void clearKeyBindSelection(net.minecraft.client.gui.screens.Screen screen) {
        if (screen instanceof net.minecraft.client.gui.screens.options.controls.KeyBindsScreen keyBinds) {
            keyBinds.selectedKey = null;
        }
    }

    public static InputConstants.Key boundKey(KeyMapping mapping) {
        return net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper.getBoundKeyOf(mapping);
    }

    public static Map<String, String> languageData() {
        return net.minecraft.locale.Language.getInstance() instanceof dev.cogito.mixin.ClientLanguageAccessor lang
                ? lang.cogito$storage()
                : Map.of();
    }
}
