/*
 * Copyright (c) 2025, Corta Labs
 * BSD 2-Clause License. See LICENSE.
 */
package com.cortalabs.osrs.analytics.collector;

import com.cortalabs.osrs.analytics.AnalyticsConfig;
import com.cortalabs.osrs.analytics.dto.EquipmentState;
import com.cortalabs.osrs.analytics.dto.ItemEntry;
import com.cortalabs.osrs.analytics.transport.AnalyticsClient;
import com.cortalabs.osrs.analytics.transport.EventCategory;
import com.google.common.hash.Hashing;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.StringJoiner;
import java.util.function.IntToLongFunction;
import java.util.function.LongSupplier;
import javax.inject.Inject;
import javax.inject.Singleton;
import net.runelite.api.Client;
import net.runelite.api.EquipmentInventorySlot;
import net.runelite.api.GameState;
import net.runelite.api.InventoryID;
import net.runelite.api.Item;
import net.runelite.api.ItemContainer;
import net.runelite.api.events.ItemContainerChanged;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.GameTick;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.game.ItemManager;

/**
 * Snapshots worn equipment and inventory. Container changes are debounced so a
 * burst of updates (e.g. re-equipping a set) yields at most one send per
 * {@link #DEBOUNCE_MS}.
 *
 * <p>A debounced snapshot identical to the last one sent for the same account is
 * suppressed via {@link AccountKeyedDeltaGuard} — a change burst that nets back to
 * the previous state (withdraw-then-redeposit, a transient the container settles
 * out of) does not need another full equipment row for
 * the progression report. Live reads retain the original snapshot timestamp.
 * The quest lane can separately confirm the quantity sets without sending a
 * priced loadout again.
 */
@Singleton
public class EquipmentCollector
{
	private static final long DEBOUNCE_MS = 3_000L;
	/** Single tracked entity for this whole-snapshot collector. */
	private static final String SNAPSHOT_KEY = "equipment";

	private final Client client;
	private final AnalyticsClient analytics;
	private final AnalyticsConfig config;
	private final IntToLongFunction unitValue;
	private final LongSupplier clockMs;
	private final AccountKeyedDeltaGuard delta = new AccountKeyedDeltaGuard();

	private boolean dirty = true;
	private boolean forceSnapshot = true;
	private long lastSendMs;

	@Inject
	public EquipmentCollector(Client client, AnalyticsClient analytics, AnalyticsConfig config, ItemManager itemManager)
	{
		this(client, analytics, config, id -> ItemValues.unitValue(itemManager, id), System::currentTimeMillis);
	}

	EquipmentCollector(Client client, AnalyticsClient analytics, AnalyticsConfig config, IntToLongFunction unitValue, LongSupplier clockMs)
	{
		this.client = client;
		this.analytics = analytics;
		this.config = config;
		this.unitValue = unitValue;
		this.clockMs = clockMs;
	}

	@Subscribe
	public void onItemContainerChanged(ItemContainerChanged event)
	{
		int id = event.getContainerId();
		if (id == InventoryID.EQUIPMENT.getId() || id == InventoryID.INVENTORY.getId())
		{
			dirty = true;
		}
	}

	@Subscribe
	public void onGameStateChanged(GameStateChanged event)
	{
		GameState state = event.getGameState();
		if (state == GameState.HOPPING || state == GameState.LOGIN_SCREEN || state == GameState.CONNECTION_LOST)
		{
			dirty = true;
			forceSnapshot = true;
		}
	}

	@Subscribe
	public void onGameTick(GameTick tick)
	{
		if (!config.enabled() || !config.trackEquipment())
		{
			dirty = true;
			forceSnapshot = true;
			return;
		}
		if (!dirty || client.getGameState() != GameState.LOGGED_IN || !containersAvailable())
		{
			return;
		}
		long nowMs = clockMs.getAsLong();
		if (nowMs - lastSendMs < DEBOUNCE_MS)
		{
			return;
		}
		String rsn = Payloads.rsn(client);
		if (rsn == null)
		{
			return;
		}
		dirty = false;
		lastSendMs = nowMs;
		snapshot(rsn);
	}

	private void snapshot(String rsn)
	{
		Map<String, Integer> equipment = new LinkedHashMap<>();
		Map<String, Integer> equipmentQuantities = new LinkedHashMap<>();
		readEquipment(equipment, equipmentQuantities);
		List<ItemEntry> inventory = readInventory();

		long accountHash = client.getAccountHash();
		// When the account hash is unknown, never suppress: emitting an occasional
		// duplicate is cheap, but suppressing under an ambiguous identity risks
		// dropping a real snapshot for a different account. Mirrors NameChangeCollector.
		boolean changed = accountHash == AccountKeyedDeltaGuard.NO_ACCOUNT ||
			delta.changed(accountHash, SNAPSHOT_KEY, signature(equipment, equipmentQuantities, inventory));
		if (!forceSnapshot && !changed)
		{
			return;
		}
		forceSnapshot = false;

		EquipmentState payload = new EquipmentState();
		Payloads.base(payload, client, rsn);
		payload.equipment = equipment;
		payload.equipmentQuantities = equipmentQuantities;
		// Prices ride along but never enter the signature: a GE price tick on an
		// unchanged loadout is not a new state (the bank's content key does the same).
		payload.equipmentValues = priceEquipment(equipment, equipmentQuantities);
		payload.inventory = priceInventory(inventory);
		payload.valuationMethod = ItemValues.METHOD;
		analytics.enqueue(EventCategory.EQUIPMENT, payload);
	}

	/**
	 * Deterministic state fingerprint of a snapshot. Equipment iterates in fixed
	 * {@link EquipmentInventorySlot} order and inventory in container-slot order, so
	 * an unchanged loadout always yields the identical string. Package-private and
	 * client-free for direct testing.
	 */
	static String signature(Map<String, Integer> equipment, List<ItemEntry> inventory)
	{
		return signature(equipment, Collections.emptyMap(), inventory);
	}

	/** As {@link #signature(Map, List)}, with worn stack sizes (ammo fired changes state). */
	static String signature(
		Map<String, Integer> equipment, Map<String, Integer> equipmentQuantities, List<ItemEntry> inventory)
	{
		StringBuilder sb = new StringBuilder("e:");
		for (Map.Entry<String, Integer> entry : equipment.entrySet())
		{
			sb.append(entry.getKey()).append('=').append(entry.getValue());
			Integer quantity = equipmentQuantities.get(entry.getKey());
			if (quantity != null && quantity != 1)
			{
				sb.append('x').append(quantity);
			}
			sb.append(';');
		}
		sb.append("|i:");
		for (ItemEntry item : inventory)
		{
			sb.append(item.itemId).append('x').append(item.quantity).append(',');
		}
		return sb.toString();
	}

	private boolean containersAvailable()
	{
		return client.getItemContainer(InventoryID.EQUIPMENT) != null
			&& client.getItemContainer(InventoryID.INVENTORY) != null;
	}

	/** Client-thread re-observation only; reads no prices or bank contents. */
	String confirmLoadout()
	{
		if (!config.enabled() || !config.trackEquipment() || !containersAvailable())
		{
			return null;
		}
		Map<String, Integer> equipment = new LinkedHashMap<>();
		Map<String, Integer> quantities = new LinkedHashMap<>();
		readEquipment(equipment, quantities);
		return quantityDigest(equipment, quantities, readInventory());
	}

	static String quantityDigest(Map<String, Integer> worn, Map<String, Integer> quantities, List<ItemEntry> carried)
	{
		Map<Integer, Long> equipment = new TreeMap<>();
		worn.forEach((slot, id) -> equipment.merge(id, quantities.getOrDefault(slot, 1).longValue(), Long::sum));
		Map<Integer, Long> inventory = new TreeMap<>();
		for (ItemEntry item : carried)
		{
			inventory.merge(item.itemId, (long) item.quantity, Long::sum);
		}
		String canonical = section("equipment", equipment) + section("inventory", inventory);
		return Hashing.sha256().hashString(canonical, StandardCharsets.US_ASCII).toString();
	}

	private static String section(String name, Map<Integer, Long> items)
	{
		StringJoiner out = new StringJoiner(";", name + ":", "|");
		out.setEmptyValue(name + ":|");
		items.forEach((id, quantity) -> out.add(id + "=" + quantity));
		return out.toString();
	}

	private Map<String, Long> priceEquipment(Map<String, Integer> equipment, Map<String, Integer> quantities)
	{
		Map<String, Long> values = new LinkedHashMap<>();
		for (Map.Entry<String, Integer> entry : equipment.entrySet())
		{
			int quantity = quantities.getOrDefault(entry.getKey(), 1);
			values.put(entry.getKey(), unitValue.applyAsLong(entry.getValue()) * quantity);
		}
		return values;
	}

	private List<ItemEntry> priceInventory(List<ItemEntry> inventory)
	{
		List<ItemEntry> priced = new ArrayList<>(inventory.size());
		for (ItemEntry item : inventory)
		{
			priced.add(new ItemEntry(item.itemId, item.quantity,
				unitValue.applyAsLong(item.itemId) * item.quantity));
		}
		return priced;
	}

	private void readEquipment(Map<String, Integer> equipment, Map<String, Integer> quantities)
	{
		ItemContainer container = client.getItemContainer(InventoryID.EQUIPMENT);
		if (container == null)
		{
			return;
		}
		Item[] items = container.getItems();
		for (EquipmentInventorySlot slot : EquipmentInventorySlot.values())
		{
			int idx = slot.getSlotIdx();
			if (idx < 0 || idx >= items.length)
			{
				continue;
			}
			Item item = items[idx];
			if (item != null && item.getId() > 0)
			{
				String name = slot.name().toLowerCase(Locale.ROOT);
				equipment.put(name, item.getId());
				quantities.put(name, Math.max(1, item.getQuantity()));
			}
		}
	}

	private List<ItemEntry> readInventory()
	{
		List<ItemEntry> inventory = new ArrayList<>();
		ItemContainer container = client.getItemContainer(InventoryID.INVENTORY);
		if (container == null)
		{
			return inventory;
		}
		for (Item item : container.getItems())
		{
			if (item != null && item.getId() > 0 && item.getQuantity() > 0)
			{
				inventory.add(new ItemEntry(item.getId(), item.getQuantity()));
			}
		}
		return inventory;
	}
}
