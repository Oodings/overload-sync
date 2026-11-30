package com.overloadsync;

import com.google.inject.Provides;
import java.util.Arrays;
import javax.inject.Inject;
import net.runelite.api.ChatMessageType;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.MenuEntry;
import net.runelite.api.Player;
import net.runelite.api.Skill;
import net.runelite.api.events.ActorDeath;
import net.runelite.api.events.ChatMessage;
import net.runelite.api.events.ClientTick;
import net.runelite.api.events.GameStateChanged;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.MenuOpened;
import net.runelite.api.events.MenuOptionClicked;
import net.runelite.api.events.StatChanged;
import net.runelite.api.events.VarbitChanged;
import net.runelite.api.gameval.VarbitID;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.chat.ChatMessageManager;
import net.runelite.client.chat.QueuedMessage;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;
import net.runelite.client.ui.overlay.OverlayManager;
import net.runelite.client.util.Text;

@PluginDescriptor(
	name = "Overload Sync",
	description = "Tick countdowns on Chambers of Xeric overloads and brews: line your sip up with the stat decay clock and brew just before each re-boost",
	tags = {"cox", "raids", "chambers", "overload", "brew", "xeric", "boost", "tick"}
)
public class OverloadSyncPlugin extends Plugin
{
	/** The combat stats that boosts decay on. */
	private static final Skill[] DECAY_SKILLS = {Skill.ATTACK, Skill.STRENGTH, Skill.DEFENCE, Skill.RANGED, Skill.MAGIC};

	@Inject
	private Client client;

	@Inject
	private ClientThread clientThread;

	@Inject
	private OverlayManager overlayManager;

	@Inject
	private OverloadSyncOverlay overlay;

	@Inject
	private OverloadSyncConfig config;

	@Inject
	private ChatMessageManager chatMessageManager;

	@Inject
	private PerfectSound sound;

	private final OverloadClock clock = new OverloadClock();

	private final HealCheck healCheck = new HealCheck();

	/** Last boosted level of each decay skill, or -1 if not read yet. */
	private final int[] lastLevels = new int[DECAY_SKILLS.length];

	/** True from logging in until the first game tick: varbits sent then are the current state, not a sip. */
	private boolean freshLogin;

	/** A prayer enhance lasts about 290 seconds; if the worn-off message is missed, assume it ended after this. */
	static final int PRAYER_ENHANCE_MAX_TICKS = 500;

	/** Tick the current prayer enhance is assumed to end by, or -1 if none is running. */
	private int prayerEnhanceUntilTick = -1;

	/** True while the right-click menu is open, so a pick from it is never blocked. */
	private boolean menuOpen;

	OverloadClock getClock()
	{
		return clock;
	}

	boolean isPrayerEnhanceActive()
	{
		return prayerEnhanceUntilTick != -1 && client.getTickCount() < prayerEnhanceUntilTick;
	}

	/**
	 * Click timing adjust for chained overloads. With "Keep the 50 HP heal" on, the cue is one tick later: a sip on
	 * the exact tick the effect wears off cancels the heal, so the click goes in on the tick after (stats sit one
	 * level down for that one tick).
	 */
	int chainAdjust()
	{
		return config.clickAdjust() + (config.keepHeal() ? 1 : 0);
	}

	/**
	 * Whether a left-click on this potion should be held back right now: an overload until the tick to click the
	 * next one, a prayer enhance until its effect has worn off.
	 */
	boolean isBlocked(int itemId)
	{
		if (OverloadSyncOverlay.OVERLOADS.contains(itemId))
		{
			return config.blockOverload() && clock.isChainKnown(client.getTickCount())
				&& clock.ticksToChainClick(client.getTickCount(), chainAdjust()) > 0;
		}
		if (OverloadSyncOverlay.PRAYER_ENHANCES.contains(itemId))
		{
			return config.blockPrayerEnhance() && isPrayerEnhanceActive();
		}
		return false;
	}

	@Provides
	OverloadSyncConfig provideConfig(ConfigManager configManager)
	{
		return configManager.getConfig(OverloadSyncConfig.class);
	}

	@Override
	protected void startUp()
	{
		// Another plugin (such as Clean Screenshots) may stop this one for a moment and start it again. If that was
		// only a moment ago in the same game session, keep what has been learned instead of starting from scratch.
		boolean resume = stoppedAtMs != 0
			&& System.currentTimeMillis() - stoppedAtMs < RESUME_KEEP_MS
			&& stoppedTick != -1
			&& client.getGameState() == GameState.LOGGED_IN
			&& client.getTickCount() - stoppedTick >= 0
			&& client.getTickCount() - stoppedTick <= RESUME_KEEP_TICKS;
		stoppedAtMs = 0;

		sound.warmUp();
		freshLogin = false;
		if (!resume)
		{
			clock.reset();
			healCheck.reset();
			Arrays.fill(lastLevels, -1);
			prayerEnhanceUntilTick = -1;
		}
		overlayManager.add(overlay);
		clientThread.invokeLater(() ->
		{
			if (client.getGameState() == GameState.LOGGED_IN)
			{
				readLevels();
				int value = client.getVarbitValue(VarbitID.RAIDS_OVERLOAD_TIMER);
				if (resume)
				{
					clock.resync(value, client.getTickCount());
					healCheck.reset();
					healCheck.onTimer(value, client.getTickCount(), false);
				}
				else
				{
					clock.onOverloadAlreadyActive(value);
				}
			}
		});
	}

	/** A stop and start within this long (and this many game ticks) keeps the learned timing. */
	private static final long RESUME_KEEP_MS = 60_000;
	private static final int RESUME_KEEP_TICKS = 100;

	private long stoppedAtMs;
	private int stoppedTick = -1;

	@Override
	protected void shutDown()
	{
		overlayManager.remove(overlay);
		stoppedAtMs = System.currentTimeMillis();
		stoppedTick = client.getGameState() == GameState.LOGGED_IN ? client.getTickCount() : -1;
		sound.close();
	}

	@Subscribe
	public void onGameStateChanged(GameStateChanged event)
	{
		GameState state = event.getGameState();
		if (state == GameState.LOGIN_SCREEN || state == GameState.HOPPING || state == GameState.LOGGING_IN)
		{
			// The decay clock restarts when you log in, so anything known before is stale.
			clock.reset();
			healCheck.reset();
			Arrays.fill(lastLevels, -1);
			freshLogin = true;
			prayerEnhanceUntilTick = -1;
		}
	}

	@Subscribe
	public void onGameTick(GameTick event)
	{
		if (freshLogin)
		{
			freshLogin = false;
			readLevels();
		}

		int tick = client.getTickCount();
		healCheck.onTick(tick, client.getBoostedSkillLevel(Skill.HITPOINTS));
		String verdict = healCheck.poll(tick, client.getRealSkillLevel(Skill.HITPOINTS));
		if (verdict != null && config.healCheck())
		{
			chat(verdict);
		}
		// The overlay is drawn after the count goes up, so the number it shows is one ahead of this event's count.
		countdownSounds(tick + 1);
	}

	/** The countdown beeps start this many ticks before the click, whatever the Countdown window setting. */
	private static final int BEEP_FROM = 6;

	/** Beeps on the countdown to the chained click: 6, 4, 2 low, then a longer high one on the 0. */
	private void countdownSounds(int shownTick)
	{
		if (!config.countdownBeeps() || !config.showChainCue() || !clock.isChainKnown(shownTick))
		{
			return;
		}
		int toClick = clock.ticksToChainClick(shownTick, chainAdjust());
		if (toClick == 0)
		{
			sound.go(config.alertVolume());
		}
		else if (toClick > 0 && toClick <= BEEP_FROM && toClick % 2 == 0)
		{
			sound.beep(config.alertVolume());
		}
	}

	@Subscribe
	public void onChatMessage(ChatMessage event)
	{
		if (event.getType() != ChatMessageType.GAMEMESSAGE && event.getType() != ChatMessageType.SPAM)
		{
			return;
		}
		String message = Text.removeTags(event.getMessage());
		String lower = message.toLowerCase();
		if (lower.contains("overload") && (lower.contains("almost run out") || lower.contains("about to run out"))
			&& config.expiryWarning())
		{
			sound.warning(config.alertVolume());
		}
		if (lower.contains("prayer enhance"))
		{
			if (lower.startsWith("you drink"))
			{
				prayerEnhanceUntilTick = client.getTickCount() + PRAYER_ENHANCE_MAX_TICKS;
			}
			else if (lower.contains("worn off"))
			{
				prayerEnhanceUntilTick = -1;
			}
		}
		else if (lower.startsWith("you drink") && (lower.contains("xeric's aid") || lower.contains("saradomin brew")))
		{
			onBrewDrunk();
		}
	}

	@Subscribe
	public void onMenuOpened(MenuOpened event)
	{
		menuOpen = true;
	}

	@Subscribe
	public void onClientTick(ClientTick event)
	{
		if (!client.isMenuOpen())
		{
			menuOpen = false;
		}
	}

	@Subscribe
	public void onMenuOptionClicked(MenuOptionClicked event)
	{
		boolean fromRightClickMenu = menuOpen;
		menuOpen = false;
		if (fromRightClickMenu)
		{
			return; // "Drink" picked from the right-click menu always works
		}

		MenuEntry entry = event.getMenuEntry();
		if ("Drink".equalsIgnoreCase(Text.removeTags(entry.getOption()).trim()) && isBlocked(entry.getItemId()))
		{
			event.consume();
		}
	}

	@Subscribe
	public void onActorDeath(ActorDeath event)
	{
		Player local = client.getLocalPlayer();
		if (local != null && event.getActor() == local)
		{
			prayerEnhanceUntilTick = -1; // a prayer enhance ends on death
		}
	}

	@Subscribe
	public void onVarbitChanged(VarbitChanged event)
	{
		if (event.getVarbitId() == VarbitID.RAIDS_CLIENT_INDUNGEON)
		{
			if (event.getValue() == 0)
			{
				prayerEnhanceUntilTick = -1; // leaving a raid ends the effect
			}
			return;
		}
		if (event.getVarbitId() != VarbitID.RAIDS_OVERLOAD_TIMER)
		{
			return;
		}

		int value = event.getValue();
		if (freshLogin)
		{
			clock.onOverloadAlreadyActive(value);
			healCheck.onTimer(value, client.getTickCount(), false);
			return;
		}

		boolean sip = clock.onOverloadVarbit(value, client.getTickCount());
		healCheck.onTimer(value, client.getTickCount(), sip);
		if (sip)
		{
			reportSip();
		}
	}

	@Subscribe
	public void onStatChanged(StatChanged event)
	{
		int index = Arrays.asList(DECAY_SKILLS).indexOf(event.getSkill());
		if (index < 0)
		{
			return;
		}

		int last = lastLevels[index];
		int current = event.getBoostedLevel();
		lastLevels[index] = current;

		// A boosted stat dropping by exactly 1, without going below its real level, is the decay clock.
		// Brews and an overload wearing off drop by more than 1.
		if (last != -1 && current == last - 1 && current >= event.getLevel() && !freshLogin)
		{
			boolean first = !clock.isDecayKnown();
			clock.onDecay(client.getTickCount());
			if (first && config.sipFeedback())
			{
				int down = clock.ticksDownPerDecay();
				if (down == -1)
				{
					chat("Decay clock found: your overloads now count down to a perfectly timed sip.");
				}
				else if (down == 0)
				{
					chat("Decay clock found: your current overload is already perfectly timed.");
				}
				else
				{
					chat("Decay clock found: " + describeOffset(down) + " Chain-potting keeps this timing"
						+ " for the rest of the raid.");
				}
			}
		}
	}

	private void readLevels()
	{
		for (int i = 0; i < DECAY_SKILLS.length; i++)
		{
			lastLevels[i] = client.getBoostedSkillLevel(DECAY_SKILLS[i]);
		}
	}

	/** Plain-words version of how far a sip is from perfect (down = ticks after the decay that it re-boosts). */
	private static String describeOffset(int down)
	{
		if (down <= OverloadClock.REBOOST_TICKS / 2)
		{
			String hint = down <= 2 ? " If you clicked on the green cue, set Click timing adjust to -" + down + "." : "";
			return "your overload re-boosts " + down + (down == 1 ? " tick" : " ticks") + " after each decay, so stats"
				+ " dip a level for " + down + (down == 1 ? " tick" : " ticks") + " each time." + hint;
		}
		int early = OverloadClock.REBOOST_TICKS - down;
		String hint = early <= 2 ? " If you clicked on the green cue, set Click timing adjust to +" + early + "." : "";
		return "your overload is " + early + (early == 1 ? " tick" : " ticks") + " early: each re-boost lands just"
			+ " before a decay, so stats dip a level for " + down + " ticks each time." + hint;
	}

	private void reportSip()
	{
		int down = clock.ticksDownPerDecay();
		if (down == -1)
		{
			sipChat("Overload drunk before the decay clock was seen, so it could not be lined up. A boosted combat"
				+ " stat dropping by 1 (e.g. Defence after a Xeric's aid) sets the clock.");
		}
		else if (down == 0)
		{
			sipChat("Perfect overload timing: every re-boost lands on a decay tick, so your stats never dip a level.");
			ding();
		}
		else if (config.keepHeal() && clock.wasLastSipChained())
		{
			sipChat("Chained a tick after the last overload wore off, so you keep the 50 HP heal. Your re-boosts now land "
				+ down + (down == 1 ? " tick" : " ticks") + " after each decay, so stats dip a level for that long each time.");
		}
		else
		{
			sipChat("Overload not perfect: " + describeOffset(down));
		}
	}

	/** The chat line after a sip, unless sip feedback is off (the ding has its own setting). */
	private void sipChat(String message)
	{
		if (config.sipFeedback())
		{
			chat(message);
		}
	}

	/** A brew or Xeric's aid was drunk. Perfect when it lands on the re-boost game tick (clicked on the 0). */
	private void onBrewDrunk()
	{
		if (!clock.isOverloadTimingKnown())
		{
			return;
		}
		// Clicked on the 0, carried out on the re-boost game tick: the re-boost is either just counted (25 away) or
		// about to be (0 away) when this message arrives.
		if (clock.ticksToReboost(client.getTickCount()) % OverloadClock.REBOOST_TICKS == 0)
		{
			if (config.brewFeedback())
			{
				chat("Perfect brew timing: drunk on the re-boost, so the heal lands with your stats back at full boost.");
			}
			ding();
		}
	}

	private void ding()
	{
		if (config.perfectSound())
		{
			sound.ding(config.soundVolume());
		}
	}

	private void chat(String message)
	{
		chatMessageManager.queue(QueuedMessage.builder()
			.type(ChatMessageType.CONSOLE)
			.runeLiteFormattedMessage("Overload Sync: " + message)
			.build());
	}
}
