/*
 * Copyright (c) 2026, Corta Labs
 * BSD 2-Clause License. See LICENSE.
 */
package com.cortalabs.osrs.analytics.collector;

import java.io.File;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.List;
import java.util.Map;
import net.runelite.api.Client;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.widgets.Widget;
import net.runelite.client.plugins.Plugin;
import org.junit.Test;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

public class QuestHelperCompatibilityTest
{
	@Test
	public void missingPluginDoesNotLoadAnyQuestHelperClasses()
	{
		assertEquals("missing", new QuestHelperAdapter(null, List::of, p -> false).observe().get("status"));
	}

	@Test
	public void realHubArtifactResolvesInstructionsAndHandlesSelectionLifecycle() throws Exception
	{
		// Optional binary compatibility test, never a project dependency. See TESTING.md.
		String jar = System.getenv("CATHERBY_QH_TEST_JAR");
		assumeTrue("CATHERBY_QH_TEST_JAR not provided", jar != null && !jar.isBlank());
		try (URLClassLoader loader = new URLClassLoader(new URL[]{new File(jar).toURI().toURL()}, getClass().getClassLoader()))
		{
			Class<?> type = loader.loadClass("com.questhelper.QuestHelperPlugin");
			Plugin plugin = (Plugin) type.getConstructor().newInstance();
			boolean[] active = {false};
			int[] scriptOutput = {1};
			int[] progression = {0};
			Widget[] options = {option("Select an Option"), option("Yes."), option("No.")};
			Widget menu = (Widget) Proxy.newProxyInstance(Widget.class.getClassLoader(), new Class<?>[]{Widget.class},
				(p, m, a) -> m.getName().equals("getDynamicChildren") ? options : m.getName().equals("isHidden") ? false : null);
			Client client = (Client) Proxy.newProxyInstance(Client.class.getClassLoader(), new Class<?>[]{Client.class},
				(p, m, a) ->
				{
					switch (m.getName())
					{
						case "getIntStack": return scriptOutput;
						case "getVarbitValue": return progression[0];
						case "getVarpValue": return 0;
						case "getWidget": return a.length == 1 && Integer.valueOf(InterfaceID.Chatmenu.OPTIONS).equals(a[0]) ? menu : null;
						default: return null;
					}
				});
			QuestHelperAdapter adapter = new QuestHelperAdapter(client, () -> List.of(plugin), p -> active[0]);
			assertEquals("disabled", adapter.observe().get("status"));
			active[0] = true;
			assertEquals("incompatible", adapter.observe().get("status")); // missing manager during startup

			Field questManager = field(type, "questManager");
			Object manager = questManager.getType().getConstructor().newInstance();
			questManager.set(plugin, manager);
			Field selection = field(manager.getClass(), "selectedQuest");
			assertEquals("inactive", adapter.observe().get("status"));
			Object sote = helper(loader, client, "SONG_OF_THE_ELVES");
			selection.set(manager, sote);
			Map<?, ?> stages = (Map<?, ?>) call(sote, "getStepList");
			activate(sote, stages.get(0), 0);
			Map<String, Object> first = adapter.observe();
			assertEquals("active", first.get("status"));
			assertEquals("NOT_STARTED", part(first, "helper").get("quest_state"));
			assertEquals(List.of("Talk to Edmond in East Ardougne."), part(first, "step").get("instruction"));
			assertEquals(List.of("Yes."), part(first, "step").get("matching_dialogue_choices"));
			assertEquals(List.of("Yes.", "No."), part(first, "step").get("visible_dialogue_choices"));
			assertEquals("Starting off", firstPanel(first).get("title"));
			assertEquals(2566, part(part(first, "step"), "target").get("x"));
			assertTrue(((List<?>) part(part(first, "step"), "target").get("ids")).size() > 0);
			assertFalse(((List<?>) firstPanel(first).get("requirements")).isEmpty());

			// Same progress value, different resolved branch and actual target. The test
			// sets already-resolved fields on real upstream objects, not client conditions.
			scriptOutput[0] = 0;
			progression[0] = 2;
			Object travel = stages.get(2);
			activate(sote, travel, 2);
			resolve(travel, field(sote.getClass(), "goUpToLathas").get(sote));
			Map<String, Object> upstairs = adapter.observe();
			assertEquals(2, part(upstairs, "helper").get("raw_progress"));
			assertEquals("object", part(part(upstairs, "step"), "target").get("kind"));
			resolve(travel, field(sote.getClass(), "talkToLathas").get(sote));
			Map<String, Object> upstairsNow = adapter.observe();
			assertEquals("npc", part(part(upstairsNow, "step"), "target").get("kind"));
			assertEquals("Starting off", firstPanel(upstairsNow).get("title"));

			resolve(travel, null);
			assertEquals("unresolved_step", adapter.observe().get("status"));
			progression[0] = 100;
			Object puzzle = stages.get(100);
			Object travelWithinPuzzle = field(puzzle.getClass(), "goToF0NW").get(puzzle);
			Object stairs = field(puzzle.getClass(), "goF1ToF0NW").get(puzzle);
			resolve(puzzle, travelWithinPuzzle);
			resolve(travelWithinPuzzle, stairs);
			activate(sote, puzzle, 100);
			Map<String, Object> nested = adapter.observe();
			assertEquals("active", nested.get("status"));
			assertEquals(100, part(nested, "helper").get("raw_progress"));
			assertEquals(2, ((List<?>) part(nested, "step").get("nested_path")).size());
			assertTrue(((List<?>) part(nested, "step").get("instruction")).contains("Go to the bottom floor of the library."));
			assertEquals("object", part(part(nested, "step"), "target").get("kind"));

			Class<?> configType = loader.loadClass("com.questhelper.QuestHelperConfig");
			boolean[] solvePuzzles = {false};
			Object config = Proxy.newProxyInstance(loader, new Class<?>[]{configType}, (proxy, method, args) ->
				method.getName().equals("solvePuzzles") ? solvePuzzles[0] : null);
			sote.getClass().getMethod("setConfig", configType).invoke(sote, config);
			Class<?> helperType = loader.loadClass("com.questhelper.questhelpers.QuestHelper");
			Class<?> stepType = loader.loadClass("com.questhelper.steps.QuestStep");
			Class<?> requirementType = loader.loadClass("com.questhelper.requirements.Requirement");
			Object requirements = Array.newInstance(requirementType, 0);
			Class<?> puzzleWrapperType = loader.loadClass("com.questhelper.steps.PuzzleWrapperStep");
			Object solution = field(sote.getClass(), "talkToLathas").get(sote);
			Object puzzleWrapper = puzzleWrapperType.getConstructor(helperType, stepType, String.class, requirements.getClass())
				.newInstance(sote, solution, "Puzzle hints are disabled.", requirements);
			activate(sote, puzzleWrapper, 100);
			resolve(puzzleWrapper, solution); // stale selected child is not rendered while hints are off
			Map<?, ?> withoutHint = part(adapter.observe(), "step");
			assertNotNull("supported puzzle wrapper", withoutHint);
			assertEquals(List.of("Puzzle hints are disabled."), withoutHint.get("instruction"));
			assertEquals("com.questhelper.steps.PuzzleWrapperStep",
				((Map<?, ?>) ((List<?>) withoutHint.get("nested_path")).get(0)).get("type"));
			solvePuzzles[0] = true;
			assertEquals(upstairsNow.get("status"), adapter.observe().get("status"));
			assertEquals(part(upstairsNow, "step").get("instruction"), part(adapter.observe(), "step").get("instruction"));
			resolve(puzzleWrapper, null);
			assertEquals(withoutHint.get("instruction"), part(adapter.observe(), "step").get("instruction"));

			progression[0] = 186;
			Object finale = stages.get(186);
			activate(sote, finale, 186);
			resolve(finale, field(sote.getClass(), "defeatFragmentOfSeren").get(sote));
			Map<String, Object> combat = adapter.observe();
			assertEquals("active", combat.get("status"));
			assertEquals(List.of("Defeat the Fragment of Seren with magic. Protect from Ranged, and keep your distance."),
				part(combat, "step").get("instruction"));
			assertFalse(((List<?>) part(combat, "step").get("requirements")).isEmpty());

			// Exercise a second real helper, and then a valid selection with no resolved
			// step. The previous instruction must not survive either transition.
			Object sheep = helper(loader, client, "SHEEP_SHEARER");
			selection.set(manager, sheep);
			activate(sheep, ((Map<?, ?>) call(sheep, "getStepList")).get(0), 0);
			Map<String, Object> switched = adapter.observe();
			assertEquals("active", switched.get("status"));
			assertEquals("SHEEP_SHEARER", part(switched, "helper").get("key"));
			scriptOutput[0] = 2;
			activate(sheep, null, 21);
			Map<String, Object> complete = adapter.observe();
			assertEquals("unresolved_step", complete.get("status"));
			assertEquals("FINISHED", part(complete, "helper").get("quest_state"));
			assertNull(complete.get("step"));
			selection.set(manager, null);
			assertEquals("inactive", adapter.observe().get("status"));
			active[0] = false;
			assertEquals("disabled", adapter.observe().get("status"));
		}
	}

	private static Widget option(String text)
	{
		return (Widget) Proxy.newProxyInstance(Widget.class.getClassLoader(), new Class<?>[]{Widget.class},
			(p, m, a) -> m.getName().equals("getText") ? text : m.getName().equals("isHidden") ? false : null);
	}

	private static Object helper(ClassLoader loader, Client client, String key) throws Exception
	{
		Class<?> enumType = loader.loadClass("com.questhelper.questinfo.QuestHelperQuest");
		Object quest = enumType.getField(key).get(null);
		Object helper = call(quest, "getQuestHelper");
		field(helper.getClass(), "client").set(helper, client);
		helper.getClass().getMethod("setQuest", enumType).invoke(helper, quest);
		call(helper, "init");
		return helper;
	}

	private static void activate(Object helper, Object step, int stage) throws Exception
	{
		field(helper.getClass(), "currentStep").set(helper, step);
		field(helper.getClass(), "var").setInt(helper, stage);
	}

	private static void resolve(Object wrapper, Object child) throws Exception
	{
		field(wrapper.getClass(), "currentStep").set(wrapper, child);
		field(wrapper.getClass(), "started").setBoolean(wrapper, true);
	}

	private static Object call(Object obj, String method) throws Exception
	{
		return obj.getClass().getMethod(method).invoke(obj);
	}

	private static Field field(Class<?> type, String name) throws NoSuchFieldException
	{
		for (Class<?> cls = type; cls != null; cls = cls.getSuperclass())
		{
			try
			{
				Field field = cls.getDeclaredField(name);
				field.setAccessible(true);
				return field;
			}
			catch (NoSuchFieldException ignored)
			{
				// Locate a field owned by one of the known upstream base classes.
			}
		}
		throw new NoSuchFieldException(name);
	}

	private static Map<?, ?> part(Map<?, ?> row, String name)
	{
		return (Map<?, ?>) row.get(name);
	}

	private static Map<?, ?> firstPanel(Map<?, ?> row)
	{
		return (Map<?, ?>) ((List<?>) row.get("panels")).get(0);
	}
}
