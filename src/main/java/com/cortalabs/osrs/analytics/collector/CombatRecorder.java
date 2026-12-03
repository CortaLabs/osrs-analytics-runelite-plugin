/*
 * Copyright (c) 2026, Corta Labs
 * BSD 2-Clause License. See LICENSE.
 */
package com.cortalabs.osrs.analytics.collector;

import com.cortalabs.osrs.analytics.AnalyticsConfig;
import com.cortalabs.osrs.analytics.dto.CombatAttempt;
import com.cortalabs.osrs.analytics.transport.AnalyticsClient;
import com.cortalabs.osrs.analytics.transport.EventCategory;
import java.util.function.Consumer;
import javax.inject.Inject;
import javax.inject.Singleton;
import net.runelite.api.Actor;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.Hitsplat;
import net.runelite.api.HitsplatID;
import net.runelite.api.NPC;
import net.runelite.api.Player;
import net.runelite.api.Prayer;
import net.runelite.api.Skill;
import net.runelite.api.WorldView;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.events.ActorDeath;
import net.runelite.api.events.AnimationChanged;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.HitsplatApplied;
import net.runelite.api.events.NpcDespawned;
import net.runelite.client.RuneLiteProperties;
import net.runelite.client.eventbus.Subscribe;

/** Filtered capture for one local-player/NPC engagement. All methods run on the client thread. */
@Singleton
public final class CombatRecorder
{
	static final int MAX_TICKS = 600;
	static final int MAX_OBSERVATIONS = 1024;
	private static final int QUIET_TICKS = 8;
	private final Client client;
	private final AnalyticsConfig config;
	private final SessionContext sessions;
	private final Consumer<CombatAttempt> publish;
	private Window active;
	private NPC cappedTarget;

	@Inject
	CombatRecorder(Client client, AnalyticsConfig config, SessionContext sessions, AnalyticsClient analytics)
	{
		this(client, config, sessions, row -> analytics.enqueue(EventCategory.COMBAT_ATTEMPT, row));
	}

	CombatRecorder(Client client, AnalyticsConfig config, SessionContext sessions, Consumer<CombatAttempt> publish)
	{
		this.client = client;
		this.config = config;
		this.sessions = sessions;
		this.publish = publish;
	}

	@Subscribe
	public void onGameTick(GameTick event)
	{
		if (!enabled())
		{
			clear();
			return;
		}
		if (client.getGameState() != GameState.LOGGED_IN) return;
		Player player = client.getLocalPlayer();
		if (player == null || player.isDead()) return;
		int tick = client.getTickCount();
		Actor interaction = player.getInteracting();
		NPC target = interaction instanceof NPC ? (NPC) interaction : null;
		if (active != null && active.player != player)
		{
			clear(); // never finish another account's partial window using this client context
		}
		if (active != null && !sameScene(active, player, tick))
		{
			finish("world_changed", active.lastTick);
		}
		if (cappedTarget != null && cappedTarget != target && cappedTarget.getInteracting() != player) cappedTarget = null;
		boolean mutual = eligible(player, target) && target.getInteracting() == player;
		if (active != null && target != null && target != active.target)
		{
			finish("target_changed", tick);
		}
		if (active == null && mutual) start(player, target, tick, "mutual_interaction");
		Window current = currentAt(tick);
		if (current == null) return;
		if (mutual && target == current.target) current.lastEngaged = tick;
		if (tick - current.lastEngaged >= QUIET_TICKS)
		{
			finish("engagement_lost", tick);
			return;
		}
		if (current.lastFrameTick == tick) return;
		current.lastFrameTick = tick;
		WorldPoint tile = player.getWorldLocation(); // instance-local view coordinates, NOT a world discovery
		int hp = client.getBoostedSkillLevel(Skill.HITPOINTS);
		if (tile == null || hp < 0 || hp > 255 || !validTile(tile)) return;
		int mask = (client.isPrayerActive(Prayer.PROTECT_FROM_MELEE) ? 1 : 0)
			| (client.isPrayerActive(Prayer.PROTECT_FROM_MISSILES) ? 2 : 0)
			| (client.isPrayerActive(Prayer.PROTECT_FROM_MAGIC) ? 4 : 0);
		current.add(new CombatAttempt.Frame(tick - current.firstTick, hp, mask, tile.getX(), tile.getY(), tile.getPlane()), tick);
	}

	@Subscribe
	public void onHitsplatApplied(HitsplatApplied event)
	{
		if (!enabled()) return;
		Hitsplat hit = event.getHitsplat();
		Actor actor = event.getActor();
		if (hit == null || actor == null) return;
		Window window = active;
		if (window == null && (!(actor instanceof NPC) || !hit.isMine())) return;
		if (window != null && actor != window.player && actor != window.target) return;
		if (client.getGameState() != GameState.LOGGED_IN) return;
		Player player = client.getLocalPlayer();
		if (player == null) return;
		int amount = hit.getAmount();
		int type = hit.getHitsplatType();
		if (amount < 0 || amount > 65535 || type < 0 || type > 65535) return;
		int tick = client.getTickCount();
		if (window == null && player.getInteracting() == actor) start(player, (NPC) actor, tick, "local_owned_hitsplat");
		if (active == null || !sameScene(active, player, tick)) return;
		boolean onPlayer = actor == player;
		boolean onTarget = actor == active.target && hit.isMine();
		if (!onPlayer && !onTarget) return;
		Window current = currentAt(tick);
		if (current == null) return;
		if (onTarget) current.lastEngaged = tick;
		current.add(new CombatAttempt.Hitsplat(onPlayer ? "player_hitsplat" : "target_owned_hitsplat", tick - current.firstTick,
			amount, type, damageType(type)), tick);
	}

	@Subscribe
	public void onAnimationChanged(AnimationChanged event)
	{
		Window current = active;
		if (current == null || event.getActor() != current.target || !enabled()) return;
		int tick = client.getTickCount();
		if (!sameScene(current, client.getLocalPlayer(), tick)) return;
		int animation = current.target.getAnimation();
		int npcId = current.target.getId();
		if (animation < 0 || npcId < 1 || currentAt(tick) == null) return;
		current.add(new CombatAttempt.NpcAnimation(tick - current.firstTick, npcId, animation,
			current.target.getInteracting() == current.player), tick);
	}

	@Subscribe
	public void onActorDeath(ActorDeath event)
	{
		Window current = active;
		if (current == null || (event.getActor() != current.player && event.getActor() != current.target)) return;
		int tick = client.getTickCount();
		if (enabled() && sameScene(current, client.getLocalPlayer(), tick))
		{
			finish(event.getActor() == current.player ? "player_death_observed" : "target_death_observed", tick);
		}
	}

	@Subscribe
	public void onNpcDespawned(NpcDespawned event)
	{
		if (event.getNpc() == cappedTarget) cappedTarget = null;
		Window current = active;
		if (current == null || event.getNpc() != current.target || !enabled()) return;
		int tick = client.getTickCount();
		if (sameScene(current, client.getLocalPlayer(), tick)) finish("target_despawned", tick);
	}

	@Subscribe
	public void onGameStateChanged(GameStateChanged event)
	{
		GameState state = event.getGameState();
		if (state != GameState.HOPPING && state != GameState.LOGIN_SCREEN && state != GameState.CONNECTION_LOST) return;
		if (enabled() && active != null)
		{
			finish(state == GameState.HOPPING ? "world_changed" : "logged_out", active.lastTick);
		}
		clear();
	}

	public void clear()
	{
		active = null;
		cappedTarget = null;
	}

	private boolean enabled()
	{
		return config.enabled() && config.trackCombatRecorder();
	}

	private static boolean eligible(Player player, NPC npc)
	{
		return npc != null && npc.getId() > 0 && npc.getCombatLevel() > 0 && !npc.isDead()
			&& npc.getWorldView() == player.getWorldView() && player.getWorldView() != null;
	}

	private boolean sameScene(Window window, Player player, int tick)
	{
		return client.getGameState() == GameState.LOGGED_IN && window.player == player
			&& window.view == player.getWorldView() && window.attempt.world == client.getWorld() && tick >= window.lastTick;
	}

	private void start(Player player, NPC target, int tick, String basis)
	{
		if (target == cappedTarget || !eligible(player, target) || !Payloads.isValidWorld(client.getWorld())) return;
		String rsn = Payloads.rsn(client);
		if (rsn == null) return;
		CombatAttempt row = new CombatAttempt();
		Payloads.base(row, client, rsn);
		row.sessionId = sessions.current();
		row.recording.npcId = target.getId();
		row.recording.instanced = player.getWorldView().isInstance();
		int revision = client.getRevision();
		if (revision > 0) row.recording.gameRevision = revision;
		String version = RuneLiteProperties.getVersion();
		if (version != null && !version.isEmpty() && version.length() <= 64) row.recording.runeliteVersion = version;
		row.recording.startBasis = basis;
		active = new Window(row, player, target, tick);
	}

	private Window currentAt(int tick)
	{
		Window current = active;
		if (current != null && (tick - current.firstTick > MAX_TICKS || current.attempt.recording.observations.size() >= MAX_OBSERVATIONS))
		{
			cappedTarget = current.target;
			finish("capture_limit", current.lastTick);
			return null;
		}
		return current;
	}

	private void finish(String reason, int tick)
	{
		Window current = active;
		active = null;
		if (current == null || current.attempt.recording.observations.isEmpty()) return;
		CombatAttempt row = current.attempt;
		row.timestamp = Payloads.isoNow();
		row.recording.durationTicks = Math.min(MAX_TICKS, Math.max(current.lastTick, tick) - current.firstTick);
		row.recording.endReason = reason;
		publish.accept(row);
	}

	private static boolean validTile(WorldPoint p)
	{
		return p.getX() >= 0 && p.getX() <= 32767 && p.getY() >= 0 && p.getY() <= 32767 && p.getPlane() >= 0 && p.getPlane() <= 3;
	}

	private static boolean damageType(int type)
	{
		switch (type)
		{
			case HitsplatID.DAMAGE_ME: case HitsplatID.DAMAGE_OTHER:
			case HitsplatID.DAMAGE_ME_CYAN: case HitsplatID.DAMAGE_OTHER_CYAN:
			case HitsplatID.DAMAGE_ME_ORANGE: case HitsplatID.DAMAGE_OTHER_ORANGE:
			case HitsplatID.DAMAGE_ME_YELLOW: case HitsplatID.DAMAGE_OTHER_YELLOW:
			case HitsplatID.DAMAGE_ME_WHITE: case HitsplatID.DAMAGE_OTHER_WHITE:
			case HitsplatID.DAMAGE_MAX_ME: case HitsplatID.DAMAGE_MAX_ME_CYAN:
			case HitsplatID.DAMAGE_MAX_ME_ORANGE: case HitsplatID.DAMAGE_MAX_ME_YELLOW: case HitsplatID.DAMAGE_MAX_ME_WHITE:
			case HitsplatID.POISON: case HitsplatID.VENOM: case HitsplatID.BLEED: case HitsplatID.BURN:
				return true;
			default:
				return false;
		}
	}

	private static final class Window
	{
		final CombatAttempt attempt;
		final Player player;
		final NPC target;
		final WorldView view;
		final int firstTick;
		int lastTick, lastEngaged, lastFrameTick = -1;

		Window(CombatAttempt attempt, Player player, NPC target, int firstTick)
		{
			this.attempt = attempt;
			this.player = player;
			this.target = target;
			this.view = player.getWorldView();
			this.firstTick = this.lastTick = this.lastEngaged = firstTick;
		}

		void add(CombatAttempt.Observation observation, int tick)
		{
			lastTick = tick;
			attempt.recording.observations.add(observation);
		}
	}
}
