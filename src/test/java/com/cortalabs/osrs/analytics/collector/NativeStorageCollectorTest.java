package com.cortalabs.osrs.analytics.collector;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.cortalabs.osrs.analytics.dto.StorageReport;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.runelite.api.gameval.InventoryID;
import org.junit.Test;

public class NativeStorageCollectorTest
{
	private static final Instant NOW = Instant.parse("2026-11-30T02:00:00Z");

	private static StorageReport.Container box(String name, int id, long qty)
	{
		Map<Integer, Long> items = new LinkedHashMap<>();
		if (qty > 0)
		{
			items.put(id, qty);
		}
		return NativeStorageCollector.build("carryable", name, "personal", items, NOW);
	}

	@Test
	public void namesAlignWithDwmsAndGroupStorageIsShared()
	{
		assertEquals("Seed Vault", NativeStorageCollector.CONTAINERS.get(InventoryID.SEED_VAULT)[1]);
		assertEquals("Looting Bag", NativeStorageCollector.CONTAINERS.get(InventoryID.LOOTING_BAG)[1]);
		assertEquals("group_shared", NativeStorageCollector.CONTAINERS.get(InventoryID.INV_GROUP_TEMP)[2]);
	}

	@Test
	public void observationIsStampedAndEmptyIsAWitnessedEmpty()
	{
		StorageReport.Container empty = box("Looting Bag", 995, 0);
		assertEquals(NOW.toString(), empty.lastUpdated);
		assertTrue(empty.items.isEmpty());
	}

	@Test
	public void pendingSendsOnlyChangedContainersPerAccount()
	{
		NativeStorageCollector.Pending pending = new NativeStorageCollector.Pending();
		pending.stage(1L, box("Looting Bag", 995, 50));
		pending.stage(1L, box("Seed Box", 5295, 3));
		List<StorageReport.Container> first = pending.drain();
		assertEquals(2, first.size());
		assertTrue(pending.sentNonEmpty(1L, "carryable/Looting Bag"));

		pending.stage(1L, box("Looting Bag", 995, 50));
		assertFalse("unchanged contents are not resent", pending.hasChanges());
		pending.stage(1L, box("Looting Bag", 995, 0));
		assertEquals(1, pending.drain().size());
		assertFalse(pending.sentNonEmpty(1L, "carryable/Looting Bag"));

		pending.stage(2L, box("Seed Box", 5295, 3));
		assertTrue("account switch resets", pending.hasChanges());
		assertFalse(pending.sentNonEmpty(1L, "carryable/Seed Box"));
	}
}
