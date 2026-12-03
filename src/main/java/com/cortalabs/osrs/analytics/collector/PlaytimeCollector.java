package com.cortalabs.osrs.analytics.collector;

import com.cortalabs.osrs.analytics.AnalyticsConfig;
import com.cortalabs.osrs.analytics.dto.SignalEvent;
import com.cortalabs.osrs.analytics.transport.AnalyticsClient;
import com.cortalabs.osrs.analytics.transport.EventCategory;
import javax.inject.Inject;
import javax.inject.Singleton;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.VarClientIntChanged;
import net.runelite.client.eventbus.Subscribe;

/**
 * Total time played (1.13.0), as the game itself reports it.
 *
 * <p>VarClient {@code ACCOUNT_SUMMARY_PLAYTIME} (526) holds the account's total
 * playtime in minutes. The server transmits it to draw the Character Summary side
 * panel (clientscript {@code summary_sidepanel_age_transmit}); it is a point-in-time
 * value, not a live counter. Each distinct value is emitted once per account as a
 * {@code playtime} signal (value = minutes) so the server keeps an append-only,
 * honestly-timestamped history. Zero means "not transmitted yet" and is never sent.
 */
@Singleton
public class PlaytimeCollector
{
	static final int VARC_ACCOUNT_SUMMARY_PLAYTIME = 526;

	private final Client client;
	private final AnalyticsClient analytics;
	private final AnalyticsConfig config;
	private final PlaytimeDedup dedup = new PlaytimeDedup();

	@Inject
	public PlaytimeCollector(Client client, AnalyticsClient analytics, AnalyticsConfig config)
	{
		this.client = client;
		this.analytics = analytics;
		this.config = config;
	}

	@Subscribe
	public void onVarClientIntChanged(VarClientIntChanged event)
	{
		if (event.getIndex() == VARC_ACCOUNT_SUMMARY_PLAYTIME)
		{
			capture();
		}
	}

	/** Catch a value transmitted before this plugin started (cheap: one varc read per tick until sent). */
	@Subscribe
	public void onGameTick(GameTick tick)
	{
		if (!dedup.sentForCurrentAccount(client.getAccountHash()))
		{
			capture();
		}
	}

	private void capture()
	{
		if (!config.enabled() || !config.trackSignalEvents() || client.getGameState() != GameState.LOGGED_IN)
		{
			return;
		}
		String rsn = Payloads.rsn(client);
		if (rsn == null)
		{
			return;
		}
		int minutes = client.getVarcIntValue(VARC_ACCOUNT_SUMMARY_PLAYTIME);
		if (!dedup.offer(client.getAccountHash(), minutes))
		{
			return;
		}
		SignalEvent payload = new SignalEvent();
		Payloads.base(payload, client, rsn);
		payload.signalType = SignalEvent.SignalType.PLAYTIME;
		payload.subject = "account_summary";
		payload.value = minutes;
		analytics.enqueue(EventCategory.SIGNAL_EVENT, payload);
	}

	/** Per-account change detector; pure so it is testable without a client. */
	static final class PlaytimeDedup
	{
		private long account = AccountKeyedDeltaGuard.NO_ACCOUNT;
		private int lastMinutes;

		/** True when {@code minutes} is a new, positive value for this account. */
		boolean offer(long accountHash, int minutes)
		{
			if (accountHash != account)
			{
				account = accountHash;
				lastMinutes = 0;
			}
			if (minutes <= 0 || minutes == lastMinutes)
			{
				return false;
			}
			lastMinutes = minutes;
			return true;
		}

		boolean sentForCurrentAccount(long accountHash)
		{
			return accountHash == account && lastMinutes > 0;
		}
	}
}
