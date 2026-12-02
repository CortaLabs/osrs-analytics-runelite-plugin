/*
 * Copyright (c) 2026, Corta Labs
 * BSD 2-Clause License. See LICENSE.
 */
package com.cortalabs.osrs.analytics.collector;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;
import javax.inject.Inject;
import javax.inject.Singleton;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.Client;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.widgets.Widget;
import net.runelite.client.externalplugins.ExternalPluginManager;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginManager;
import net.runelite.client.ui.overlay.components.PanelComponent;
import net.runelite.client.util.Text;

/**
 * Optional, read-only compatibility boundary for Quest Helper 4.18.1's step model.
 * No plugin dependency, shared classpath, event spoofing, rendering or condition checks.
 * Bind through the actual Hub plugin's classloader. A bad shape only stops this observation.
 */
@Slf4j
@Singleton
final class QuestHelperAdapter
{
	private static final String ROOT = "com.questhelper.";
	private static final String PLUGIN = ROOT + "QuestHelperPlugin";
	private final Client client;
	private final Supplier<Collection<Plugin>> installed;
	private final Predicate<Plugin> active;
	private Class<?> boundClass;
	private Bindings bindings;
	private boolean warned;

	@Inject
	QuestHelperAdapter(Client client, PluginManager plugins)
	{
		this(client, plugins::getPlugins, plugins::isPluginActive);
	}

	QuestHelperAdapter(Client client, Supplier<Collection<Plugin>> installed, Predicate<Plugin> active)
	{
		this.client = client;
		this.installed = installed;
		this.active = active;
	}

	Map<String, Object> observe()
	{
		Map<String, Object> revision = new LinkedHashMap<>();
		try
		{
			Plugin plugin = installed.get().stream()
				.filter(p -> PLUGIN.equals(p.getClass().getName())).findFirst().orElse(null);
			if (plugin == null)
			{
				clear();
				return state("missing");
			}
			Class<? extends Plugin> type = plugin.getClass();
			var display = ExternalPluginManager.getDisplayData(type);
			if (display != null && display.getVersion() != null && display.getVersion().length() <= 80)
			{
				revision.put("version", display.getVersion());
			}
			var artifact = ExternalPluginManager.getJarData(type);
			if (artifact != null && artifact.getJarHash() != null && artifact.getJarHash().length() <= 160)
			{
				revision.put("artifact", artifact.getJarHash());
			}
			if (!active.test(plugin))
			{
				clear();
				revision.put("status", "disabled");
				return revision;
			}
			if (boundClass != type)
			{
				clear();
				boundClass = type;
				bindings = new Bindings(type);
			}
			if (bindings != null)
			{
				Map<String, Object> result = bindings.read(plugin, client);
				result.putAll(revision);
				warned = false;
				return result;
			}
		}
		catch (NoSuchFieldException | NoSuchMethodException | ClassNotFoundException | LinkageError ex)
		{
			bindings = null; // don't retry a structurally incompatible class until reload
			warn(ex);
		}
		catch (ReflectiveOperationException | RuntimeException | StackOverflowError ex)
		{
			warn(ex); // a transient helper setup/shutdown race can recover on a later sample
		}
		revision.put("status", "incompatible");
		return revision;
	}

	private void warn(Throwable error)
	{
		if (!warned)
		{
			log.debug("Quest Helper observation unavailable ({})", error.getClass().getSimpleName());
			warned = true;
		}
	}

	void clear()
	{
		bindings = null;
		boundClass = null;
		warned = false;
	}

	static Map<String, Object> state(String status)
	{
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("status", status);
		return out;
	}

	private static final class Bindings
	{
		private final Class<?> pluginType, baseStep, detailed, owner, conditional, detailedOwner, npc, object, item, basic, widgetHighlight;
		private final Method getSelected, getQuestState, getRawProgress, containsStep;
		private final Field conditionalChild, ownerChild, conditionalRequirements, ownerRequirements, stepText;
		private final Field npcId, npcAlternates, objectId, objectAlternates, basicStage, requirementNote;
		private final Field mustBeUnequipped, highlightedWidgetId;
		private final PuzzleRenderer puzzleRenderer;
		private final Map<Class<?>, Map<String, Method>> getters = new HashMap<>();
		private Object panelHelper, panelSidebar, panelLeaf;
		private List<PanelMatch> panelMatches = Collections.emptyList();

		Bindings(Class<?> pluginType) throws ReflectiveOperationException
		{
			this.pluginType = pluginType;
			ClassLoader loader = pluginType.getClassLoader();
			getSelected = pluginType.getMethod("getSelectedQuest");
			Class<?> helper = getSelected.getReturnType();
			Class<?> quest = helper.getMethod("getQuest").getReturnType();
			getQuestState = quest.getMethod("getState", Client.class);
			getRawProgress = quest.getMethod("getVar", Client.class);
			helper.getMethod("getCurrentStep");
			helper.getMethod("getPanels");
			baseStep = type(loader, "steps.QuestStep");
			containsStep = baseStep.getMethod("containsSteps", baseStep, Set.class);
			detailed = type(loader, "steps.DetailedQuestStep");
			owner = type(loader, "steps.OwnerStep");
			conditional = type(loader, "steps.ConditionalStep");
			detailedOwner = type(loader, "steps.DetailedOwnerStep");
			npc = type(loader, "steps.NpcStep");
			object = type(loader, "steps.ObjectStep");
			item = type(loader, "requirements.item.ItemRequirement");
			basic = type(loader, "questhelpers.BasicQuestHelper");
			// The only non-public members used: the already-resolved overlay child and
			// wrapper hints, declared interaction IDs, and the helper's loaded stage.
			conditionalChild = field(conditional, "currentStep");
			ownerChild = field(detailedOwner, "currentStep");
			conditionalRequirements = field(conditional, "requirements");
			ownerRequirements = field(detailedOwner, "requirements");
			stepText = field(baseStep, "text");
			npcId = field(npc, "npcID");
			npcAlternates = field(npc, "alternateNpcIDs");
			objectId = field(object, "objectID");
			objectAlternates = field(object, "alternateObjectIDs");
			basicStage = field(basic, "var");
			requirementNote = field(type(loader, "requirements.AbstractRequirement"), "tooltip");
			mustBeUnequipped = field(item, "mustBeUnequipped");
			widgetHighlight = type(loader, "steps.widget.WidgetHighlight");
			highlightedWidgetId = field(widgetHighlight, "interfaceID");
			puzzleRenderer = PuzzleRenderer.bind(loader, pluginType);
		}

		Map<String, Object> read(Plugin plugin, Client client) throws ReflectiveOperationException
		{
			Object helper = getSelected.invoke(plugin);
			if (helper == null)
			{
				clearPanels(null, null, null);
				return state("inactive");
			}
			Object quest = get(helper, "getQuest");
			Set<String> limitations = new LinkedHashSet<>();
			Map<String, Object> result = state("unresolved_step");
			Map<String, Object> identity = new LinkedHashMap<>();
			identity.put("key", ((Enum<?>) quest).name());
			String name = clip((String) get(quest, "getName"), 256, limitations);
			identity.put("name", name == null ? ((Enum<?>) quest).name() : name);
			identity.put("kind", ((Enum<?>) get(quest, "getQuestType")).name());
			int journalId = (Integer) get(quest, "getId");
			if (journalId >= 0)
			{
				identity.put("journal_id", journalId);
				// Enum overload is read-only (the helper's config overload can write profile state).
				identity.put("quest_state", ((Enum<?>) getQuestState.invoke(quest, client)).name());
			}
			int raw = (Integer) getRawProgress.invoke(quest, client);
			if (raw != -1)
			{
				identity.put("raw_progress", raw);
			}
			result.put("helper", identity);
			Object root = get(helper, "getCurrentStep");
			if (root == null)
			{
				result.put("limitations", Collections.singletonList("helper_has_no_current_step"));
				return result;
			}
			if (basic.isInstance(helper))
			{
				identity.put("helper_stage", basicStage.getInt(helper));
			}
			List<String> additional = new ArrayList<>();
			List<Map<String, Object>> nestedPath = new ArrayList<>();
			List<Object> requirements = new ArrayList<>();
			Object leaf = root;
			int depth = 0;
			while (leaf != null && owner.isInstance(leaf) && depth++ < 24)
			{
				if (puzzleRenderer != null && leaf.getClass() == puzzleRenderer.type)
				{
					Object child = puzzleRenderer.child(leaf, conditionalChild.get(leaf));
					Map<String, Object> level = new LinkedHashMap<>();
					level.put("type", leaf.getClass().getName());
					// This renderer forwards incoming text/requirements unchanged.
					level.put("text", Collections.emptyList());
					addBranchSlots(level, leaf, child);
					nestedPath.add(level);
					leaf = child;
					continue;
				}
				boolean conditionalStep = conditional.isInstance(leaf);
				Class<?> baseOwner = conditionalStep ? conditional : detailedOwner;
				if (!baseOwner.isInstance(leaf) || overlayOwner(leaf) != baseOwner)
				{
					break; // e.g. PuzzleWrapperStep can actually render another step
				}
				List<String> text = new ArrayList<>();
				addLines(text, stepText.get(leaf), limitations);
				addLines(additional, text, limitations);
				Map<String, Object> level = new LinkedHashMap<>();
				level.put("type", leaf.getClass().getName());
				level.put("text", text);
				requirements.addAll(collection((conditionalStep ? conditionalRequirements : ownerRequirements).get(leaf)));
				Object child = (conditionalStep ? conditionalChild : ownerChild).get(leaf);
				if (conditionalStep) addBranchSlots(level, leaf, child);
				nestedPath.add(level);
				leaf = child;
			}
			if (leaf == null || owner.isInstance(leaf) || (overlayOwner(leaf) != baseStep && overlayOwner(leaf) != detailed))
			{
				result.put("limitations", Collections.singletonList("unsupported_or_unresolved_overlay_step"));
				return result;
			}

			List<String> instruction = new ArrayList<>();
			Object overlay = get(leaf, "getOverlayText");
			addLines(instruction, collection(overlay).isEmpty() ? stepText.get(leaf) : overlay, limitations);
			if (instruction.isEmpty())
			{
				if (additional.isEmpty())
				{
					result.put("limitations", Collections.singletonList("active_step_has_no_text"));
					return result;
				}
				instruction.addAll(additional);
				additional.clear();
			}
			Object sidebar = get(root, "getActiveStep");
			Map<String, Object> step = new LinkedHashMap<>();
			step.put("type", leaf.getClass().getName());
			step.put("upstream_id", get(leaf, "getId"));
			step.put("instruction", instruction);
			step.put("additional_text", additional);
			List<String> sidebarText = new ArrayList<>();
			if (sidebar != null)
			{
				addLines(sidebarText, get(sidebar, "getText"), limitations);
			}
			step.put("sidebar_text", sidebarText);
			if (detailed.isInstance(leaf))
			{
				requirements.addAll(0, collection(get(leaf, "getRequirements")));
				step.put("recommended", requirements(get(leaf, "getRecommended"), 32, limitations));
				step.put("target", target(leaf, limitations));
			}
			step.put("requirements", requirements(requirements, 32, limitations));
			if (!nestedPath.isEmpty()) step.put("nested_path", nestedPath);
			addDialogueAndWidgets(step, leaf, client, limitations);
			result.put("step", step);
			result.put("panels", panels(helper, sidebar, leaf, limitations));
			result.put("status", "active");
			result.put("limitations", new ArrayList<>(limitations));
			return result;
		}

		private void addBranchSlots(Map<String, Object> level, Object parent, Object child) throws ReflectiveOperationException
		{
			if (child == null) return;
			int slot = 0;
			List<Integer> matches = new ArrayList<>();
			for (Object candidate : ((Map<?, ?>) get(parent, "getStepsMap")).values())
			{
				if (slot > 2048 || matches.size() >= 16) break;
				if (candidate == child) matches.add(slot);
				slot++;
			}
			if (!matches.isEmpty()) level.put("branch_slots", matches);
		}

		private void addDialogueAndWidgets(Map<String, Object> result, Object leaf, Client client, Set<String> limits)
		{
			try
			{
				Object choiceGroup = get(leaf, "getChoices");
				List<String> declared = new ArrayList<>();
				if (choiceGroup != null)
				{
					for (Object choice : collection(get(choiceGroup, "getChoices")))
					{
						if (choice == null) continue;
						Object literal = get(choice, "getChoice");
						if (literal instanceof String) addLines(declared, Collections.singletonList(literal), limits);
					}
				}
				if (!declared.isEmpty())
				{
					result.put("declared_dialogue_choices", declared);
					// Exactly one allowlisted game dialogue component, never chat, text
					// input or arbitrary contents of an unrelated widget.
					Widget menu = client.getWidget(InterfaceID.Chatmenu.OPTIONS);
					if (menu != null && !menu.isHidden() && menu.getDynamicChildren() != null)
					{
						List<String> visible = new ArrayList<>();
						Widget[] children = menu.getDynamicChildren();
						for (int i = 1; i < children.length; i++) // index 0 is the prompt/title
						{
							Widget option = children[i];
							if (option != null && !option.isHidden() && option.getText() != null)
								addLines(visible, Collections.singletonList(Text.removeTags(option.getText()).trim()), limits);
						}
						List<String> matches = new ArrayList<>();
						for (String option : visible)
						{
							if (declared.stream().map(Text::removeTags).map(String::trim).anyMatch(option::equals))
								matches.add(option);
						}
						if (!matches.isEmpty())
						{
							result.put("visible_dialogue_choices", visible);
							result.put("matching_dialogue_choices", matches);
						}
					}
				}
				List<Map<String, Object>> widgets = new ArrayList<>();
				for (Object highlight : collection(get(leaf, "getWidgetsToHighlight")))
				{
					if (!widgetHighlight.isInstance(highlight) || widgets.size() >= 16) continue;
					int packed = highlightedWidgetId.getInt(highlight);
					if (packed < 0) continue;
					Widget widget = client.getWidget(packed);
					Map<String, Object> target = new LinkedHashMap<>();
					target.put("interface_id", packed);
					target.put("visible", widget != null && !widget.isHidden());
					widgets.add(target); // parent widget availability, not child check or widget text
				}
				if (!widgets.isEmpty()) result.put("widget_targets", widgets);
			}
			catch (ReflectiveOperationException | LinkageError | RuntimeException ex)
			{
				limits.add("dialogue_or_widget_context_unavailable");
			}
		}

		private Class<?> overlayOwner(Object step) throws NoSuchMethodException
		{
			return step.getClass().getMethod("makeOverlayHint", PanelComponent.class, pluginType, List.class, List.class)
				.getDeclaringClass();
		}

		private Map<String, Object> target(Object step, Set<String> limitations) throws ReflectiveOperationException
		{
			Map<String, Object> out = new LinkedHashMap<>();
			boolean isNpc = npc.isInstance(step);
			boolean isObject = object.isInstance(step);
			out.put("kind", isNpc ? "npc" : isObject ? "object" : "tile");
			Object point = get(step, "getDefinedPoint");
			WorldPoint tile = point == null ? null : (WorldPoint) get(point, "getWorldPoint");
			if (tile != null && tile.getX() >= 0 && tile.getX() <= 32767 && tile.getY() >= 0 && tile.getY() <= 32767
				&& tile.getPlane() >= 0 && tile.getPlane() <= 3)
			{
				out.put("x", tile.getX());
				out.put("y", tile.getY());
				out.put("plane", tile.getPlane());
			}
			List<Integer> ids = new ArrayList<>();
			if (isNpc || isObject)
			{
				addId(ids, (isNpc ? npcId : objectId).getInt(step), limitations);
				for (Object alt : collection((isNpc ? npcAlternates : objectAlternates).get(step)))
				{
					addId(ids, alt, limitations);
				}
			}
			if (ids.isEmpty() && !out.containsKey("x"))
			{
				return null;
			}
			out.put("ids", ids);
			return out;
		}

		private List<Map<String, Object>> requirements(Object values, int limit, Set<String> limitations)
			throws ReflectiveOperationException
		{
			List<Map<String, Object>> out = new ArrayList<>();
			Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
			for (Object req : collection(values))
			{
				if (req == null || !seen.add(req))
				{
					continue;
				}
				if (out.size() == limit)
				{
					limitations.add("requirements_truncated");
					break;
				}
				Map<String, Object> row = new LinkedHashMap<>();
				boolean isItem = item.isInstance(req);
				String type = clip(req.getClass().getSimpleName(), 192, limitations);
				if (type == null)
				{
					type = "unknown_requirement";
				}
				String name = clip((String) get(req, isItem ? "getName" : "getDisplayText"), 256, limitations);
				row.put("type", type);
				row.put("name", name == null ? type : name);
				if (isItem)
				{
					row.put("conditional_visibility", get(req, "getConditionToHide") != null);
					// ItemRequirement.getTooltip() checks the player’s holdings. Only the declared note belongs here.
					row.put("note", clip((String) requirementNote.get(req), 512, limitations));
				}
				// ItemRequirements, NoItemRequirement and other special subclasses don't
				// necessarily interpret an ID list as interchangeable positive alternatives.
				if (req.getClass() == item)
				{
					List<Integer> ids = new ArrayList<>();
					for (Object id : collection(get(req, "getAllIds")))
					{
						addId(ids, id, limitations);
					}
					row.put("item_ids", ids);
					row.put("must_be_equipped", get(req, "mustBeEquipped"));
					row.put("must_be_unequipped", mustBeUnequipped.getBoolean(req));
					row.put("charged", get(req, "isChargedItem"));
					row.put("consumed", get(req, "isConsumedItem"));
					int quantity = (Integer) get(req, "getQuantity");
					if (quantity > 0)
					{
						row.put("quantity", quantity);
					}
				}
				else
				{
					limitations.add("special_requirements_are_descriptive_only");
				}
				out.add(row);
			}
			return out;
		}

		private List<Map<String, Object>> panels(Object helper, Object sidebar, Object leaf, Set<String> limitations)
			throws ReflectiveOperationException
		{
			if (panelHelper != helper || panelSidebar != sidebar || panelLeaf != leaf)
			{
				clearPanels(helper, sidebar, leaf);
				List<PanelMatch> matches = new ArrayList<>();
				int index = 0;
				for (Object panel : collection(get(helper, "getPanels")))
				{
					if (index > 1024)
					{
						break;
					}
					int ordinal = index++;
					if (panel == null || clip((String) get(panel, "getHeader"), 256, limitations) == null)
					{
						continue;
					}
					for (Object step : collection(get(panel, "getSteps")))
					{
						if (step == null)
						{
							continue;
						}
						boolean sidebarMatch = sidebar != null && (step == sidebar
							|| Boolean.TRUE.equals(containsStep.invoke(step, sidebar, new HashSet<>())));
						if (sidebarMatch || step == leaf || Boolean.TRUE.equals(containsStep.invoke(step, leaf, new HashSet<>())))
						{
							matches.add(new PanelMatch(ordinal, panel, step, sidebarMatch));
							break;
						}
					}
					if (matches.size() > 4)
					{
						break;
					}
				}
				panelMatches = matches;
			}
			List<Map<String, Object>> out = new ArrayList<>();
			if (panelMatches.size() > 4)
			{
				limitations.add("panel_candidates_truncated");
			}
			for (PanelMatch match : panelMatches.subList(0, Math.min(4, panelMatches.size())))
			{
				Map<String, Object> row = new LinkedHashMap<>();
				row.put("index", match.index);
				row.put("title", clip((String) get(match.panel, "getHeader"), 256, limitations));
				row.put("match", match.sidebarMatch ? "sidebar_step" : "resolved_step");
				row.put("conditional_visibility", get(match.panel, "getHideCondition") != null
					|| get(match.step, "getConditionToHide") != null);
				row.put("requirements", requirements(get(match.panel, "getRequirements"), 16, limitations));
				row.put("recommended", requirements(get(match.panel, "getRecommended"), 16, limitations));
				out.add(row);
			}
			return out;
		}

		private void clearPanels(Object helper, Object sidebar, Object leaf)
		{
			panelHelper = helper;
			panelSidebar = sidebar;
			panelLeaf = leaf;
			panelMatches = Collections.emptyList();
		}

		private Object get(Object obj, String name) throws ReflectiveOperationException
		{
			Map<String, Method> methods = getters.computeIfAbsent(obj.getClass(), key -> new HashMap<>());
			Method method = methods.get(name);
			if (method == null)
			{
				method = obj.getClass().getMethod(name);
				methods.put(name, method);
			}
			return method.invoke(obj);
		}
	}

	/** The exact upstream PuzzleWrapperStep renderer; other custom renderers stay unsupported. */
	private static final class PuzzleRenderer
	{
		private final Class<?> type;
		private final Field config, withoutSolution;
		private final Method solvePuzzles;

		private PuzzleRenderer(Class<?> type, Field config, Field withoutSolution, Method solvePuzzles)
		{
			this.type = type;
			this.config = config;
			this.withoutSolution = withoutSolution;
			this.solvePuzzles = solvePuzzles;
		}

		static PuzzleRenderer bind(ClassLoader loader, Class<?> pluginType)
		{
			try
			{
				Class<?> wrapper = type(loader, "steps.PuzzleWrapperStep");
				wrapper.getDeclaredMethod("makeOverlayHint", PanelComponent.class, pluginType, List.class, List.class);
				Field config = field(wrapper, "questHelperConfig");
				return new PuzzleRenderer(wrapper, config, field(wrapper, "noSolvingStep"), config.getType().getMethod("solvePuzzles"));
			}
			catch (ReflectiveOperationException | RuntimeException | LinkageError unsupported)
			{
				return null; // this optional renderer must not disable the rest of the adapter
			}
		}

		Object child(Object wrapper, Object selected) throws ReflectiveOperationException
		{
			if (selected == null) return withoutSolution.get(wrapper);
			Object settings = config.get(wrapper);
			if (settings == null) return null;
			return Boolean.TRUE.equals(solvePuzzles.invoke(settings)) ? selected : withoutSolution.get(wrapper);
		}
	}

	private static final class PanelMatch
	{
		private final int index;
		private final Object panel, step;
		private final boolean sidebarMatch;

		PanelMatch(int index, Object panel, Object step, boolean sidebarMatch)
		{
			this.index = index;
			this.panel = panel;
			this.step = step;
			this.sidebarMatch = sidebarMatch;
		}
	}

	private static Class<?> type(ClassLoader loader, String name) throws ClassNotFoundException
	{
		return Class.forName(ROOT + name, false, loader);
	}

	private static Field field(Class<?> cls, String name) throws NoSuchFieldException
	{
		Field field = cls.getDeclaredField(name);
		field.setAccessible(true);
		return field;
	}

	private static Collection<?> collection(Object value)
	{
		return value == null ? Collections.emptyList() : (Collection<?>) value;
	}

	private static String clip(String text, int limit, Set<String> limitations)
	{
		if (text == null || text.isBlank())
		{
			return null;
		}
		if (text.length() > limit)
		{
			limitations.add("text_truncated");
			return text.substring(0, limit - (Character.isHighSurrogate(text.charAt(limit - 1)) ? 1 : 0));
		}
		return text;
	}

	private static void addLines(List<String> out, Object value, Set<String> limitations)
	{
		for (Object line : collection(value))
		{
			String text = clip((String) line, 2048, limitations);
			if (text != null)
			{
				if (out.size() == 16)
				{
					limitations.add("text_truncated");
					return;
				}
				out.add(text);
			}
		}
	}

	private static void addId(List<Integer> ids, Object value, Set<String> limitations)
	{
		if (value instanceof Integer && (Integer) value > 0 && !ids.contains(value))
		{
			if (ids.size() == 32)
			{
				limitations.add("id_list_truncated");
			}
			else
			{
				ids.add((Integer) value);
			}
		}
	}
}
