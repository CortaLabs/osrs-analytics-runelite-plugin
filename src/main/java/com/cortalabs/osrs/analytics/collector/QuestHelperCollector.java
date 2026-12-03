/*
 * Copyright (c) 2026, Corta Labs
 * BSD 2-Clause License. See LICENSE.
 */
package com.cortalabs.osrs.analytics.collector;

import com.cortalabs.osrs.analytics.AnalyticsConfig;
import com.cortalabs.osrs.analytics.dto.QuestHelperObservation;
import com.cortalabs.osrs.analytics.transport.AnalyticsClient;
import com.cortalabs.osrs.analytics.transport.EventCategory;
import java.util.Map;
import java.util.Objects;
import javax.inject.Inject;
import javax.inject.Singleton;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.GameTick;
import net.runelite.client.eventbus.Subscribe;

/** Observes on the client thread; only detached snapshots go to the existing batch queue. */
@Singleton
public final class QuestHelperCollector
{
	private static final int SAMPLE_TICKS = 2;
	private static final int REFRESH_TICKS = 50; // ~30s; server uses live heartbeat freshness

	private final Client client;
	private final AnalyticsClient analytics;
	private final AnalyticsConfig config;
	private final SessionContext sessions;
	private final QuestHelperAdapter adapter;
	private final EquipmentCollector equipment;
	private QuestHelperObservation last;
	private int ticks;
	private int lastSentTick;

	@Inject
	QuestHelperCollector(Client client, AnalyticsClient analytics, AnalyticsConfig config,
		SessionContext sessions, QuestHelperAdapter adapter, EquipmentCollector equipment)
	{
		this.client = client;
		this.analytics = analytics;
		this.config = config;
		this.sessions = sessions;
		this.adapter = adapter;
		this.equipment = equipment;
	}

	@Subscribe(priority = -1) // after Quest Helper's GameTick update
	public void onGameTick(GameTick event)
	{
		if (!enabled())
		{
			reset();
			return;
		}
		if (client.getGameState() != GameState.LOGGED_IN)
		{
			return;
		}
		String rsn = Payloads.rsn(client);
		if (rsn == null || !Payloads.isValidWorld(client.getWorld()))
		{
			return;
		}
		String session = sessions.current();
		ticks++;
		boolean sameLogin = last != null && session.equals(last.sessionId)
			&& rsn.equals(last.rsn) && Objects.equals(client.getWorld(), last.world);
		if (sameLogin && ticks % SAMPLE_TICKS != 0)
		{
			return;
		}
		Map<String, Object> context = adapter.observe();
		if (context.containsKey("helper") && equipment != null)
		{
			String digest = equipment.confirmLoadout();
			if (digest != null)
			{
				context.put("loadout_sha256", digest);
			}
		}
		if (!sameLogin || !context.equals(last.context) || ticks - lastSentTick >= REFRESH_TICKS)
		{
			publish(rsn, session, client.getWorld(), context);
		}
	}

	@Subscribe
	public void onGameStateChanged(GameStateChanged event)
	{
		GameState state = event.getGameState();
		if (state != GameState.HOPPING && state != GameState.LOGIN_SCREEN && state != GameState.CONNECTION_LOST)
		{
			return;
		}
		if (enabled() && last != null)
		{
			// The local player may already be gone and SessionCollector may have ended
			// the session. Use the identity of the observation we are invalidating.
			publish(last.rsn, last.sessionId, last.world,
				QuestHelperAdapter.state(state == GameState.HOPPING ? "transitioning" : "logged_out"));
		}
		reset();
	}

	public void reset()
	{
		if (last != null)
		{
			adapter.clear();
		}
		last = null;
		ticks = 0;
	}

	private boolean enabled()
	{
		return config.enabled() && config.trackQuestHelper();
	}

	private void publish(String rsn, String session, int world, Map<String, Object> context)
	{
		QuestHelperObservation observation = new QuestHelperObservation();
		Payloads.base(observation, client, rsn);
		observation.world = world;
		observation.sessionId = session;
		observation.context = context;
		analytics.enqueue(EventCategory.QUEST_HELPER_OBSERVATION, observation);
		last = observation;
		lastSentTick = ticks;
		analytics.flushNow(); // scheduler/rate limiter own I/O; changes don't wait for a long user interval
	}
}
