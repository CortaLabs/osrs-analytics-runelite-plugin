/*
 * Copyright (c) 2026, Corta Labs
 * BSD 2-Clause License. See LICENSE.
 */
package com.cortalabs.osrs.analytics.collector;

import com.cortalabs.osrs.analytics.AnalyticsConfig;
import com.cortalabs.osrs.analytics.dto.CombatAttempt;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import net.runelite.api.Actor;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.Hitsplat;
import net.runelite.api.HitsplatID;
import net.runelite.api.NPC;
import net.runelite.api.Player;
import net.runelite.api.Prayer;
import net.runelite.api.WorldView;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.gameval.NpcID;
import net.runelite.api.events.ActorDeath;
import net.runelite.api.events.AnimationChanged;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.HitsplatApplied;
import org.junit.Test;
import static org.junit.Assert.*;

public class CombatRecorderTest
{
	@Test
	public void recordsOrdinaryNpcAndBossWithSameCollector()
	{
		for (int npcId : new int[]{NpcID.GIANTRAT, NpcID.RAT_BOSS_INSTANCE})
		{
			Fixture f = new Fixture(npcId);
			f.tick(20);
			assertTrue(f.rows.isEmpty());
			f.hit(f.player, 7, HitsplatID.DAMAGE_ME, true);
			f.hit(f.target, 99, HitsplatID.DAMAGE_OTHER, false);
			f.hit(f.target, 24, HitsplatID.DAMAGE_ME, true);
			f.hit(f.player, 10, HitsplatID.HEAL, true);
			AnimationChanged cue = new AnimationChanged();
			cue.setActor(f.target);
			f.recorder.onAnimationChanged(cue);
			f.tick(21);
			f.recorder.onActorDeath(new ActorDeath(f.target));
			assertEquals(1, f.rows.size());
			CombatAttempt row = f.rows.get(0);
			assertEquals("target_death_observed", row.recording.endReason);
			assertEquals(npcId, row.recording.npcId);
			assertEquals(1, row.recording.durationTicks);
			assertEquals(6, row.recording.observations.size());
			JsonObject json = new Gson().toJsonTree(row).getAsJsonObject().getAsJsonObject("recording");
			assertEquals(4, json.getAsJsonArray("observations").get(0).getAsJsonObject().get("prayer_mask").getAsInt());
			assertEquals(24, json.getAsJsonArray("observations").get(2).getAsJsonObject().get("amount").getAsInt());
			assertFalse(json.getAsJsonArray("observations").get(3).getAsJsonObject().get("is_damage_type").getAsBoolean());
		}
	}

	@Test
	public void disabledDropsOpenCaptureAndHopClosesPriorWorld()
	{
		Fixture f = new Fixture(123);
		f.tick(10);
		f.optedIn = false;
		f.tick(11);
		f.recorder.onActorDeath(new ActorDeath(f.target));
		assertTrue(f.rows.isEmpty());
		f.optedIn = true;
		f.tick(12);
		GameStateChanged hop = new GameStateChanged();
		hop.setGameState(GameState.HOPPING);
		f.recorder.onGameStateChanged(hop);
		assertEquals("world_changed", f.rows.get(0).recording.endReason);
		assertEquals(Integer.valueOf(330), f.rows.get(0).world);
		f.recorder.onActorDeath(new ActorDeath(f.target));
		assertEquals(1, f.rows.size());
	}

	@Test
	public void capsLongFightWithoutRepeatedlyRestartingWhileStillEngaged()
	{
		Fixture f = new Fixture(123);
		for (int tick = 0; tick < CombatRecorder.MAX_TICKS + 20; tick++) f.tick(tick);
		assertEquals(1, f.rows.size());
		CombatAttempt.Recording capture = f.rows.get(0).recording;
		assertEquals("capture_limit", capture.endReason);
		assertEquals(CombatRecorder.MAX_TICKS, capture.durationTicks);
		assertEquals(CombatRecorder.MAX_TICKS + 1, capture.observations.size());
	}

	private static final class Fixture
	{
		int tick;
		boolean optedIn = true;
		final List<CombatAttempt> rows = new ArrayList<>();
		final Player player;
		final NPC target;
		final CombatRecorder recorder;

		Fixture(int npcId)
		{
			Actor[] actors = new Actor[2];
			WorldView view = proxy(WorldView.class, (p, m, a) -> false);
			player = proxy(Player.class, (p, m, a) -> {
				switch (m.getName())
				{
					case "getInteracting": return actors[1];
					case "getWorldView": return view;
					case "getWorldLocation": return new WorldPoint(3200, 3201, 0);
					case "getName": return "Combat Test";
					case "isDead": return false;
					default: throw new AssertionError(m.getName());
				}
			});
			actors[0] = player;
			target = proxy(NPC.class, (p, m, a) -> {
				switch (m.getName())
				{
					case "getInteracting": return actors[0];
					case "getId": return npcId;
					case "getAnimation": return 12;
					case "getCombatLevel": return 30;
					case "getWorldView": return view;
					case "isDead": return false;
					default: throw new AssertionError(m.getName());
				}
			});
			actors[1] = target;
			Client client = proxy(Client.class, (p, m, a) -> {
				switch (m.getName())
				{
					case "getLocalPlayer": return player;
					case "getGameState": return GameState.LOGGED_IN;
					case "getTickCount": return tick;
					case "getBoostedSkillLevel": return 70;
					case "getWorld": return 330;
					case "getRevision": return 234;
					case "isPrayerActive": return a[0] == Prayer.PROTECT_FROM_MAGIC;
					default: throw new AssertionError(m.getName());
				}
			});
			AnalyticsConfig config = proxy(AnalyticsConfig.class, (p, m, a) -> m.getName().equals("enabled") || optedIn);
			recorder = new CombatRecorder(client, config, new SessionContext(), rows::add);
		}

		void tick(int n)
		{
			tick = n;
			recorder.onGameTick(new GameTick());
		}

		void hit(Actor actor, int amount, int type, boolean mine)
		{
			HitsplatApplied event = new HitsplatApplied();
			event.setActor(actor);
			event.setHitsplat(proxy(Hitsplat.class, (p, m, a) -> {
				switch (m.getName())
				{
					case "getAmount": return amount;
					case "getHitsplatType": return type;
					case "isMine": return mine;
					default: throw new AssertionError(m.getName());
				}
			}));
			recorder.onHitsplatApplied(event);
		}
	}

	private static <T> T proxy(Class<T> type, InvocationHandler handler)
	{
		return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
	}
}
