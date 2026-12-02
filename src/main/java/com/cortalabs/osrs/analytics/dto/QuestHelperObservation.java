/*
 * Copyright (c) 2026, Corta Labs
 * BSD 2-Clause License. See LICENSE.
 */
package com.cortalabs.osrs.analytics.dto;

import com.google.gson.annotations.SerializedName;
import java.util.Map;

/** Detached client-thread observation. Contains no RuneLite or Quest Helper objects. */
public final class QuestHelperObservation extends PluginPayload
{
	@SerializedName("session_id")
	public String sessionId;

	public Map<String, Object> context;
}
