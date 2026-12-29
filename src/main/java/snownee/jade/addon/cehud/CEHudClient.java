package snownee.jade.addon.cehud;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.zip.GZIPInputStream;

import org.jspecify.annotations.Nullable;

import com.google.gson.JsonParser;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.serialization.DynamicOps;
import com.mojang.serialization.JsonOps;

import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntSet;
import it.unimi.dsi.fastutil.ints.IntSets;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Hud;
import net.minecraft.client.gui.layouts.LayoutElement;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentSerialization;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.HitResult;
import snownee.jade.Jade;
import snownee.jade.api.Accessor;
import snownee.jade.api.JadeIds;
import snownee.jade.api.config.IPluginConfig;
import snownee.jade.api.config.IWailaConfig;
import snownee.jade.api.theme.IThemeHelper;
import snownee.jade.api.ui.BoxElement;
import snownee.jade.api.ui.Element;
import snownee.jade.api.ui.JadeUI;
import snownee.jade.impl.BlockAccessorImpl;
import snownee.jade.impl.EntityAccessorImpl;
import snownee.jade.impl.Tooltip;
import snownee.jade.impl.ui.ArmorElement;
import snownee.jade.impl.ui.HealthElement;

/**
 * Client side of the CEBlockHud bridge. CraftEngine blocks look like vanilla carrier blocks (or, with the CraftEngine
 * client mod, like its {@code craftengine:custom_N} placeholder blocks) to the client;
 * the server pushes the real name/source/extra lines for the block the player looks at, and this class
 * swaps them into Jade's tooltip. All methods run on the client thread.
 */
public final class CEHudClient {
	public static final Identifier EXTRA_TAG = Identifier.fromNamespaceAndPath(CEHudPackets.NAMESPACE, "extra");
	/** How long to show nothing while waiting for the server to describe a carrier block seen for the first time. */
	private static final long HOLD_MILLIS = 400;
	private static final String CRAFTENGINE_NAMESPACE = "craftengine";
	private static final int MAX_ENTRIES = 1024;
	private static final Component CHECK = Component.literal("✔");
	private static final Component CROSS = Component.literal("✕");
	private static final Set<Identifier> KEPT_TAGS = Set.of(
			JadeIds.CORE_OBJECT_NAME,
			JadeIds.CORE_ROOT_ICON,
			JadeIds.CORE_MOD_NAME,
			JadeIds.CORE_DISTANCE,
			JadeIds.CORE_COORDINATES,
			JadeIds.CORE_REL_COORDINATES,
			JadeIds.CORE_BLOCK_FACE,
			EXTRA_TAG);

	private static boolean serverSupported;
	private static Set<BlockState> carriers = Set.of();
	private static final Map<BlockPos, Entry> blocks = lru();
	private static final Map<BlockPos, Boolean> vanillaBlocks = lru();
	private static final Int2ObjectMap<Entry> entities = new Int2ObjectOpenHashMap<>();
	private static IntSet mobIds = IntSets.EMPTY_SET;
	private static @Nullable Entry mob;
	private static @Nullable ClientLevel level;
	private static @Nullable BlockPos pendingPos;
	private static long pendingSince;
	private static @Nullable Accessor<?> matchedAccessor;
	private static @Nullable Entry matched;

	private record Entry(Component name, Component source, List<Component> extras, ItemStack icon,
			CEHudPackets.@Nullable Harvest harvest, List<ItemStack> tools, CEHudPackets.@Nullable Vitals vitals) {
	}

	private CEHudClient() {
	}

	public static void reset() {
		serverSupported = false;
		carriers = Set.of();
		clearTargets();
	}

	private static void clearTargets() {
		blocks.clear();
		vanillaBlocks.clear();
		entities.clear();
		forgetMob();
		pendingPos = null;
		matchedAccessor = null;
		matched = null;
	}

	public static boolean isFurnitureEntity(int entityId) {
		return serverSupported && entities.containsKey(entityId);
	}

	private static void forgetMob() {
		mobIds = IntSets.EMPTY_SET;
		mob = null;
	}

	/**
	 * The mob or vehicle the server says the player looks at: its host is invisible, so Jade would pass through it.
	 */
	public static boolean isMobEntity(Entity target, Entity viewEntity) {
		return serverSupported && mobIds.contains(target.getId()) && !target.isRemoved() && !isRiding(viewEntity, target);
	}

	private static boolean isRiding(Entity viewEntity, Entity target) {
		for (Entity vehicle = viewEntity.getVehicle(); vehicle != null; vehicle = vehicle.getVehicle()) {
			if (vehicle == target || mobIds.contains(vehicle.getId())) {
				return true;
			}
		}
		return target.hasIndirectPassenger(viewEntity) || viewEntity.hasIndirectPassenger(target);
	}

	/**
	 * CraftEngine draws entity-rendered blocks and furniture with display entities. Vanilla never targets them, but
	 * Jade's own entity sweep inflates their empty bounding box, so the middle of e.g. a crystal cluster would show
	 * the display's backing item ("Paper") instead of the block behind it.
	 */
	public static boolean isRendererEntity(Entity entity) {
		return serverSupported && (entity instanceof Display.ItemDisplay || entity instanceof Display.BlockDisplay);
	}

	/**
	 * With "real custom blocks" enabled, the CraftEngine client mod registers placeholder blocks
	 * ({@code craftengine:custom_N}) and the server sends those instead of vanilla carriers. They are always CE blocks,
	 * but never part of the server's carrier list.
	 */
	private static boolean isCraftEnginePlaceholder(BlockState state) {
		return CRAFTENGINE_NAMESPACE.equals(BuiltInRegistries.BLOCK.getKey(state.getBlock()).getNamespace());
	}

	public static void handleCarriers(CEHudPackets.Carriers payload) {
		if (!CEHudPackets.isSupported(payload.protocol())) {
			return;
		}
		Set<BlockState> states = new HashSet<>();
		HolderLookup<net.minecraft.world.level.block.Block> lookup = BuiltInRegistries.BLOCK;
		try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(payload.gzipped()))) {
			FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.wrappedBuffer(in.readAllBytes()));
			int count = buf.readVarInt();
			for (int i = 0; i < count; i++) {
				String raw = buf.readUtf();
				try {
					states.add(BlockStateParser.parseForBlock(lookup, raw, false).blockState());
				} catch (CommandSyntaxException e) {
					Jade.LOGGER.debug("[CEHud] Unknown carrier state {}", raw);
				}
			}
		} catch (IOException | RuntimeException e) {
			Jade.LOGGER.warn("[CEHud] Failed to read carrier states", e);
			return;
		}
		carriers = Set.copyOf(states);
		serverSupported = true;
		clearTargets();
		Jade.LOGGER.info("[CEHud] Server supports CE Block HUD ({} carrier states)", states.size());
	}

	public static void handleTarget(CEHudPackets.Target payload) {
		if (!CEHudPackets.isSupported(payload.protocol())) {
			return;
		}
		checkLevel();
		switch (payload.kind()) {
			case CEHudPackets.KIND_RESET -> reset();
			case CEHudPackets.KIND_BLOCK -> {
				BlockPos pos = new BlockPos(payload.x(), payload.y(), payload.z());
				vanillaBlocks.remove(pos);
				blocks.put(pos, toEntry(payload.info(), null));
			}
			case CEHudPackets.KIND_VANILLA -> {
				BlockPos pos = new BlockPos(payload.x(), payload.y(), payload.z());
				blocks.remove(pos);
				vanillaBlocks.put(pos, Boolean.TRUE);
			}
			case CEHudPackets.KIND_ENTITY -> {
				Entry entry = toEntry(payload.info(), null);
				if (entities.size() > MAX_ENTRIES) {
					entities.clear();
				}
				for (int id : payload.entityIds()) {
					entities.put(id, entry);
				}
			}
			case CEHudPackets.KIND_MOB -> {
				mobIds = new IntOpenHashSet(payload.entityIds());
				mob = toEntry(payload.info(), payload.vitals());
			}
			case CEHudPackets.KIND_NO_MOB -> forgetMob();
			default -> {
			}
		}
	}

	public static void onEntityLeave(int entityId) {
		entities.remove(entityId);
	}

	public static @Nullable Accessor<?> onRayTrace(HitResult hitResult, @Nullable Accessor<?> accessor, @Nullable Accessor<?> original) {
		matchedAccessor = null;
		matched = null;
		if (!serverSupported || accessor == null) {
			return accessor;
		}
		checkLevel();
		if (accessor instanceof BlockAccessorImpl block) {
			BlockState state = block.getBlockState();
			boolean placeholder = isCraftEnginePlaceholder(state);
			if (!placeholder && !carriers.contains(state)) {
				return accessor;
			}
			BlockPos pos = block.getPosition();
			Entry entry = blocks.get(pos);
			if (entry != null) {
				ItemStack fallback = state.getBlock().asItem() == Items.AIR ? new ItemStack(Items.PAPER) : new ItemStack(state.getBlock());
				block.setServersideRep(representation(entry, fallback));
				matchedAccessor = accessor;
				matched = entry;
				return accessor;
			}
			if (vanillaBlocks.containsKey(pos)) {
				return placeholder ? null : accessor;
			}
			long now = System.currentTimeMillis();
			if (!pos.equals(pendingPos)) {
				pendingPos = pos.immutable();
				pendingSince = now;
			}
			if (now - pendingSince < HOLD_MILLIS) {
				return null;
			}
			return accessor;
		}
		if (accessor instanceof EntityAccessorImpl entityAccessor) {
			Entity entity = entityAccessor.getEntity();
			Entry entry = mob != null && mobIds.contains(entity.getId()) ? mob : entities.get(entity.getId());
			if (entry != null) {
				entityAccessor.setServersideRep(representation(entry, new ItemStack(Items.PAPER)));
				matchedAccessor = accessor;
				matched = entry;
			}
		}
		return accessor;
	}

	public static void onTooltipCollected(BoxElement root, Accessor<?> accessor) {
		Entry entry = matched;
		if (entry == null || accessor != matchedAccessor) {
			return;
		}
		Tooltip tooltip = root.getTooltip();
		tooltip.lines.removeIf(line -> {
			line.elements().removeIf(element -> element instanceof Element tagged && tagged.getTag() != null &&
					!KEPT_TAGS.contains(tagged.getTag()));
			return line.elements().isEmpty();
		});
		tooltip.isDirty = true;
		tooltip.replace(JadeIds.CORE_MOD_NAME, $ -> List.of(List.of(IThemeHelper.get().modNameElement(entry.source().copy()))));
		int index = nameLineIndex(tooltip);
		for (Component extra : entry.extras()) {
			index++;
			tooltip.add(Math.min(index, tooltip.size()), JadeUI.text(extra).tag(EXTRA_TAG));
		}
		if (entry.vitals() != null) {
			addVitals(tooltip, index + 1 - entry.extras().size(), entry.vitals());
		}
		if (entry.harvest() != null) {
			addHarvest(tooltip, entry, accessor.getPlayer());
		}
		if (entry.vitals() != null && entry.icon().isEmpty()) {
			root.setIcon(null);
			return;
		}
		tooltip.setIcon(IThemeHelper.get().theme().modifyIcon(JadeUI.item(accessor.getServersideRep())));
	}

	/** Same layout and options as Jade's EntityHealthAndArmorProvider, but with the mob's values instead of its host's. */
	private static void addVitals(Tooltip tooltip, int index, CEHudPackets.Vitals vitals) {
		IPluginConfig config = IWailaConfig.get().plugin();
		HealthElement health = null;
		ArmorElement armor = null;
		if (config.get(JadeIds.MC_ENTITY_HEALTH) && vitals.maxHealth() > 0) {
			health = new HealthElement(vitals.frozen() ? Hud.HeartType.FROZEN : Hud.HeartType.NORMAL,
					vitals.maxHealth(), vitals.health(), vitals.absorption());
			health.tag(JadeIds.MC_ENTITY_HEALTH);
		}
		if (config.get(JadeIds.MC_ENTITY_ARMOR) && vitals.armor() > 0) {
			armor = new ArmorElement(vitals.armor());
			armor.tag(JadeIds.MC_ENTITY_ARMOR);
		}
		if (health != null && armor != null && health.showText() && armor.showText()) {
			tooltip.add(Math.min(index, tooltip.size()), List.of(health, JadeUI.spacer(4, 0), armor));
			return;
		}
		if (armor != null) {
			tooltip.add(Math.min(index, tooltip.size()), armor);
		}
		if (health != null) {
			tooltip.add(Math.min(index, tooltip.size()), health);
		}
	}

	/** Same layout and options as Jade's HarvestToolProvider, but with the server's answer for the CE block. */
	private static void addHarvest(Tooltip tooltip, Entry entry, Player player) {
		CEHudPackets.Harvest harvest = Objects.requireNonNull(entry.harvest());
		IPluginConfig config = IWailaConfig.get().plugin();
		if (!config.get(JadeIds.MC_HARVEST_TOOL)) {
			return;
		}
		if (!config.get(JadeIds.MC_HARVEST_TOOL_CREATIVE) && (player.isCreative() || player.isSpectator())) {
			return;
		}
		IThemeHelper theme = IThemeHelper.get();
		if (harvest.unbreakable()) {
			if (config.get(JadeIds.MC_SHOW_UNBREAKABLE)) {
				Component text = theme.failure(Component.translatable("jade.harvest_tool.unbreakable"));
				tooltip.add(JadeUI.text(text).narration("").tag(JadeIds.MC_HARVEST_TOOL));
			}
			return;
		}
		if (!harvest.requiresTool() && !config.get(JadeIds.MC_EFFECTIVE_TOOL)) {
			return;
		}
		boolean showMark = harvest.canHarvest() != null && (harvest.requiresTool() || !harvest.canHarvest());
		if (entry.tools().isEmpty() && !showMark) {
			return;
		}
		boolean newLine = config.get(JadeIds.MC_HARVEST_TOOL_NEW_LINE);
		int offsetY = -3;
		List<Element> elements = new ArrayList<>();
		elements.add(JadeUI.spacer(newLine ? -2 : 5, newLine ? 10 : 0).flexGrow(1000));
		for (ItemStack tool : entry.tools()) {
			elements.add(JadeUI.item(tool, 0.75f).offset(-1, offsetY).size(10, 0));
		}
		if (showMark) {
			Component mark = harvest.canHarvest() ? theme.success(CHECK) : theme.danger(CROSS);
			elements.add(JadeUI.text(mark).scale(0.75F).size(0, 0).offset(-3, 6 + offsetY));
		}
		for (Element element : elements) {
			element.narration("").tag(JadeIds.MC_HARVEST_TOOL);
		}
		if (newLine) {
			tooltip.add(elements);
		} else {
			tooltip.append(0, elements);
		}
	}

	private static int nameLineIndex(Tooltip tooltip) {
		for (int i = 0; i < tooltip.lines.size(); i++) {
			for (LayoutElement element : tooltip.lines.get(i).elements()) {
				if (element instanceof Element tagged && JadeIds.CORE_OBJECT_NAME.equals(tagged.getTag())) {
					return i;
				}
			}
		}
		return -1;
	}

	private static ItemStack representation(Entry entry, ItemStack fallback) {
		ItemStack stack = entry.icon().isEmpty() ? fallback : entry.icon().copy();
		stack.remove(DataComponents.CUSTOM_NAME);
		stack.set(DataComponents.ITEM_NAME, entry.name());
		return stack;
	}

	private static Entry toEntry(CEHudPackets.@Nullable Info info, CEHudPackets.@Nullable Vitals vitals) {
		if (info == null) {
			return new Entry(Component.empty(), Component.empty(), List.of(), ItemStack.EMPTY, null, List.of(), vitals);
		}
		List<Component> extras = new ArrayList<>(info.extraJson().size());
		for (String json : info.extraJson()) {
			extras.add(parse(json));
		}
		List<ItemStack> tools = new ArrayList<>();
		if (info.harvest() != null) {
			for (String tool : info.harvest().tools()) {
				ItemStack stack = icon(tool, "");
				if (!stack.isEmpty()) {
					tools.add(stack);
				}
			}
		}
		return new Entry(parse(info.nameJson()), parse(info.sourceJson()), List.copyOf(extras),
				icon(info.iconItem(), info.iconModel()), info.harvest(), List.copyOf(tools), vitals);
	}

	private static Component parse(String json) {
		if (json.isEmpty()) {
			return Component.empty();
		}
		try {
			DynamicOps<com.google.gson.JsonElement> ops = JsonOps.INSTANCE;
			var connection = Minecraft.getInstance().getConnection();
			if (connection != null) {
				ops = connection.registryAccess().createSerializationContext(JsonOps.INSTANCE);
			}
			return ComponentSerialization.CODEC.parse(ops, JsonParser.parseString(json))
					.resultOrPartial(error -> Jade.LOGGER.debug("[CEHud] Bad component {}: {}", json, error))
					.orElseGet(() -> Component.literal(json));
		} catch (RuntimeException e) {
			return Component.literal(json);
		}
	}

	private static ItemStack icon(String itemId, String modelId) {
		Identifier id = itemId.isEmpty() ? null : Identifier.tryParse(itemId);
		if (id == null) {
			return ItemStack.EMPTY;
		}
		Item item = BuiltInRegistries.ITEM.getOptional(id).orElse(Items.AIR);
		if (item == Items.AIR) {
			return ItemStack.EMPTY;
		}
		ItemStack stack = new ItemStack(item);
		Identifier model = modelId.isEmpty() ? null : Identifier.tryParse(modelId);
		if (model != null) {
			stack.set(DataComponents.ITEM_MODEL, model);
		}
		return stack;
	}

	private static void checkLevel() {
		ClientLevel current = Minecraft.getInstance().level;
		if (current != level) {
			level = current;
			clearTargets();
		}
	}

	private static <K, V> Map<K, V> lru() {
		return new LinkedHashMap<>(64, 0.75f, true) {
			@Override
			protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
				return size() > MAX_ENTRIES;
			}
		};
	}
}
