package com.overloadsync;

/**
 * Works out, after a chained overload sip, whether the 50 hitpoint heal that an overload gives when it wears off
 * was received. A sip that lands before the overload expires resets it, so the heal may never come.
 */
final class HealCheck
{
	/** Ticks of hitpoint history kept either side of a sip. */
	static final int BEFORE = 3;
	static final int AFTER = 2;

	/** The smallest single-tick rise that counts as the overload heal (food and brews heal far less). */
	static final int MIN_HEAL = 40;

	private static final int KEEP = 12;

	private final int[] histTick = new int[KEEP];
	private final int[] histHp = new int[KEEP];
	private final int[] histDelta = new int[KEEP];
	private int histCount;
	private int lastHp = -1;

	private int lastTimer;
	private int zeroTick = -1;

	private int sipTick = -1;
	private int sipPrevTimer;
	private int sipTicksSinceZero = -1;

	void reset()
	{
		histCount = 0;
		lastHp = -1;
		lastTimer = 0;
		zeroTick = -1;
		sipTick = -1;
	}

	/** Every game tick, with the player's current hitpoints. */
	void onTick(int tick, int hp)
	{
		int delta = lastHp == -1 ? 0 : hp - lastHp;
		int before = lastHp == -1 ? hp : lastHp;
		lastHp = hp;
		if (histCount == KEEP)
		{
			System.arraycopy(histTick, 1, histTick, 0, KEEP - 1);
			System.arraycopy(histHp, 1, histHp, 0, KEEP - 1);
			System.arraycopy(histDelta, 1, histDelta, 0, KEEP - 1);
			histCount--;
		}
		histTick[histCount] = tick;
		histHp[histCount] = before;
		histDelta[histCount] = delta;
		histCount++;
	}

	/** Every overload timer change; sip is true when it was a fresh sip. */
	void onTimer(int value, int tick, boolean sip)
	{
		if (sip)
		{
			boolean chained = lastTimer > 0 || (zeroTick != -1 && tick - zeroTick <= BEFORE);
			if (chained)
			{
				sipTick = tick;
				sipPrevTimer = lastTimer;
				sipTicksSinceZero = lastTimer > 0 || zeroTick == -1 ? -1 : tick - zeroTick;
			}
		}
		if (value <= 0 && lastTimer > 0)
		{
			zeroTick = tick;
		}
		lastTimer = value;
	}

	/** Returns the verdict once enough ticks have passed after a chained sip, otherwise null. */
	String poll(int tick, int maxHp)
	{
		if (sipTick == -1 || tick < sipTick + AFTER)
		{
			return null;
		}
		int sip = sipTick;
		sipTick = -1;

		int startHp = -1;
		int healOffset = Integer.MIN_VALUE;
		int healSize = 0;
		for (int i = 0; i < histCount; i++)
		{
			int t = histTick[i];
			if (t < sip - BEFORE || t > sip + AFTER)
			{
				continue;
			}
			if (startHp == -1)
			{
				startHp = histHp[i];
			}
			if (histDelta[i] >= MIN_HEAL && healOffset == Integer.MIN_VALUE)
			{
				healOffset = t - sip;
				healSize = histDelta[i];
			}
		}

		String timing = sipTicksSinceZero >= 0
			? "the timer had hit 0 " + plural(sipTicksSinceZero) + " before your sip"
			: "the timer was still running (" + sipPrevTimer + " left) at your sip";

		if (healOffset != Integer.MIN_VALUE)
		{
			String when = healOffset == 0 ? "on the same tick as your sip"
				: plural(-healOffset) + " before your sip";
			if (healOffset > 0)
			{
				when = plural(healOffset) + " after your sip";
			}
			return "Heal check: you got the heal (+" + healSize + " HP, " + when + "); " + timing + ".";
		}
		if (startHp == -1 || startHp > maxHp - MIN_HEAL)
		{
			return "Heal check: could not tell, because your HP was too high to show a heal (it needs to be about "
				+ MIN_HEAL + " below max); " + timing + ".";
		}
		return "Heal check: no heal, so that sip skipped the 50 HP heal; " + timing + ".";
	}

	private static String plural(int ticks)
	{
		return ticks == 0 ? "0 ticks" : ticks + (ticks == 1 ? " tick" : " ticks");
	}
}
