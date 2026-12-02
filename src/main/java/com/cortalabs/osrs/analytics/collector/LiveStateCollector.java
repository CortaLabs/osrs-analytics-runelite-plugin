/*
 * Copyright (c) 2025, Corta Labs
 * BSD 2-Clause License. See LICENSE.
 */
package com.cortalabs.osrs.analytics.collector;

import com.cortalabs.osrs.analytics.AnalyticsConfig;
import com.cortalabs.osrs.analytics.dto.LiveState;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.function.LongSupplier;
import javax.inject.Inject;
import javax.inject.Singleton;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.Skill;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.GameTick;
import net.runelite.api.gameval.VarPlayerID;
import net.runelite.api.gameval.VarbitID;
import net.runelite.client.eventbus.Subscribe;

/**
 * Captures an immutable live-state snapshot on the client thread each {@link GameTick}
 * (vitals, world metadata, rolling non-idle activity, and non-destructive session ticks)
 * and serves it to {@code AnalyticsClient} off-thread through a {@link LiveStateHolder}
 * enforcing the same 30s freshness / clear-on-logout contract as {@link LivePositionCollector}.
 */
@Singleton
public class LiveStateCollector
{
	private final Client client;
	private final AnalyticsConfig config;
	private final SessionContext sessions;
	private final EfficiencyCollector efficiencyCollector;
	private final ActivityClassificationCollector activityClassificationCollector;
	private final LiveStateHolder holder;

	@Inject
	public LiveStateCollector(
		Client client,
		AnalyticsConfig config,
		SessionContext sessions,
		EfficiencyCollector efficiencyCollector,
		ActivityClassificationCollector activityClassificationCollector)
	{
		this(
			client,
			config,
			sessions,
			efficiencyCollector,
			activityClassificationCollector,
			System::currentTimeMillis);
	}

	LiveStateCollector(
		Client client,
		AnalyticsConfig config,
		SessionContext sessions,
		EfficiencyCollector efficiencyCollector,
		ActivityClassificationCollector activityClassificationCollector,
		LongSupplier clockMs)
	{
		this.client = client;
		this.config = config;
		this.sessions = sessions;
		this.efficiencyCollector = efficiencyCollector;
		this.activityClassificationCollector = activityClassificationCollector;
		this.holder = new LiveStateHolder(clockMs);
	}

	@Subscribe
	public void onGameTick(GameTick tick)
	{
		if (!config.enabled() || !config.trackLivePosition())
		{
			holder.invalidate();
			return;
		}
		String rsn = client.getGameState() == GameState.LOGGED_IN ? Payloads.rsn(client) : null;
		if (rsn == null)
		{
			holder.invalidate();
			return;
		}

		LiveState state = new LiveState();
		state.observedRsn = rsn;
		int world = client.getWorld();
		state.world = Payloads.isValidWorld(world) ? Integer.valueOf(world) : null;
		state.worldTypes = Payloads.worldTypes(client);
		state.sessionId = sessions.peek();

		int hpBase = client.getRealSkillLevel(Skill.HITPOINTS);
		if (hpBase >= 1 && hpBase <= 255)
		{
			state.hitpointsBase = Integer.valueOf(hpBase);
			int hpCur = client.getBoostedSkillLevel(Skill.HITPOINTS);
			if (hpCur >= 0)
			{
				state.hitpointsCurrent = Integer.valueOf(hpCur);
			}
		}

		int prayerBase = client.getRealSkillLevel(Skill.PRAYER);
		if (prayerBase >= 1 && prayerBase <= 255)
		{
			state.prayerBase = Integer.valueOf(prayerBase);
			int prayerCur = client.getBoostedSkillLevel(Skill.PRAYER);
			if (prayerCur >= 0)
			{
				state.prayerCurrent = Integer.valueOf(prayerCur);
			}
		}

		int rawEnergy = client.getEnergy();
		if (rawEnergy >= 0)
		{
			state.runEnergy = clampPercent(rawEnergy / 100);
		}

		int rawSpec = client.getVarpValue(VarPlayerID.SA_ENERGY);
		if (rawSpec >= 0)
		{
			state.specialAttackPercent = clampPercent(rawSpec / 10);
		}

		int spellbook = client.getVarbitValue(VarbitID.SPELLBOOK);
		if (spellbook >= 0 && spellbook <= 10)
		{
			state.spellbook = Integer.valueOf(spellbook);
		}

		ActivityClassificationCollector.RollingSnapshot rolling =
			activityClassificationCollector.rollingSnapshot();
		if (rolling != null)
		{
			state.currentActivityBucket = rolling.currentActivityBucket;
			state.currentActivityAt = rolling.currentActivityAt;
			state.recentActivity5m = rolling.recentActivity5m != null
				? Collections.unmodifiableMap(new LinkedHashMap<>(rolling.recentActivity5m))
				: null;
			state.recentActivity15m = rolling.recentActivity15m != null
				? Collections.unmodifiableMap(new LinkedHashMap<>(rolling.recentActivity15m))
				: null;
		}

		EfficiencyCollector.LiveProgress eff = efficiencyCollector.liveProgress();
		if (eff != null)
		{
			if (state.sessionId == null)
			{
				state.sessionId = eff.sessionId;
			}
			state.sessionActiveTicks = Integer.valueOf(eff.activeTicks);
			state.sessionIdleTicks = Integer.valueOf(eff.idleTicks);
			state.sessionDurationTicks = Integer.valueOf(eff.durationTicks);
		}

		holder.capture(state);
	}

	@Subscribe
	public void onGameStateChanged(GameStateChanged event)
	{
		GameState gameState = event.getGameState();
		if (gameState == GameState.LOGIN_SCREEN || gameState == GameState.CONNECTION_LOST || gameState == GameState.HOPPING)
		{
			holder.invalidate();
		}
	}

	/** Thread-safe batch-thread read returning the fresh live state or {@code null}. */
	public LiveState currentLiveState()
	{
		return holder.current();
	}

	private static Integer clampPercent(int pct)
	{
		return Integer.valueOf(Math.max(0, Math.min(100, pct)));
	}

	/** Thread-safe holder enforcing strict 30s freshness without touching Client. */
	static final class LiveStateHolder
	{
		static final long FRESHNESS_WINDOW_MS = 30_000L;

		private final LongSupplier clockMs;
		private LiveState snapshot;
		private long capturedAtMs;

		LiveStateHolder(LongSupplier clockMs)
		{
			this.clockMs = clockMs;
		}

		synchronized void capture(LiveState state)
		{
			this.snapshot = state;
			this.capturedAtMs = clockMs.getAsLong();
		}

		synchronized void invalidate()
		{
			this.snapshot = null;
		}

		synchronized LiveState current()
		{
			if (snapshot == null)
			{
				return null;
			}
			if (clockMs.getAsLong() - capturedAtMs > FRESHNESS_WINDOW_MS)
			{
				return null;
			}
			return snapshot;
		}
	}
}
