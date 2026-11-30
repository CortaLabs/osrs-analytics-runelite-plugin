package com.cortalabs.osrs.analytics.collector;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import com.cortalabs.osrs.analytics.dto.FarmingObservation;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.util.HashSet;
import java.util.Set;
import net.runelite.api.coords.WorldPoint;
import org.junit.Test;

public class FarmingObservationCollectorTest
{
	@Test
	public void catalogConstantsAreCompleteAndUnique()
	{
		assertEquals(118, FarmingObservationCollector.FARM_MAP_REGIONS.size());
		Set<Integer> varbits = new HashSet<>();
		for (int v : FarmingObservationCollector.TRANSMIT_VARBITS)
		{
			varbits.add(v);
		}
		assertEquals(26, varbits.size());
		assertTrue(FarmingObservationCollector.FARM_MAP_REGIONS.contains(11062)); // Catherby
		assertTrue(FarmingObservationCollector.FARM_MAP_REGIONS.contains(11321)); // Troll Stronghold
	}

	@Test
	public void signatureTracksAreaAndValuesNotEveryStep()
	{
		int[] values = new int[26];
		WorldPoint a = new WorldPoint(2813, 3463, 0);
		String base = FarmingObservationCollector.signature(a, values);
		assertEquals(base, FarmingObservationCollector.signature(new WorldPoint(2814, 3462, 0), values));
		assertNotEquals(base, FarmingObservationCollector.signature(new WorldPoint(2840, 3463, 0), values));
		values[3] = 36;
		assertNotEquals(base, FarmingObservationCollector.signature(a, values));
	}

	@Test
	public void payloadMatchesTheBackendContract()
	{
		int[] values = new int[29];
		values[0] = 255;
		FarmingObservation p = FarmingObservationCollector.build(null, "x", new WorldPoint(2826, 3694, 0), values);
		JsonObject o = new Gson().toJsonTree(p).getAsJsonObject();
		assertEquals(11321, o.get("region_id").getAsInt());
		assertEquals(29, o.getAsJsonArray("varbits").size());
		assertEquals(7963, o.getAsJsonArray("varbits").get(28).getAsJsonObject().get("varbit_id").getAsInt());
		JsonObject first = o.getAsJsonArray("varbits").get(0).getAsJsonObject();
		assertEquals(4771, first.get("varbit_id").getAsInt());
		assertEquals(255, first.get("value").getAsInt());
		assertEquals(2826, o.get("x").getAsInt());
	}

	@Test
	public void birdhouseVarpsOnlyOnFossilIslandSurface()
	{
		assertTrue(FarmingObservationCollector.onFossilIsland(new WorldPoint(3677, 3882, 0)));
		org.junit.Assert.assertFalse(FarmingObservationCollector.onFossilIsland(new WorldPoint(3677, 3882, 1)));
		org.junit.Assert.assertFalse(FarmingObservationCollector.onFossilIsland(new WorldPoint(2813, 3463, 0)));
		org.junit.Assert.assertNull(FarmingObservationCollector.birdhouseVarps(null));
		JsonObject o = new Gson().toJsonTree(FarmingObservationCollector.birdhouseVarps(new int[]{27, 0, 1, 3})
			.get(0)).getAsJsonObject();
		assertEquals(1626, o.get("varp_id").getAsInt());
		assertEquals(27, o.get("value").getAsInt());
	}
}
