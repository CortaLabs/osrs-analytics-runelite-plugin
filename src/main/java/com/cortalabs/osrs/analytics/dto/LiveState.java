/*
 * Copyright (c) 2025, Corta Labs
 * BSD 2-Clause License. See LICENSE.
 */
package com.cortalabs.osrs.analytics.dto;

import com.google.gson.annotations.SerializedName;
import java.util.List;
import java.util.Map;

/**
 * Best-effort live player heartbeat carried on {@link BatchPayload#liveState}
 * (vitals, world metadata, rolling non-idle activity windows, and live session
 * tick counters). Nullable fields are left {@code null} so Gson omits them on
 * the wire, matching backend witnessed-or-absent semantics.
 */
public class LiveState
{
	/** Local envelope guard, never serialized. */
	public transient String observedRsn;

	public Integer world;

	@SerializedName("world_types")
	public List<String> worldTypes;

	@SerializedName("session_id")
	public String sessionId;

	@SerializedName("current_activity_bucket")
	public String currentActivityBucket;

	@SerializedName("current_activity_at")
	public String currentActivityAt;

	@SerializedName("recent_activity_5m")
	public Map<String, Integer> recentActivity5m;

	@SerializedName("recent_activity_15m")
	public Map<String, Integer> recentActivity15m;

	@SerializedName("session_active_ticks")
	public Integer sessionActiveTicks;

	@SerializedName("session_idle_ticks")
	public Integer sessionIdleTicks;

	@SerializedName("session_duration_ticks")
	public Integer sessionDurationTicks;

	@SerializedName("hitpoints_current")
	public Integer hitpointsCurrent;

	@SerializedName("hitpoints_base")
	public Integer hitpointsBase;

	@SerializedName("prayer_current")
	public Integer prayerCurrent;

	@SerializedName("prayer_base")
	public Integer prayerBase;

	@SerializedName("run_energy")
	public Integer runEnergy;

	@SerializedName("special_attack_percent")
	public Integer specialAttackPercent;

	public Integer spellbook;
}
