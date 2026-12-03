/*
 * Copyright (c) 2025, Corta Labs
 * BSD 2-Clause License. See LICENSE.
 */
package com.cortalabs.osrs.analytics.dto;

import com.google.gson.annotations.SerializedName;
import java.util.List;

/**
 * Raw farming transmit varbits for the loaded farm (Hill 5, 1.15.0).
 *
 * <p>Mirrors the Catherby backend contract 1:1 ({@code src/catherby/api/schemas/plugin.py ::
 * FarmingObservation}, {@code extra=forbid}). The plugin does NOT decode: the server decodes
 * against its versioned farming catalog (extracted from RuneLite's Time Tracking model), so
 * stored observations stay re-decodable. {@code x/y/plane} place the player inside
 * sub-divided farm regions (Catherby, Falador…).
 */
public class FarmingObservation extends PluginPayload
{
	@SerializedName("region_id")
	public int regionId;

	public Integer x;
	public Integer y;
	public Integer plane;

	public List<Varbit> varbits;

	/** Bird house space varps (1626-1629); only on Fossil Island plane 0, else absent. */
	public List<Varp> varps;

	public static class Varp
	{
		@SerializedName("varp_id")
		public int varpId;

		public int value;

		public Varp(int varpId, int value)
		{
			this.varpId = varpId;
			this.value = value;
		}
	}

	public static class Varbit
	{
		@SerializedName("varbit_id")
		public int varbitId;

		public int value;

		public Varbit(int varbitId, int value)
		{
			this.varbitId = varbitId;
			this.value = value;
		}
	}
}
