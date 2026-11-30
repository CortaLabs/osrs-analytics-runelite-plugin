/*
 * Copyright (c) 2025, Corta Labs
 * BSD 2-Clause License. See LICENSE.
 */
package com.cortalabs.osrs.analytics.dto;

import com.google.gson.annotations.SerializedName;
import java.util.List;

/**
 * An extended-storage report: containers beyond bank / worn / inventory (1.14.0).
 *
 * <p>Mirrors the Catherby backend contract 1:1 ({@code src/catherby/api/schemas/plugin.py ::
 * StorageReport}, {@code extra=forbid}). {@code timestamp} (base) is when the plugin
 * received the report; each container's {@code last_updated} is the SOURCE's own
 * observation time (null when the source never timestamped it).
 *
 * <p>{@code report_scope = complete_nonempty}: the source listed every enabled
 * non-empty storage it tracks, so an unlisted container is "omitted", never
 * "confirmed empty". {@code partial}: unlisted containers are simply unobserved.
 */
public class StorageReport extends PluginPayload
{
	/** {@code dwms} (Dude, Where's My Stuff bridge) or {@code native}. */
	public String source;

	@SerializedName("source_protocol_version")
	public Integer sourceProtocolVersion;

	/** {@code complete_nonempty} or {@code partial}. */
	@SerializedName("report_scope")
	public String reportScope;

	public List<Container> containers;

	public static class Container
	{
		/** Source category (DWMS storage-manager config key, e.g. {@code poh}, {@code stash}). */
		public String category;

		/** Stable identity within (source, category); repeated names get a {@code #n} suffix. */
		public String key;

		/** Display name as the source reports it. */
		public String name;

		/** Source observation time as ISO-8601 UTC, or null (Gson omits) when unknown. */
		@SerializedName("last_updated")
		public String lastUpdated;

		/** {@code personal} or {@code group_shared}. */
		@SerializedName("ownership_scope")
		public String ownershipScope;

		public List<Item> items;
	}

	public static class Item
	{
		@SerializedName("item_id")
		public int itemId;

		public long quantity;
	}
}
