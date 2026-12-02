/*
 * Copyright (c) 2025, Corta Labs
 * BSD 2-Clause License. See LICENSE.
 */
package com.cortalabs.osrs.analytics.collector;

import com.cortalabs.osrs.analytics.AnalyticsConfig;
import com.cortalabs.osrs.analytics.dto.EquipmentState;
import com.cortalabs.osrs.analytics.dto.ItemEntry;
import com.cortalabs.osrs.analytics.dto.PluginPayload;
import com.cortalabs.osrs.analytics.transport.AnalyticsClient;
import com.cortalabs.osrs.analytics.transport.EventCategory;
import com.google.gson.Gson;
import java.lang.reflect.Proxy;
import java.util.function.Supplier;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.InventoryID;
import net.runelite.api.Item;
import net.runelite.api.ItemContainer;
import net.runelite.api.Player;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.ItemContainerChanged;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

/**
 * Guards {@link EquipmentCollector#signature} — the fingerprint the equipment
 * change-guard compares. An unchanged loadout must produce the identical string
 * (so a net-zero change burst is suppressed), and any real difference in worn
 * gear or inventory must change it (so a real change is never dropped).
 */
public class EquipmentCollectorTest
{
	@Test
	public void changesPublishPromptlyAndHopForcesNewObservationEvenWhenUnchanged()
	{
		Player player = (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
			(p, m, a) -> m.getName().equals("getName") ? "Test player" : null);
		Item[][] items = {new Item[]{new Item(590, 1)}, new Item[0]};
		ItemContainer[] containers = {
			container(() -> items[0]), container(() -> items[1])
		};
		int[] world = {330};
		Client client = (Client) Proxy.newProxyInstance(Client.class.getClassLoader(), new Class<?>[]{Client.class},
			(p, m, a) ->
			{
				switch (m.getName())
				{
					case "getGameState": return GameState.LOGGED_IN;
					case "getLocalPlayer": return player;
					case "getWorld": return world[0];
					case "getAccountHash": return 123L;
					case "getItemContainer": return containers[a[0] == InventoryID.INVENTORY ? 0 : 1];
					default: return null;
				}
			});
		AnalyticsConfig config = new AnalyticsConfig()
		{
			@Override public boolean enabled() { return true; }
			@Override public boolean trackEquipment() { return true; }
		};
		List<EquipmentState> sent = new ArrayList<>();
		AnalyticsClient analytics = new AnalyticsClient(null, null, new Gson())
		{
			@Override public void enqueue(EventCategory category, PluginPayload payload)
			{
				assertEquals(EventCategory.EQUIPMENT, category);
				sent.add((EquipmentState) payload);
			}
		};
		long[] clock = {10000};
		EquipmentCollector collector = new EquipmentCollector(client, analytics, config, id -> 1, () -> clock[0]);
		collector.onGameTick(new GameTick());
		assertEquals(1, sent.size());
		String initial = collector.confirmLoadout();
		clock[0] += 3001;
		collector.onItemContainerChanged(new ItemContainerChanged(InventoryID.INVENTORY.getId(), containers[0]));
		collector.onGameTick(new GameTick());
		assertEquals(1, sent.size());
		assertEquals(initial, collector.confirmLoadout());

		items[0] = new Item[]{new Item(590, 2)};
		collector.onItemContainerChanged(new ItemContainerChanged(InventoryID.INVENTORY.getId(), containers[0]));
		clock[0] += 2999;
		collector.onGameTick(new GameTick());
		assertEquals(1, sent.size());
		clock[0]++;
		collector.onGameTick(new GameTick());
		assertEquals(2, sent.size());
		assertEquals(2, sent.get(1).inventory.get(0).quantity);
		assertNotEquals(initial, collector.confirmLoadout());

		GameStateChanged hop = new GameStateChanged();
		hop.setGameState(GameState.HOPPING);
		collector.onGameStateChanged(hop);
		world[0] = 331;
		clock[0] += 3000;
		// Uninitialized caches are not a witnessed empty loadout.
		ItemContainer equipment = containers[1];
		containers[1] = null;
		collector.onGameTick(new GameTick());
		assertEquals(2, sent.size());
		containers[1] = equipment;
		collector.onGameTick(new GameTick());
		assertEquals(3, sent.size());
		assertEquals(Integer.valueOf(331), sent.get(2).world);
	}

	private static ItemContainer container(Supplier<Item[]> items)
	{
		return (ItemContainer) Proxy.newProxyInstance(ItemContainer.class.getClassLoader(),
			new Class<?>[]{ItemContainer.class}, (p, m, a) -> m.getName().equals("getItems") ? items.get() : null);
	}

	@Test
	public void quantityDigestUsesSameWireCanonicalizationAsBackend()
	{
		assertEquals("a9771ff660599e21887d9c9d365130a0934b3ba2df53ef47b889f4450a5d5009",
			EquipmentCollector.quantityDigest(equip("weapon", 1319), Map.of(),
				inv(590, 1, 995, 2, 995, 3)));
	}

	private static Map<String, Integer> equip(Object... slotIdPairs)
	{
		Map<String, Integer> m = new LinkedHashMap<>();
		for (int i = 0; i < slotIdPairs.length; i += 2)
		{
			m.put((String) slotIdPairs[i], (Integer) slotIdPairs[i + 1]);
		}
		return m;
	}

	private static List<ItemEntry> inv(int... idQtyPairs)
	{
		List<ItemEntry> items = new ArrayList<>();
		for (int i = 0; i < idQtyPairs.length; i += 2)
		{
			items.add(new ItemEntry(idQtyPairs[i], idQtyPairs[i + 1]));
		}
		return items;
	}

	@Test
	public void identicalLoadoutYieldsIdenticalSignature()
	{
		String a = EquipmentCollector.signature(equip("weapon", 1319, "shield", 1171), inv(995, 100, 385, 5));
		String b = EquipmentCollector.signature(equip("weapon", 1319, "shield", 1171), inv(995, 100, 385, 5));
		assertEquals("an unchanged loadout must fingerprint identically", a, b);
	}

	@Test
	public void changedInventoryQuantityChangesSignature()
	{
		String a = EquipmentCollector.signature(equip("weapon", 1319), inv(995, 100));
		String b = EquipmentCollector.signature(equip("weapon", 1319), inv(995, 101));
		assertNotEquals("a quantity change must change the fingerprint", a, b);
	}

	@Test
	public void changedEquipmentChangesSignature()
	{
		String a = EquipmentCollector.signature(equip("weapon", 1319), inv(995, 100));
		String b = EquipmentCollector.signature(equip("weapon", 1333), inv(995, 100));
		assertNotEquals("a worn-item change must change the fingerprint", a, b);
	}

	@Test
	public void addedInventoryItemChangesSignature()
	{
		String a = EquipmentCollector.signature(equip("weapon", 1319), inv(995, 100));
		String b = EquipmentCollector.signature(equip("weapon", 1319), inv(995, 100, 385, 1));
		assertNotEquals("gaining an item must change the fingerprint", a, b);
	}

	@Test
	public void emptyLoadoutIsStableAndDistinct()
	{
		String empty1 = EquipmentCollector.signature(new LinkedHashMap<>(), new ArrayList<>());
		String empty2 = EquipmentCollector.signature(new LinkedHashMap<>(), new ArrayList<>());
		String nonEmpty = EquipmentCollector.signature(equip("weapon", 1319), new ArrayList<>());
		assertEquals("two empty loadouts fingerprint identically", empty1, empty2);
		assertNotEquals("empty and non-empty must differ", empty1, nonEmpty);
	}

	@Test
	public void distinctItemsSameTotalCountStillDiffer()
	{
		// Two different inventories that happen to share item count must not collide.
		String a = EquipmentCollector.signature(new LinkedHashMap<>(), inv(995, 1, 385, 1));
		String b = EquipmentCollector.signature(new LinkedHashMap<>(), inv(4151, 1, 560, 1));
		assertNotEquals(a, b);
		// And order-stable construction (Arrays.asList sanity) keeps this deterministic.
		assertEquals(a, EquipmentCollector.signature(new LinkedHashMap<>(),
			new ArrayList<>(Arrays.asList(new ItemEntry(995, 1), new ItemEntry(385, 1)))));
	}

	@Test
	public void firedAmmoChangesSignatureButSingleItemQuantityIsNeutral()
	{
		Map<String, Integer> worn = equip("ammo", 892, "weapon", 861);
		Map<String, Integer> full = new LinkedHashMap<>();
		full.put("ammo", 500);
		full.put("weapon", 1);
		Map<String, Integer> fired = new LinkedHashMap<>(full);
		fired.put("ammo", 499);
		assertNotEquals(
			EquipmentCollector.signature(worn, full, inv(995, 1)),
			EquipmentCollector.signature(worn, fired, inv(995, 1)));
		// a quantity of 1 is the pre-1.9 implicit value: same fingerprint as before
		Map<String, Integer> ones = new LinkedHashMap<>();
		ones.put("weapon", 1);
		assertEquals(
			EquipmentCollector.signature(equip("weapon", 861), inv(995, 1)),
			EquipmentCollector.signature(equip("weapon", 861), ones, inv(995, 1)));
	}

	@Test
	public void pricesNeverEnterTheChangeSignature()
	{
		// 1.11.0: values ride on the payload; a price tick on an unchanged loadout
		// must not look like a new state.
		java.util.Map<String, Integer> equipment = new java.util.LinkedHashMap<>();
		equipment.put("weapon", 4151);
		java.util.List<com.cortalabs.osrs.analytics.dto.ItemEntry> unpriced =
			java.util.Arrays.asList(new com.cortalabs.osrs.analytics.dto.ItemEntry(995, 10));
		java.util.List<com.cortalabs.osrs.analytics.dto.ItemEntry> priced =
			java.util.Arrays.asList(new com.cortalabs.osrs.analytics.dto.ItemEntry(995, 10, 10L));
		org.junit.Assert.assertEquals(
			EquipmentCollector.signature(equipment, unpriced),
			EquipmentCollector.signature(equipment, priced));
	}
}
