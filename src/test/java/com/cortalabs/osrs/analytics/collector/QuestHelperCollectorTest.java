/*
 * Copyright (c) 2026, Corta Labs
 * BSD 2-Clause License. See LICENSE.
 */
package com.cortalabs.osrs.analytics.collector;

import com.cortalabs.osrs.analytics.AnalyticsConfig;
import com.cortalabs.osrs.analytics.dto.BatchPayload;
import com.cortalabs.osrs.analytics.dto.PluginPayload;
import com.cortalabs.osrs.analytics.dto.QuestHelperObservation;
import com.cortalabs.osrs.analytics.transport.AnalyticsClient;
import com.cortalabs.osrs.analytics.transport.EventCategory;
import com.google.gson.Gson;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.Player;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.GameTick;
import org.junit.Test;
import static org.junit.Assert.*;

public class QuestHelperCollectorTest
{
	@Test
	public void refreshAndBoundaryObservationsDoNotRequireSessionOptIn()
	{
		Player player = (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
			(p, m, a) -> m.getName().equals("getName") ? "Player" : null);
		Player[] local = {player};
		int[] world = {330};
		Client client = (Client) Proxy.newProxyInstance(Client.class.getClassLoader(), new Class<?>[]{Client.class},
			(p, m, a) ->
			{
				switch (m.getName())
				{
					case "getGameState": return GameState.LOGGED_IN;
					case "getLocalPlayer": return local[0];
					case "getWorld": return world[0];
					default: return null;
				}
			});
		boolean[] granted = {false};
		AnalyticsConfig config = new AnalyticsConfig()
		{
			@Override public boolean enabled() { return true; }
			@Override public boolean trackQuestHelper() { return granted[0]; }
		};
		List<QuestHelperObservation> all = new ArrayList<>();
		AnalyticsClient analytics = new AnalyticsClient(null, null, new Gson())
		{
			@Override public void enqueue(EventCategory category, PluginPayload payload)
			{
				assertEquals(EventCategory.QUEST_HELPER_OBSERVATION, category);
				all.add((QuestHelperObservation) payload);
			}
		};
		SessionContext sessions = new SessionContext();
		QuestHelperAdapter adapter = new QuestHelperAdapter(client, List::of, p -> false);
		QuestHelperCollector collector = new QuestHelperCollector(client, analytics, config, sessions, adapter, null);
		collector.onGameTick(new GameTick());
		assertTrue(all.isEmpty());
		assertNull(sessions.peek());

		granted[0] = true;
		for (int i = 0; i < 52; i++)
		{
			collector.onGameTick(new GameTick());
		}
		String firstSession = sessions.peek();

		// SessionCollector can see the logout before this collector; no local player either.
		sessions.end();
		local[0] = null;
		GameStateChanged logout = new GameStateChanged();
		logout.setGameState(GameState.LOGIN_SCREEN);
		collector.onGameStateChanged(logout);
		local[0] = player;
		world[0] = 331;
		collector.onGameTick(new GameTick());

		assertEquals(4, all.size());
		assertEquals("missing", all.get(0).context.get("status"));
		assertEquals("missing", all.get(1).context.get("status")); // heartbeat, not per tick
		assertEquals("logged_out", all.get(2).context.get("status"));
		assertEquals(firstSession, all.get(2).sessionId);
		assertEquals("Player", all.get(2).rsn);
		assertEquals(Integer.valueOf(330), all.get(2).world);
		assertNotEquals(firstSession, all.get(3).sessionId);
		assertEquals(Integer.valueOf(331), all.get(3).world);
		BatchPayload batch = new BatchPayload();
		batch.questHelperObservations = all;
		assertEquals(firstSession, new Gson().toJsonTree(batch).getAsJsonObject()
			.getAsJsonArray("quest_helper_observations").get(0).getAsJsonObject().get("session_id").getAsString());
	}
}
