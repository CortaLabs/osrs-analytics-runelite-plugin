/*
 * Copyright (c) 2025, Corta Labs
 * BSD 2-Clause License. See LICENSE.
 */
package com.cortalabs.osrs.analytics.collector;

import com.cortalabs.osrs.analytics.AnalyticsConfig;
import com.cortalabs.osrs.analytics.dto.StorageReport;
import com.cortalabs.osrs.analytics.transport.AnalyticsClient;
import com.cortalabs.osrs.analytics.transport.EventCategory;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.inject.Inject;
import javax.inject.Singleton;
import net.runelite.api.Client;
import net.runelite.api.EnumComposition;
import net.runelite.api.EnumID;
import net.runelite.api.GameState;
import net.runelite.api.Item;
import net.runelite.api.ItemContainer;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.ItemContainerChanged;
import net.runelite.api.events.VarbitChanged;
import net.runelite.api.gameval.InventoryID;
import net.runelite.api.gameval.VarbitID;
import net.runelite.client.eventbus.Subscribe;

/**
 * Storage the game itself tells the client about, observed natively (1.14.0).
 *
 * <p>Item containers (looting bag, seed vault, group storage, kits, quiver, sailing cargo,
 * gravestone, Death's office) arrive through {@code ItemContainerChanged} only when the game
 * sends them — opening the seed vault, checking the looting bag — so each observation is
 * stamped with the moment it was witnessed. The rune pouch lives in varbits
 * ({@code RUNE_POUCH_TYPE_n} / {@code RUNE_POUCH_QUANTITY_n}, rune ids via
 * {@code EnumID.RUNEPOUCH_RUNE}). Technique cross-checked against Character Snapshot
 * (BSD-2, {@code SnapshotCollector#STORAGE_KEYS, #readRunePouch}); constants are RuneLite's
 * public gameval ids, no code copied.
 *
 * <p>Reports are {@code partial}: they speak only for the containers listed, so silence about
 * any other container never implies it is empty. A container the game showed as empty IS a
 * witnessed empty and is sent with no items. Names match Dude, Where's My Stuff's so the server
 * counts a container reported by both sources once. Changes are coalesced (at most one report
 * per {@link #COALESCE_TICKS}) and only changed contents are sent.
 */
@Singleton
public class NativeStorageCollector
{
	static final int COALESCE_TICKS = 5;

	/** container id -> {category, name, ownership}. Names align with DWMS for cross-source dedup. */
	static final Map<Integer, String[]> CONTAINERS = new LinkedHashMap<>();

	static
	{
		CONTAINERS.put(InventoryID.LOOTING_BAG, new String[]{"carryable", "Looting Bag", "personal"});
		CONTAINERS.put(InventoryID.SEED_BOX, new String[]{"carryable", "Seed Box", "personal"});
		CONTAINERS.put(InventoryID.TACKLE_BOX, new String[]{"carryable", "Tackle Box", "personal"});
		CONTAINERS.put(InventoryID.HUNTSMANS_KIT, new String[]{"carryable", "Huntsman's Kit", "personal"});
		CONTAINERS.put(InventoryID.FORESTRY_KIT, new String[]{"carryable", "Forestry Kit", "personal"});
		CONTAINERS.put(InventoryID.DIZANAS_QUIVER_AMMO, new String[]{"carryable", "Dizana's Quiver", "personal"});
		CONTAINERS.put(InventoryID.BARBARIAN_KNAPSACK, new String[]{"carryable", "Barbarian Knapsack", "personal"});
		CONTAINERS.put(InventoryID.SEED_VAULT, new String[]{"world", "Seed Vault", "personal"});
		CONTAINERS.put(InventoryID.INV_GROUP_TEMP, new String[]{"world", "Group Storage", "group_shared"});
		CONTAINERS.put(InventoryID.GRAVESTONE, new String[]{"death", "Grave", "personal"});
		CONTAINERS.put(InventoryID.DEATH_PERMANENT, new String[]{"death", "Death's Office", "personal"});
		CONTAINERS.put(InventoryID.SAILING_BOAT_1_CARGOHOLD, new String[]{"sailing", "Boat 1", "personal"});
		CONTAINERS.put(InventoryID.SAILING_BOAT_2_CARGOHOLD, new String[]{"sailing", "Boat 2", "personal"});
		CONTAINERS.put(InventoryID.SAILING_BOAT_3_CARGOHOLD, new String[]{"sailing", "Boat 3", "personal"});
		CONTAINERS.put(InventoryID.SAILING_BOAT_4_CARGOHOLD, new String[]{"sailing", "Boat 4", "personal"});
		CONTAINERS.put(InventoryID.SAILING_BOAT_5_CARGOHOLD, new String[]{"sailing", "Boat 5", "personal"});
	}

	static final int[] RUNE_POUCH_TYPE = {
		VarbitID.RUNE_POUCH_TYPE_1, VarbitID.RUNE_POUCH_TYPE_2, VarbitID.RUNE_POUCH_TYPE_3,
		VarbitID.RUNE_POUCH_TYPE_4, VarbitID.RUNE_POUCH_TYPE_5, VarbitID.RUNE_POUCH_TYPE_6};
	static final int[] RUNE_POUCH_QUANTITY = {
		VarbitID.RUNE_POUCH_QUANTITY_1, VarbitID.RUNE_POUCH_QUANTITY_2, VarbitID.RUNE_POUCH_QUANTITY_3,
		VarbitID.RUNE_POUCH_QUANTITY_4, VarbitID.RUNE_POUCH_QUANTITY_5, VarbitID.RUNE_POUCH_QUANTITY_6};

	private final Client client;
	private final AnalyticsClient analytics;
	private final AnalyticsConfig config;
	private final Pending pending = new Pending();
	private boolean runePouchDirty = true;
	private int ticksSinceSend = COALESCE_TICKS;

	@Inject
	public NativeStorageCollector(Client client, AnalyticsClient analytics, AnalyticsConfig config)
	{
		this.client = client;
		this.analytics = analytics;
		this.config = config;
	}

	@Subscribe
	public void onGameStateChanged(GameStateChanged event)
	{
		if (event.getGameState() == GameState.LOGGED_IN)
		{
			runePouchDirty = true;
		}
	}

	@Subscribe
	public void onItemContainerChanged(ItemContainerChanged event)
	{
		String[] meta = CONTAINERS.get(event.getContainerId());
		if (meta == null || !enabled())
		{
			return;
		}
		pending.stage(client.getAccountHash(), container(meta, event.getItemContainer(), Instant.now()));
	}

	@Subscribe
	public void onVarbitChanged(VarbitChanged event)
	{
		int id = event.getVarbitId();
		for (int i = 0; i < RUNE_POUCH_TYPE.length; i++)
		{
			if (id == RUNE_POUCH_TYPE[i] || id == RUNE_POUCH_QUANTITY[i])
			{
				runePouchDirty = true;
				return;
			}
		}
	}

	@Subscribe
	public void onGameTick(GameTick tick)
	{
		if (!enabled())
		{
			return;
		}
		if (runePouchDirty)
		{
			runePouchDirty = false;
			StorageReport.Container pouch = runePouch(Instant.now());
			if (pouch != null)
			{
				pending.stage(client.getAccountHash(), pouch);
			}
		}
		if (++ticksSinceSend < COALESCE_TICKS || !pending.hasChanges())
		{
			return;
		}
		String rsn = Payloads.rsn(client);
		if (rsn == null)
		{
			return;
		}
		ticksSinceSend = 0;
		StorageReport report = new StorageReport();
		Payloads.base(report, client, rsn);
		report.source = "native";
		report.reportScope = "partial";
		report.containers = pending.drain();
		analytics.enqueue(EventCategory.STORAGE_REPORT, report);
	}

	private boolean enabled()
	{
		return config.enabled() && config.trackStorage() && client.getGameState() == GameState.LOGGED_IN;
	}

	/** Rune pouch from varbits; an empty pouch is sent only after runes were seen (a witnessed emptying). */
	private StorageReport.Container runePouch(Instant now)
	{
		EnumComposition runes = client.getEnum(EnumID.RUNEPOUCH_RUNE);
		Map<Integer, Long> items = new LinkedHashMap<>();
		for (int i = 0; i < RUNE_POUCH_TYPE.length; i++)
		{
			int type = client.getVarbitValue(RUNE_POUCH_TYPE[i]);
			int qty = client.getVarbitValue(RUNE_POUCH_QUANTITY[i]);
			int itemId = type > 0 && runes != null ? runes.getIntValue(type) : -1;
			if (itemId > 0 && qty > 0)
			{
				items.merge(itemId, (long) qty, Long::sum);
			}
		}
		if (items.isEmpty() && !pending.sentNonEmpty(client.getAccountHash(), "carryable/Rune Pouch"))
		{
			return null;  // never held runes this session: say nothing rather than invent an empty
		}
		return build("carryable", "Rune Pouch", "personal", items, now);
	}

	static StorageReport.Container container(String[] meta, ItemContainer itemContainer, Instant now)
	{
		Map<Integer, Long> items = new LinkedHashMap<>();
		if (itemContainer != null)
		{
			for (Item item : itemContainer.getItems())
			{
				if (item.getId() > 0 && item.getQuantity() > 0)
				{
					items.merge(item.getId(), (long) item.getQuantity(), Long::sum);
				}
			}
		}
		return build(meta[0], meta[1], meta[2], items, now);
	}

	static StorageReport.Container build(String category, String name, String ownership,
		Map<Integer, Long> items, Instant now)
	{
		StorageReport.Container c = new StorageReport.Container();
		c.category = category;
		c.key = name;
		c.name = name;
		c.ownershipScope = ownership;
		c.lastUpdated = now.toString();
		c.items = new ArrayList<>();
		for (Map.Entry<Integer, Long> e : items.entrySet())
		{
			if (c.items.size() >= 2000)
			{
				break;
			}
			StorageReport.Item item = new StorageReport.Item();
			item.itemId = e.getKey();
			item.quantity = e.getValue();
			c.items.add(item);
		}
		return c;
	}

	/** Per-account staging: keeps only containers whose contents changed since last sent. */
	static final class Pending
	{
		private long account = AccountKeyedDeltaGuard.NO_ACCOUNT;
		private final Map<String, String> lastSent = new HashMap<>();
		private final Map<String, StorageReport.Container> staged = new LinkedHashMap<>();

		void stage(long accountHash, StorageReport.Container c)
		{
			if (accountHash != account)
			{
				account = accountHash;
				lastSent.clear();
				staged.clear();
			}
			String id = c.category + "/" + c.key;
			if (fingerprint(c).equals(lastSent.get(id)))
			{
				staged.remove(id);
				return;
			}
			staged.put(id, c);
		}

		boolean sentNonEmpty(long accountHash, String id)
		{
			String last = accountHash == account ? lastSent.get(id) : null;
			return last != null && !last.isEmpty();
		}

		boolean hasChanges()
		{
			return !staged.isEmpty();
		}

		List<StorageReport.Container> drain()
		{
			if (staged.isEmpty())
			{
				return Collections.emptyList();
			}
			List<StorageReport.Container> out = new ArrayList<>(staged.values());
			for (StorageReport.Container c : out)
			{
				lastSent.put(c.category + "/" + c.key, fingerprint(c));
			}
			staged.clear();
			return out;
		}

		private static String fingerprint(StorageReport.Container c)
		{
			StringBuilder b = new StringBuilder();
			for (StorageReport.Item i : c.items)
			{
				b.append(i.itemId).append('x').append(i.quantity).append(',');
			}
			return b.toString();
		}
	}
}
