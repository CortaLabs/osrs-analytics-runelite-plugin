/*
 * Copyright (c) 2025, Corta Labs
 * BSD 2-Clause License. See LICENSE.
 */
package com.cortalabs.osrs.analytics.collector;

import com.cortalabs.osrs.analytics.collector.LiveStateCollector.LiveStateHolder;
import com.cortalabs.osrs.analytics.dto.LiveState;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

public class LiveStateCollectorTest
{
	@Test
	public void emptyHolderEmitsNothing()
	{
		long[] clock = {1_000L};
		assertNull(new LiveStateHolder(() -> clock[0]).current());
	}

	@Test
	public void returnsFreshSnapshotAndOmitsStalePastFreshnessWindow()
	{
		long[] clock = {1_000L};
		LiveStateHolder holder = new LiveStateHolder(() -> clock[0]);
		LiveState state = new LiveState();
		state.world = 604;
		state.runEnergy = 84;
		holder.capture(state);

		LiveState fresh = holder.current();
		assertNotNull(fresh);
		assertEquals(Integer.valueOf(604), fresh.world);
		assertEquals(Integer.valueOf(84), fresh.runEnergy);
		assertNull(fresh.hitpointsCurrent);

		clock[0] += LiveStateHolder.FRESHNESS_WINDOW_MS;
		assertNotNull("inclusive at 30s edge", holder.current());

		clock[0] += 1L;
		assertNull("past 30s freshness window must return null", holder.current());
	}

	@Test
	public void invalidateImmediatelyClearsHeldSnapshot()
	{
		long[] clock = {1_000L};
		LiveStateHolder holder = new LiveStateHolder(() -> clock[0]);
		LiveState state = new LiveState();
		state.world = 487;
		holder.capture(state);

		assertNotNull(holder.current());
		holder.invalidate();
		assertNull(holder.current());
	}
}
