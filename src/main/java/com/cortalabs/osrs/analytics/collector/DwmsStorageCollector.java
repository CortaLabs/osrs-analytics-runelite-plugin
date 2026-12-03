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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.inject.Inject;
import javax.inject.Singleton;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.GameTick;
import net.runelite.client.eventbus.EventBus;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.PluginMessage;

/**
 * Optional bridge to Dude, Where's My Stuff (DWMS) — its supported PluginMessage API (1.14.0).
 *
 * <p>DWMS (BSD-2-Clause, Thource) answers {@code dudewheresmystuff:storages-request} with
 * {@code storages-response} v1: every enabled NON-EMPTY storage it tracks, each with its own
 * {@code lastUpdated} (epoch ms, -1 unknown) and canonical item ids. Source:
 * {@code DudeWheresMyStuffPlugin#onPluginMessage}, {@code StorageManagerManager#getPluginMessageStorages}
 * (upstream 970f12e, Plugin Hub release 2f636ab). No DWMS code is copied; this is the
 * documented inter-plugin message contract only.
 *
 * <p>Degrades to nothing: without DWMS nobody answers and no report is sent. Bank, worn and
 * inventory belong to the native lanes and are skipped here. A report is enqueued only
 * when contents change (or source times advance after {@link Dedup#REFRESH_MILLIS}), so
 * periodic polling does not flood the server. An empty response is never sent: it cannot
 * be told apart from DWMS not having loaded the profile yet.
 */
@Singleton
public class DwmsStorageCollector
{
	static final String NAMESPACE = "dudewheresmystuff";
	static final String REQUEST = "storages-request";
	static final String RESPONSE = "storages-response";
	static final String SOURCE_NAME = "osrs-analytics";
	static final int PROTOCOL_VERSION = 1;
	/** First request this many ticks after login (DWMS loads the profile on login). */
	static final int LOGIN_DELAY_TICKS = 10;
	/** Then poll every minute; DWMS answers from memory, cheaply. */
	static final int POLL_TICKS = 100;

	private final Client client;
	private final AnalyticsClient analytics;
	private final AnalyticsConfig config;
	private final EventBus eventBus;
	private final Dedup dedup = new Dedup();
	private int ticksUntilRequest = LOGIN_DELAY_TICKS;

	@Inject
	public DwmsStorageCollector(Client client, AnalyticsClient analytics, AnalyticsConfig config, EventBus eventBus)
	{
		this.client = client;
		this.analytics = analytics;
		this.config = config;
		this.eventBus = eventBus;
	}

	@Subscribe
	public void onGameStateChanged(GameStateChanged event)
	{
		if (event.getGameState() == GameState.LOGGED_IN)
		{
			ticksUntilRequest = LOGIN_DELAY_TICKS;
		}
	}

	@Subscribe
	public void onGameTick(GameTick tick)
	{
		if (!enabled() || --ticksUntilRequest > 0)
		{
			return;
		}
		ticksUntilRequest = POLL_TICKS;
		Map<String, Object> data = new HashMap<>();
		data.put("source", SOURCE_NAME);
		eventBus.post(new PluginMessage(NAMESPACE, REQUEST, data));
	}

	@Subscribe
	public void onPluginMessage(PluginMessage message)
	{
		if (!NAMESPACE.equals(message.getNamespace()) || !RESPONSE.equals(message.getName()) || !enabled())
		{
			return;
		}
		List<StorageReport.Container> containers = parse(message.getData(), Instant.now());
		if (containers == null || containers.isEmpty())
		{
			return;
		}
		String rsn = Payloads.rsn(client);
		if (rsn == null || !dedup.offer(client.getAccountHash(), containers, System.currentTimeMillis()))
		{
			return;
		}
		StorageReport report = new StorageReport();
		Payloads.base(report, client, rsn);
		report.source = "dwms";
		report.sourceProtocolVersion = PROTOCOL_VERSION;
		report.reportScope = "complete_nonempty";
		report.containers = containers;
		analytics.enqueue(EventCategory.STORAGE_REPORT, report);
	}

	private boolean enabled()
	{
		return config.enabled() && config.trackStorage() && client.getGameState() == GameState.LOGGED_IN;
	}

	// ------------------------------------------------------------------ pure parsing

	/** Native lanes own these (category, lower-cased name) pairs; the bridge never repeats them. */
	static final Set<String> NATIVE_OWNED = Set.of(
		"world/bank", "coins/bank", "coins/inventory", "carryable/inventory", "carryable/equipment");

	/** GIM shared storage: never personal property. */
	static final Set<String> GROUP_SHARED = Set.of("world/group storage");

	/**
	 * Parse a storages-response addressed to us. Returns null when the message is not a
	 * v1 response for {@link #SOURCE_NAME}; otherwise the containers (possibly empty).
	 */
	static List<StorageReport.Container> parse(Map<String, Object> data, Instant now)
	{
		if (data == null || !SOURCE_NAME.equals(data.get("target")))
		{
			return null;
		}
		Object version = data.get("version");
		if (!(version instanceof Number) || ((Number) version).intValue() != PROTOCOL_VERSION)
		{
			return null;
		}
		Object storages = data.get("storages");
		if (!(storages instanceof List))
		{
			return null;
		}
		List<StorageReport.Container> out = new ArrayList<>();
		Map<String, Integer> seenNames = new HashMap<>();
		for (Object raw : (List<?>) storages)
		{
			if (!(raw instanceof Map) || out.size() >= 1000)
			{
				continue;
			}
			Map<?, ?> storage = (Map<?, ?>) raw;
			String category = asString(storage.get("category"));
			String name = asString(storage.get("name"));
			if (category == null || name == null || name.trim().isEmpty()
				|| !category.matches("[A-Za-z][A-Za-z0-9_]{0,31}"))
			{
				continue;
			}
			name = truncate(name.trim(), 110);
			if (NATIVE_OWNED.contains(category + "/" + name.toLowerCase(Locale.ROOT)))
			{
				continue;
			}
			List<StorageReport.Item> items = items(storage.get("items"));
			if (items.isEmpty())
			{
				continue;
			}
			int n = seenNames.merge(category + "/" + name, 1, Integer::sum);
			StorageReport.Container c = new StorageReport.Container();
			c.category = category;
			c.name = name;
			c.key = n == 1 ? name : name + " #" + n;
			c.lastUpdated = lastUpdated(storage.get("lastUpdated"), now);
			c.ownershipScope = GROUP_SHARED.contains(category + "/" + name.toLowerCase(Locale.ROOT))
				? "group_shared" : "personal";
			c.items = items;
			out.add(c);
		}
		return out;
	}

	private static List<StorageReport.Item> items(Object raw)
	{
		if (!(raw instanceof List))
		{
			return Collections.emptyList();
		}
		Map<Integer, Long> merged = new java.util.LinkedHashMap<>();
		for (Object o : (List<?>) raw)
		{
			if (!(o instanceof Map))
			{
				continue;
			}
			Object id = ((Map<?, ?>) o).get("id");
			Object qty = ((Map<?, ?>) o).get("quantity");
			if (id instanceof Number && qty instanceof Number && ((Number) id).intValue() >= 0
				&& ((Number) qty).longValue() > 0)
			{
				merged.merge(((Number) id).intValue(), ((Number) qty).longValue(), Long::sum);
			}
		}
		List<StorageReport.Item> items = new ArrayList<>();
		for (Map.Entry<Integer, Long> e : merged.entrySet())
		{
			if (items.size() >= 2000)
			{
				break;
			}
			StorageReport.Item item = new StorageReport.Item();
			item.itemId = e.getKey();
			item.quantity = e.getValue();
			items.add(item);
		}
		return items;
	}

	/** DWMS epoch ms; -1 / non-positive / future-beyond-skew means "unknown" (null). */
	static String lastUpdated(Object raw, Instant now)
	{
		if (!(raw instanceof Number))
		{
			return null;
		}
		long ms = ((Number) raw).longValue();
		if (ms <= 0 || ms > now.toEpochMilli() + 120_000L)
		{
			return null;
		}
		return Instant.ofEpochMilli(ms).toString();
	}

	private static String asString(Object o)
	{
		return o instanceof String ? (String) o : null;
	}

	private static String truncate(String s, int max)
	{
		return s.length() <= max ? s : s.substring(0, max);
	}

	/** Per-account change detector over container contents; pure for tests. */
	static final class Dedup
	{
		static final long REFRESH_MILLIS = 30 * 60 * 1000L;
		private long account = AccountKeyedDeltaGuard.NO_ACCOUNT;
		private String lastContents;
		private String lastTimes;
		private long lastSentAt;

		boolean offer(long accountHash, List<StorageReport.Container> containers, long nowMillis)
		{
			if (accountHash != account)
			{
				account = accountHash;
				lastContents = null;
				lastTimes = null;
			}
			StringBuilder contents = new StringBuilder();
			StringBuilder times = new StringBuilder();
			for (StorageReport.Container c : containers)
			{
				contents.append(c.category).append('/').append(c.key).append(':');
				for (StorageReport.Item i : c.items)
				{
					contents.append(i.itemId).append('x').append(i.quantity).append(',');
				}
				contents.append(';');
				times.append(c.lastUpdated).append(';');
			}
			String newContents = contents.toString();
			String newTimes = times.toString();
			boolean changed = !newContents.equals(lastContents);
			boolean refresh = !changed && !Objects.equals(newTimes, lastTimes)
				&& nowMillis - lastSentAt >= REFRESH_MILLIS;
			if (!changed && !refresh)
			{
				return false;
			}
			lastContents = newContents;
			lastTimes = newTimes;
			lastSentAt = nowMillis;
			return true;
		}
	}
}
