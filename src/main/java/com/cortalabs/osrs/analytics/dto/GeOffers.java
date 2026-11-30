/*
 * Copyright (c) 2025, Corta Labs
 * BSD 2-Clause License. See LICENSE.
 */
package com.cortalabs.osrs.analytics.dto;

import com.google.gson.annotations.SerializedName;
import java.util.List;

/**
 * Snapshot of every Grand Exchange slot (Hill 7): open, partially filled,
 * completed-but-uncollected and cancelled offers. Wire contract:
 * {@code catherby.api.schemas.plugin.GeOffers}.
 */
public class GeOffers extends PluginPayload
{
	public List<Slot> slots;

	public static class Slot
	{
		public int slot;
		/** empty | buying | bought | selling | sold | cancelled_buy | cancelled_sell */
		public String state;
		@SerializedName("item_id")
		public int itemId;
		@SerializedName("price_each")
		public long priceEach;
		@SerializedName("total_quantity")
		public int totalQuantity;
		@SerializedName("quantity_filled")
		public int quantityFilled;
		public long spent;
	}
}
