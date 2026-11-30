package com.cortalabs.osrs.analytics.collector;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.lang.reflect.Proxy;
import net.runelite.api.Player;
import net.runelite.api.WorldView;
import net.runelite.api.coords.WorldPoint;
import org.junit.Test;

public class PlayerLocationTest
{
	private static final WorldPoint WORLD = new WorldPoint(3086, 3237, 0);

	private static WorldView view(boolean topLevel)
	{
		return (WorldView) Proxy.newProxyInstance(WorldView.class.getClassLoader(), new Class<?>[]{WorldView.class},
			(p, m, a) -> m.getName().equals("isTopLevel") ? topLevel : null);
	}

	private static Player player(WorldView view)
	{
		return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(), new Class<?>[]{Player.class},
			(p, m, a) ->
			{
				switch (m.getName())
				{
					case "getWorldView":
						return view;
					case "getWorldLocation":
						return WORLD;
					default:
						return null; // getLocalLocation: not in a loaded scene
				}
			});
	}

	@Test
	public void nullPlayerHasNoLocation()
	{
		assertNull(Payloads.playerLocation(null, null));
	}

	@Test
	public void withoutALocalPointFallsBackToWorldLocation()
	{
		assertEquals(WORLD, Payloads.playerLocation(null, player(view(true))));
	}

	@Test
	public void subWorldViewKeepsWorldLocation()
	{
		assertEquals(WORLD, Payloads.playerLocation(null, player(view(false))));
	}
}
