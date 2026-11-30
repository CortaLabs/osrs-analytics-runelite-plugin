/*
 * Copyright (c) 2025, Corta Labs
 * BSD 2-Clause License. See LICENSE.
 */
package com.cortalabs.osrs.analytics.collector;

import com.cortalabs.osrs.analytics.AnalyticsConfig;
import com.cortalabs.osrs.analytics.dto.FarmingObservation;
import com.cortalabs.osrs.analytics.transport.AnalyticsClient;
import com.cortalabs.osrs.analytics.transport.EventCategory;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import javax.inject.Inject;
import javax.inject.Singleton;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.VarbitChanged;
import net.runelite.client.eventbus.Subscribe;

/**
 * Every farming patch, witnessed raw (Hill 5): when the player is in a map region that
 * loads a farm, snapshot all FARMING_TRANSMIT varbits plus the real tile and send them
 * undecoded. Catherby decodes server-side against its versioned catalog (107 patches,
 * all 23 patch types incl. trees, fruit trees, seaweed, coral, hespori, birdhouse-free
 * farming) — so a later catalog fix re-decodes history.
 *
 * <p><b>When.</b> The game rewrites the transmit varbits a tick or two after a farm loads
 * and whenever a patch changes. A snapshot is taken {@value #SETTLE_TICKS} ticks after
 * either a transmit {@code VarbitChanged} or entering a new 16-tile area of a farm region,
 * and sent only if (area, values) differs from the last one sent for this account
 * ({@link AccountKeyedDeltaGuard}: an account switch forgets everything).
 *
 * <p><b>Where.</b> {@link #FARM_MAP_REGIONS} is the {@code region_index} key set of the
 * Catherby farming catalog (RuneLite FarmingWorld registers each farm under its own region
 * and the neighbours it is visible from). Outside them nothing is read or sent.
 */
@Singleton
public class FarmingObservationCollector
{
	static final int SETTLE_TICKS = 2;

	/** FARMING_TRANSMIT_A..F, FARMING_TRANSMIT_G..L style slots used by every catalog patch. */
	static final int[] TRANSMIT_VARBITS = {
		4771, 4772, 4773, 4774, 4775, 4953, 4954, 4955, 4956, 4957, 4958, 4959, 4960, 4961, 4962,
		4963, 4964, 7904, 7905, 7906, 7907, 7908, 7909, 7910, 7911, 7912,
	};

	/** Farming Guild contract varbits (catalog {@code contracts}: COMPLETE, LEVEL, TYPE). */
	static final int[] CONTRACT_VARBITS = {7961, 7962, 7963};

	/** Everything snapshotted: transmit slots then contract varbits (29, server max 32). */
	static final int[] SNAPSHOT_VARBITS;

	/** Bird house space varps (catalog {@code birdhouses.spaces}: Meadow N/S, Valley N/S). */
	static final int[] BIRDHOUSE_VARPS = {1626, 1627, 1628, 1629};

	/**
	 * Catalog {@code birdhouses.regions}: RuneLite reads the bird house varps only here on
	 * plane 0, where the game keeps them current.
	 */
	static final Set<Integer> FOSSIL_ISLAND_REGIONS = Collections.unmodifiableSet(new HashSet<>(
		java.util.Arrays.asList(14650, 14651, 14652, 14906, 14907, 15162, 15163)));

	/** Catalog {@code region_index} keys (data/farming_catalog, RuneLite 1.13.8). */
	static final Set<Integer> FARM_MAP_REGIONS;

	private static final Set<Integer> TRANSMIT_SET;

	static
	{
		int[] regions = {
			4665, 4666, 4667, 4921, 4922, 4923, 5021, 5165, 5166, 5167, 5177, 5178, 5179, 5421, 5422,
			5423, 5424, 5427, 5428, 5677, 5678, 5684, 6191, 6192, 6193, 6446, 6447, 6448, 6449, 6702,
			6711, 6967, 7223, 9265, 9525, 9526, 9770, 9777, 9781, 9782, 10033, 10288, 10290, 10300,
			10546, 10548, 10550, 10551, 11056, 11057, 11058, 11060, 11061, 11062, 11103, 11316, 11317,
			11318, 11321, 11325, 11570, 11573, 11826, 11828, 11829, 12082, 12083, 12084, 12126, 12127,
			12325, 12326, 12327, 12340, 12580, 12581, 12582, 12583, 12594, 12596, 12737, 12738, 12836,
			12837, 12838, 12839, 12850, 12851, 12853, 12854, 12894, 12895, 12993, 12994, 13092, 13093,
			13105, 13106, 13150, 13151, 13194, 13250, 13362, 13622, 13878, 14390, 14391, 14650, 14651,
			14652, 14906, 14907, 14908, 15008, 15148, 15162, 15163, 15164,
		};
		Set<Integer> r = new HashSet<>();
		for (int id : regions)
		{
			r.add(id);
		}
		FARM_MAP_REGIONS = Collections.unmodifiableSet(r);
		SNAPSHOT_VARBITS = new int[TRANSMIT_VARBITS.length + CONTRACT_VARBITS.length];
		System.arraycopy(TRANSMIT_VARBITS, 0, SNAPSHOT_VARBITS, 0, TRANSMIT_VARBITS.length);
		System.arraycopy(CONTRACT_VARBITS, 0, SNAPSHOT_VARBITS, TRANSMIT_VARBITS.length, CONTRACT_VARBITS.length);
		Set<Integer> v = new HashSet<>();
		for (int id : SNAPSHOT_VARBITS)
		{
			v.add(id);
		}
		TRANSMIT_SET = Collections.unmodifiableSet(v);
	}

	private final Client client;
	private final AnalyticsClient analytics;
	private final AnalyticsConfig config;
	private final AccountKeyedDeltaGuard guard = new AccountKeyedDeltaGuard();
	private int pendingTicks = -1;
	private long lastArea = Long.MIN_VALUE;

	@Inject
	public FarmingObservationCollector(Client client, AnalyticsClient analytics, AnalyticsConfig config)
	{
		this.client = client;
		this.analytics = analytics;
		this.config = config;
	}

	/** Region + plane + 16-tile cell: moving into another part of a farm re-arms a snapshot. */
	static long area(WorldPoint p)
	{
		return ((long) p.getRegionID() << 16) | ((long) p.getPlane() << 12) | ((p.getX() >> 4) & 0x3F) << 6 | ((p.getY() >> 4) & 0x3F);
	}

	static String signature(WorldPoint p, int[] values)
	{
		StringBuilder b = new StringBuilder().append(area(p)).append(':');
		for (int v : values)
		{
			b.append(v).append(',');
		}
		return b.toString();
	}

	@Subscribe
	public void onGameStateChanged(GameStateChanged event)
	{
		if (event.getGameState() == GameState.LOGGED_IN)
		{
			lastArea = Long.MIN_VALUE; // a (re)load re-arms the snapshot
		}
	}

	@Subscribe
	public void onVarbitChanged(VarbitChanged event)
	{
		boolean birdhouse = false;
		for (int varp : BIRDHOUSE_VARPS)
		{
			birdhouse |= event.getVarpId() == varp;
		}
		if ((TRANSMIT_SET.contains(event.getVarbitId()) || birdhouse) && pendingTicks < 0)
		{
			pendingTicks = SETTLE_TICKS;
		}
	}

	@Subscribe
	public void onGameTick(GameTick tick)
	{
		if (!config.enabled() || !config.trackFarmingState())
		{
			return;
		}
		WorldPoint location = Payloads.playerLocation(client, client.getLocalPlayer());
		if (location == null || !FARM_MAP_REGIONS.contains(location.getRegionID()))
		{
			pendingTicks = -1;
			lastArea = Long.MIN_VALUE;
			return;
		}
		long here = area(location);
		if (here != lastArea)
		{
			lastArea = here;
			if (pendingTicks < 0)
			{
				pendingTicks = SETTLE_TICKS;
			}
		}
		if (pendingTicks < 0)
		{
			return;
		}
		if (pendingTicks > 0)
		{
			pendingTicks--;
			return;
		}
		pendingTicks = -1;
		String rsn = Payloads.rsn(client);
		if (rsn == null)
		{
			return;
		}
		int[] values = new int[SNAPSHOT_VARBITS.length];
		for (int i = 0; i < values.length; i++)
		{
			values[i] = client.getVarbitValue(SNAPSHOT_VARBITS[i]);
		}
		int[] birdhouses = null;
		if (onFossilIsland(location))
		{
			birdhouses = new int[BIRDHOUSE_VARPS.length];
			for (int i = 0; i < birdhouses.length; i++)
			{
				birdhouses[i] = client.getVarpValue(BIRDHOUSE_VARPS[i]);
			}
		}
		String sig = signature(location, values) + (birdhouses == null ? "" : java.util.Arrays.toString(birdhouses));
		if (!guard.changed(client.getAccountHash(), "farming", sig))
		{
			return;
		}
		FarmingObservation payload = build(client, rsn, location, values);
		payload.varps = birdhouseVarps(birdhouses);
		analytics.enqueue(EventCategory.FARMING_OBSERVATION, payload);
	}

	static boolean onFossilIsland(WorldPoint p)
	{
		return p.getPlane() == 0 && FOSSIL_ISLAND_REGIONS.contains(p.getRegionID());
	}

	static List<FarmingObservation.Varp> birdhouseVarps(int[] values)
	{
		if (values == null)
		{
			return null;
		}
		List<FarmingObservation.Varp> out = new ArrayList<>(values.length);
		for (int i = 0; i < values.length; i++)
		{
			out.add(new FarmingObservation.Varp(BIRDHOUSE_VARPS[i], values[i]));
		}
		return out;
	}

	static FarmingObservation build(Client client, String rsn, WorldPoint location, int[] values)
	{
		FarmingObservation payload = new FarmingObservation();
		if (client != null)
		{
			Payloads.base(payload, client, rsn);
		}
		payload.regionId = location.getRegionID();
		payload.x = location.getX();
		payload.y = location.getY();
		payload.plane = location.getPlane();
		List<FarmingObservation.Varbit> varbits = new ArrayList<>(values.length);
		for (int i = 0; i < values.length; i++)
		{
			if (values[i] >= 0 && values[i] <= 255)
			{
				// Out-of-range values are omitted (unobserved), never masked into a wrong value.
				varbits.add(new FarmingObservation.Varbit(SNAPSHOT_VARBITS[i], values[i]));
			}
		}
		payload.varbits = varbits;
		return payload;
	}
}
