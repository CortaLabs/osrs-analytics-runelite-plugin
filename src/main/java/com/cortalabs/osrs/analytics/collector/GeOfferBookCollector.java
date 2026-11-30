/*
 * Copyright (c) 2025, Corta Labs
 * BSD 2-Clause License. See LICENSE.
 */
package com.cortalabs.osrs.analytics.collector;

import com.cortalabs.osrs.analytics.AnalyticsConfig;
import com.cortalabs.osrs.analytics.dto.GeOffers;
import com.cortalabs.osrs.analytics.transport.AnalyticsClient;
import com.cortalabs.osrs.analytics.transport.EventCategory;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import javax.inject.Inject;
import javax.inject.Singleton;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.GrandExchangeOffer;
import net.runelite.api.GrandExchangeOfferState;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.GrandExchangeOfferChanged;
import net.runelite.client.eventbus.Subscribe;

/**
 * Grand Exchange offer book (Hill 7): after any slot changes, waits
 * {@value #SETTLE_TICKS} ticks (login fires all eight slots at once) and sends a
 * snapshot of every slot — state, item, offer price, total / filled quantity and
 * gp spent. Sent only when the book differs from the last one sent for this
 * account ({@link AccountKeyedDeltaGuard}). Read-only: never touches an offer.
 */
@Singleton
public class GeOfferBookCollector
{
	static final int SETTLE_TICKS = 2;

	private final Client client;
	private final AnalyticsClient analytics;
	private final AnalyticsConfig config;
	private final AccountKeyedDeltaGuard guard = new AccountKeyedDeltaGuard();
	private int pendingTicks = -1;

	@Inject
	public GeOfferBookCollector(Client client, AnalyticsClient analytics, AnalyticsConfig config)
	{
		this.client = client;
		this.analytics = analytics;
		this.config = config;
	}

	@Subscribe
	public void onGrandExchangeOfferChanged(GrandExchangeOfferChanged event)
	{
		if (pendingTicks < 0)
		{
			pendingTicks = SETTLE_TICKS;
		}
	}

	@Subscribe
	public void onGameTick(GameTick tick)
	{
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
		if (!config.enabled() || !config.trackGeTrades() || client.getGameState() != GameState.LOGGED_IN)
		{
			return;
		}
		String rsn = Payloads.rsn(client);
		GrandExchangeOffer[] offers = client.getGrandExchangeOffers();
		if (rsn == null || offers == null)
		{
			return;
		}
		List<GeOffers.Slot> slots = slots(offers);
		if (slots.isEmpty() || !guard.changed(client.getAccountHash(), "ge_offers", signature(slots)))
		{
			return;
		}
		GeOffers payload = new GeOffers();
		Payloads.base(payload, client, rsn);
		payload.slots = slots;
		analytics.enqueue(EventCategory.GE_OFFERS, payload);
	}

	/** One wire slot per synced client slot (a null offer is unsynced: omitted, not empty). */
	static List<GeOffers.Slot> slots(GrandExchangeOffer[] offers)
	{
		List<GeOffers.Slot> out = new ArrayList<>();
		for (int i = 0; i < offers.length && i < 8; i++)
		{
			GrandExchangeOffer o = offers[i];
			if (o == null || o.getState() == null)
			{
				continue;
			}
			GeOffers.Slot s = new GeOffers.Slot();
			s.slot = i;
			s.state = wireState(o.getState());
			boolean empty = o.getState() == GrandExchangeOfferState.EMPTY;
			s.itemId = empty ? 0 : Math.max(0, o.getItemId());
			s.priceEach = empty ? 0L : Math.max(0L, o.getPrice());
			s.totalQuantity = empty ? 0 : Math.max(0, o.getTotalQuantity());
			s.quantityFilled = empty ? 0 : Math.max(0, o.getQuantitySold());
			s.spent = empty ? 0L : Math.max(0L, o.getSpent());
			out.add(s);
		}
		return out;
	}

	static String wireState(GrandExchangeOfferState state)
	{
		return state.name().toLowerCase(Locale.ROOT);
	}

	static String signature(List<GeOffers.Slot> slots)
	{
		StringBuilder b = new StringBuilder();
		for (GeOffers.Slot s : slots)
		{
			b.append(s.slot).append(':').append(s.state).append(':').append(s.itemId).append(':')
				.append(s.priceEach).append(':').append(s.totalQuantity).append(':')
				.append(s.quantityFilled).append(':').append(s.spent).append(';');
		}
		return b.toString();
	}
}
