package com.cortalabs.osrs.analytics.collector;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.cortalabs.osrs.analytics.dto.StorageReport;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;

public class DwmsStorageCollectorTest
{
	private static final Instant NOW = Instant.parse("2026-11-30T02:00:00Z");

	private static Map<String, Object> storage(String category, String name, long lastUpdated, Object... idQty)
	{
		Map<String, Object> s = new HashMap<>();
		s.put("category", category);
		s.put("name", name);
		s.put("lastUpdated", lastUpdated);
		List<Map<String, Object>> items = new ArrayList<>();
		for (int i = 0; i < idQty.length; i += 2)
		{
			Map<String, Object> item = new HashMap<>();
			item.put("id", idQty[i]);
			item.put("quantity", idQty[i + 1]);
			items.add(item);
		}
		s.put("items", items);
		return s;
	}

	private static Map<String, Object> response(String target, Object version, List<Map<String, Object>> storages)
	{
		Map<String, Object> data = new HashMap<>();
		data.put("source", "Dude, Where's My Stuff?");
		data.put("target", target);
		data.put("version", version);
		data.put("storages", storages);
		return data;
	}

	@Test
	public void ignoresResponsesForOtherPluginsOrVersions()
	{
		List<Map<String, Object>> one = Arrays.asList(storage("poh", "Armour case", 1L, 1127, 1L));
		assertNull(DwmsStorageCollector.parse(response("other-plugin", 1, one), NOW));
		assertNull(DwmsStorageCollector.parse(response("osrs-analytics", 2, one), NOW));
		assertNull(DwmsStorageCollector.parse(null, NOW));
	}

	@Test
	public void skipsNativeOwnedContainersAndKeepsSourceTimes()
	{
		long seen = NOW.toEpochMilli() - 60_000L;
		List<StorageReport.Container> out = DwmsStorageCollector.parse(response("osrs-analytics", 1, Arrays.asList(
			storage("world", "Bank", seen, 995, 1000L),
			storage("carryable", "Inventory", seen, 311, 1L),
			storage("coins", "Bank", seen, 995, 1000L),
			storage("carryable", "Rune Pouch", seen, 560, 12000L, 565, 3000L),
			storage("stash", "Untimed", -1L, 1059, 1L))), NOW);
		assertEquals(2, out.size());
		StorageReport.Container pouch = out.get(0);
		assertEquals("carryable", pouch.category);
		assertEquals("Rune Pouch", pouch.key);
		assertEquals(Instant.ofEpochMilli(seen).toString(), pouch.lastUpdated);
		assertEquals(2, pouch.items.size());
		assertNull("lastUpdated -1 is unknown, never receipt time", out.get(1).lastUpdated);
	}

	@Test
	public void repeatedNamesGetStableSuffixesAndBadEntriesAreDropped()
	{
		List<StorageReport.Container> out = DwmsStorageCollector.parse(response("osrs-analytics", 1, Arrays.asList(
			storage("death", "Deathpile", 1L, 4151, 1L),
			storage("death", "Deathpile", 1L, 4587, 1L),
			storage("stash", "", 1L, 1059, 1L),
			storage("poh", "Empty", 1L),
			storage("poh", "Bad qty", 1L, 1127, 0L))), NOW);
		assertEquals(2, out.size());
		assertEquals("Deathpile", out.get(0).key);
		assertEquals("Deathpile #2", out.get(1).key);
	}

	@Test
	public void groupStorageIsTaggedGroupShared()
	{
		List<StorageReport.Container> out = DwmsStorageCollector.parse(response("osrs-analytics", 1, Arrays.asList(
			storage("world", "Group Storage", 1L, 1127, 1L), storage("world", "Seed Vault", 1L, 5295, 3L))), NOW);
		assertEquals("group_shared", out.get(0).ownershipScope);
		assertEquals("personal", out.get(1).ownershipScope);
	}

	@Test
	public void futureTimestampsBeyondSkewAreUnknown()
	{
		assertNull(DwmsStorageCollector.lastUpdated(NOW.toEpochMilli() + 3_600_000L, NOW));
		assertEquals(NOW.toString(), DwmsStorageCollector.lastUpdated(NOW.toEpochMilli(), NOW));
	}

	@Test
	public void dedupSendsOnContentChangeAndRefreshesTimesOnlyAfterInterval()
	{
		DwmsStorageCollector.Dedup dedup = new DwmsStorageCollector.Dedup();
		List<StorageReport.Container> a = DwmsStorageCollector.parse(response("osrs-analytics", 1,
			Arrays.asList(storage("poh", "Armour case", 1000L, 1127, 1L))), NOW);
		List<StorageReport.Container> aLater = DwmsStorageCollector.parse(response("osrs-analytics", 1,
			Arrays.asList(storage("poh", "Armour case", 2000L, 1127, 1L))), NOW);
		List<StorageReport.Container> b = DwmsStorageCollector.parse(response("osrs-analytics", 1,
			Arrays.asList(storage("poh", "Armour case", 2000L, 1127, 2L))), NOW);
		assertTrue(dedup.offer(7L, a, 0L));
		assertFalse("same contents", dedup.offer(7L, a, 1_000L));
		assertFalse("only times advanced, too soon", dedup.offer(7L, aLater, 60_000L));
		assertTrue("times advanced after refresh interval",
			dedup.offer(7L, aLater, DwmsStorageCollector.Dedup.REFRESH_MILLIS + 1L));
		assertTrue("contents changed", dedup.offer(7L, b, DwmsStorageCollector.Dedup.REFRESH_MILLIS + 2L));
		assertTrue("account switch resets", dedup.offer(8L, b, DwmsStorageCollector.Dedup.REFRESH_MILLIS + 3L));
	}
}
