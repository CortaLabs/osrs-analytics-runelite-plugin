/*
 * Copyright (c) 2026, Corta Labs
 * BSD 2-Clause License. See LICENSE.
 */
package com.cortalabs.osrs.analytics.dto;

import com.google.gson.annotations.SerializedName;
import java.util.ArrayList;
import java.util.List;

/** A closed combat window. No live client objects reach the transport. */
public final class CombatAttempt extends PluginPayload
{
	@SerializedName("session_id") public String sessionId;
	public final Recording recording = new Recording();

	public static final class Recording
	{
		@SerializedName("npc_id") public int npcId;
		@SerializedName("start_basis") public String startBasis;
		@SerializedName("end_reason") public String endReason;
		@SerializedName("duration_ticks") public int durationTicks;
		public boolean instanced;
		@SerializedName("game_revision") public Integer gameRevision;
		@SerializedName("runelite_version") public String runeliteVersion;
		public final List<Observation> observations = new ArrayList<>(64);
	}

	public abstract static class Observation
	{
		public final String kind;
		public final int tick;

		Observation(String kind, int tick)
		{
			this.kind = kind;
			this.tick = tick;
		}
	}

	public static final class Frame extends Observation
	{
		public final int hp, x, y, plane;
		@SerializedName("prayer_mask") public final int prayerMask;

		public Frame(int tick, int hp, int prayerMask, int x, int y, int plane)
		{
			super("frame", tick);
			this.hp = hp;
			this.prayerMask = prayerMask;
			this.x = x;
			this.y = y;
			this.plane = plane;
		}
	}

	public static final class Hitsplat extends Observation
	{
		public final int amount;
		@SerializedName("hitsplat_type") public final int hitsplatType;
		@SerializedName("is_damage_type") public final boolean damageType;

		public Hitsplat(String kind, int tick, int amount, int hitsplatType, boolean damageType)
		{
			super(kind, tick);
			this.amount = amount;
			this.hitsplatType = hitsplatType;
			this.damageType = damageType;
		}
	}

	public static final class NpcAnimation extends Observation
	{
		@SerializedName("npc_id") public final int npcId;
		@SerializedName("animation_id") public final int animationId;
		@SerializedName("targets_player") public final boolean targetsPlayer;

		public NpcAnimation(int tick, int npcId, int animationId, boolean targetsPlayer)
		{
			super("npc_animation", tick);
			this.npcId = npcId;
			this.animationId = animationId;
			this.targetsPlayer = targetsPlayer;
		}
	}
}
