package com.cortalabs.osrs.analytics.collector;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import org.junit.Test;

public class PlaytimeCollectorTest
{
	@Test
	public void emitsEachNewPositiveValueOncePerAccount()
	{
		PlaytimeCollector.PlaytimeDedup dedup = new PlaytimeCollector.PlaytimeDedup();
		assertFalse(dedup.offer(1L, 0)); // not transmitted yet
		assertTrue(dedup.offer(1L, 90_000));
		assertFalse(dedup.offer(1L, 90_000));
		assertTrue(dedup.sentForCurrentAccount(1L));
		assertTrue(dedup.offer(1L, 90_015));
		assertFalse(dedup.sentForCurrentAccount(2L));
		assertTrue(dedup.offer(2L, 90_015)); // account switch resets
	}
}
