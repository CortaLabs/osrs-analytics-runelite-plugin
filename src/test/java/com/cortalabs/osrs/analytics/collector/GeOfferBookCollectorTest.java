/*
 * Copyright (c) 2025, Corta Labs
 * BSD 2-Clause License. See LICENSE.
 */
package com.cortalabs.osrs.analytics.collector;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import com.cortalabs.osrs.analytics.dto.GeOffers;
import java.lang.reflect.Proxy;
import java.util.List;
import net.runelite.api.GrandExchangeOffer;
import net.runelite.api.GrandExchangeOfferState;
import org.junit.Test;

public class GeOfferBookCollectorTest
{
	private static GrandExchangeOffer offer(GrandExchangeOfferState state, int item, int price, int total, int filled, int spent)
	{
		return (GrandExchangeOffer) Proxy.newProxyInstance(GrandExchangeOffer.class.getClassLoader(),
			new Class<?>[]{GrandExchangeOffer.class}, (p, m, a) ->
			{
				switch (m.getName())
				{
					case "getState":
						return state;
					case "getItemId":
						return item;
					case "getPrice":
						return (long) price;
					case "getTotalQuantity":
						return total;
					case "getQuantitySold":
						return filled;
					case "getSpent":
						return (long) spent;
					default:
						return null;
				}
			});
	}

	@Test
	public void snapshotsEverySyncedSlotWithWireStates()
	{
		GrandExchangeOffer[] offers = new GrandExchangeOffer[8];
		offers[0] = offer(GrandExchangeOfferState.BUYING, 564, 135, 1000, 400, 52000);
		offers[1] = offer(GrandExchangeOfferState.CANCELLED_SELL, 4151, 1500000, 1, 0, 0);
		offers[2] = offer(GrandExchangeOfferState.EMPTY, 999, 5, 5, 5, 5);
		List<GeOffers.Slot> slots = GeOfferBookCollector.slots(offers);
		assertEquals("null (unsynced) slots are omitted, not empty", 3, slots.size());
		assertEquals("buying", slots.get(0).state);
		assertEquals(400, slots.get(0).quantityFilled);
		assertEquals(52000L, slots.get(0).spent);
		assertEquals("cancelled_sell", slots.get(1).state);
		assertEquals("empty", slots.get(2).state);
		assertEquals("an empty slot carries no stale offer fields", 0, slots.get(2).itemId);
	}

	@Test
	public void signatureChangesWhenAFillProgresses()
	{
		GrandExchangeOffer[] a = {offer(GrandExchangeOfferState.BUYING, 564, 135, 1000, 400, 52000)};
		GrandExchangeOffer[] b = {offer(GrandExchangeOfferState.BUYING, 564, 135, 1000, 401, 52135)};
		assertNotEquals(GeOfferBookCollector.signature(GeOfferBookCollector.slots(a)),
			GeOfferBookCollector.signature(GeOfferBookCollector.slots(b)));
		assertEquals(GeOfferBookCollector.signature(GeOfferBookCollector.slots(a)),
			GeOfferBookCollector.signature(GeOfferBookCollector.slots(a)));
	}
}
