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
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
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
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.equipment.Equippable;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.ServerExplosion;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.pathfinder.PathComputationType;
import net.minecraft.world.phys.Vec3;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.registries.Registries;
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
 * Minecraft 26.1.2 (Fabric): the game calls whose names or shapes differ between the supported versions.
 * Every version has a class of this name with the same methods; the shared code calls only these.
 * Ids come back as the version's own id type, so callers keep them in {@code var} or pass them straight on.
 */
public final class Mc {
    public static final String DEFAULT_NAMESPACE = Identifier.DEFAULT_NAMESPACE;
    private static final TagKey<Block> ORES = TagKey.create(Registries.BLOCK, Identifier.fromNamespaceAndPath("c", "ores"));

    private Mc() {}

    /** An id from text, "minecraft:" when it names no namespace; a bad_argument error when it is not an id. */
    public static Identifier id(String raw) {
        Identifier parsed = Identifier.tryParse(raw.contains(":") ? raw : "minecraft:" + raw);
        if (parsed == null) {
            throw new ApiError("bad_argument", "'" + raw + "' is not a valid id");
        }
        return parsed;
    }

    /** An id from text, or null when the text is not one. */
    public static Identifier tryId(String text) {
        return Identifier.tryParse(text);
    }

    public static Identifier vanillaId(String path) {
        return Identifier.withDefaultNamespace(path);
    }

    /** A registry key's id as text, such as "minecraft:overworld". */
    public static String key(ResourceKey<?> key) {
        return key.identifier().toString();
    }

    public static String dimension(Level level) {
        return key(level.dimension());
    }

    public static <T> String keyOf(Holder<T> holder) {
        return holder.unwrapKey().map(Mc::key).orElse("");
    }

    public static <T> Stream<Holder.Reference<T>> holders(Registry<T> registry) {
        return registry.listElements();
    }

    /** A registry entry by id, when the registry has one. */
    public static <T> java.util.Optional<Holder.Reference<T>> holder(Registry<T> registry, String raw) {
        return registry.get(id(raw));
    }

    public static HolderLookup.RegistryLookup<Block> blockLookup() {
        return BuiltInRegistries.BLOCK;
    }

    public static int selectedSlot(Inventory inventory) {
        return inventory.getSelectedSlot();
    }

    /** The lowest and highest block layer the world can hold, both inclusive. */
    public static int minY(Level level) {
        return level.getMinY();
    }

    public static int maxY(Level level) {
        return level.getMaxY();
    }

    /** The overworld's time of day in ticks, counting days (24000 a day). */
    public static long dayTime(Level level) {
        return level.getOverworldClockTime();
    }

    public static String profileName(GameProfile profile) {
        return profile.name();
    }

    public static UUID profileId(GameProfile profile) {
        return profile.id();
    }

    public static Stream<TagKey<Item>> tags(ItemStack stack) {
        return stack.typeHolder().tags();
    }

    public static Stream<TagKey<Block>> tags(BlockState state) {
        return state.typeHolder().tags();
    }

    public static boolean solidRender(BlockState state, BlockGetter level, BlockPos pos) {
        return state.isSolidRender();
    }

    /** How much of an entity an explosion at a point can see, 0 to 1, as the game works it out for damage. */
    public static float seenPercent(Vec3 center, Entity entity) {
        return ServerExplosion.getSeenPercent(center, entity);
    }

    /** How long one of this stack's items burns in a furnace, in ticks; 0 when it is no fuel. */
    public static int burnTicks(ItemStack stack) {
        return Minecraft.getInstance().level.fuelValues().burnDuration(stack);
    }

    /** The slot an item goes to when worn, or null when it cannot be worn. */
    public static EquipmentSlot equipSlot(ItemStack stack) {
        Equippable equippable = stack.get(DataComponents.EQUIPPABLE);
        return equippable == null ? null : equippable.slot();
    }

    /** Sends a container slot click through the game's own handling, as a click on that slot would. */
    public static void click(int containerId, int slot, int button, Click click, Player player) {
        Minecraft.getInstance().gameMode.handleContainerInput(containerId, slot, button, ContainerInput.valueOf(click.name()), player);
    }

    /** True while a book and quill shows its signing page (title and Sign and Close). */
    public static boolean bookSigning(net.minecraft.client.gui.screens.Screen screen) {
        return screen instanceof net.minecraft.client.gui.screens.inventory.BookSignScreen;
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
        return tag.getListOrEmpty(key);
    }

    public static net.minecraft.nbt.ListTag list(net.minecraft.nbt.ListTag list, int index) {
        return list.getListOrEmpty(index);
    }

    public static net.minecraft.nbt.CompoundTag compound(net.minecraft.nbt.ListTag list, int index) {
        return list.getCompoundOrEmpty(index);
    }

    public static int intAt(net.minecraft.nbt.ListTag list, int index) {
        return list.getIntOr(index, 0);
    }

    public static int intOf(net.minecraft.nbt.CompoundTag tag, String key) {
        return tag.getIntOr(key, 0);
    }

    public static String stringOf(net.minecraft.nbt.CompoundTag tag, String key) {
        return tag.getStringOr(key, "");
    }

    public static java.util.Set<String> keys(net.minecraft.nbt.CompoundTag tag) {
        return tag.keySet();
    }

    /** A key binding under the controls screen's Miscellaneous heading. */
    public static KeyMapping keyMapping(String name, int key) {
        return new KeyMapping(name, InputConstants.Type.KEYSYM, key, KeyMapping.Category.MISC);
    }

    /** Client thread. A line in the chat window only: never sent to the server, and not heard as chat. */
    public static void localMessage(net.minecraft.network.chat.Component line) {
        Minecraft.getInstance().gui.getChat().addClientSystemMessage(line);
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
        return KeyMappingHelper.getBoundKeyOf(mapping);
    }

    public static Map<String, String> languageData() {
        return net.minecraft.locale.Language.getInstance() instanceof dev.cogito.mixin.ClientLanguageAccessor lang
                ? lang.cogito$storage()
                : Map.of();
    }
}
