package io.opencanard.auth;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.LongSupplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Brute-force protection for every place that checks a password (#26): {@code POST /api/login}, {@code Basic} on
 * {@code /management/*} and {@code /api/*}, and {@code Basic} on the Arrow Flight port. They all share one instance,
 * so failures on one channel count on the others too.
 * <p>
 * Failures are counted twice: per username and per remote address. When either counter reaches its limit
 * ({@code auth.max.failures}, {@code auth.max.failures.per.address}) the username or the address is locked for
 * {@code auth.lockout.minutes}: every sign-in for it is refused without checking the password, even with the right
 * one, until the lock ends. A successful sign-in clears the counter of its username (not of its address, so an
 * attacker cannot reset the address counter by signing in to an account of its own between guesses). Counters older
 * than the lockout period are forgotten. A limit of 0 turns that counter off.
 * <p>
 * The counters are kept in memory: a restart clears them, and two servers count separately.
 */
public final class LoginLimiter {

	private static final Logger logger = LogManager.getLogger(LoginLimiter.class);

	public static final int DEFAULT_MAX_FAILURES = 5;
	public static final int DEFAULT_MAX_FAILURES_PER_ADDRESS = 20;
	public static final int DEFAULT_LOCKOUT_MINUTES = 15;
	/** Above this many tracked names or addresses, stale entries are dropped on the next failure. */
	static final int CLEANUP_THRESHOLD = 10_000;

	/** A sign-in refused because its username or its address is locked. */
	public static final class LockedOutException extends Exception {
		private static final long serialVersionUID = 1L;
		private final long retryAfterSeconds;

		LockedOutException(long retryAfterSeconds) {
			super("Too many failed sign-ins. Try again in " + describe(retryAfterSeconds) + ".");
			this.retryAfterSeconds = retryAfterSeconds;
		}

		/** Seconds until the lock ends (at least 1), for a {@code Retry-After} header. */
		public long retryAfterSeconds() {
			return retryAfterSeconds;
		}

		private static String describe(long seconds) {
			if (seconds < 60) {
				return seconds + (seconds == 1 ? " second" : " seconds");
			}
			long minutes = (seconds + 59) / 60;
			return minutes + (minutes == 1 ? " minute" : " minutes");
		}
	}

	private static final class Counter {
		int failures;
		long lastFailureMs;
		long lockedUntilMs;
	}

	private final int maxFailures;
	private final int maxFailuresPerAddress;
	private final long lockoutMs;
	private final LongSupplier clock;
	private final Map<String, Counter> byUser = new ConcurrentHashMap<>();
	private final Map<String, Counter> byAddress = new ConcurrentHashMap<>();

	/**
	 * @param maxFailures           failed sign-ins of one username before it is locked; 0: no limit
	 * @param maxFailuresPerAddress failed sign-ins from one address before it is locked; 0: no limit
	 * @param lockoutMinutes        how long a lock lasts, and how long a failure is remembered
	 */
	public LoginLimiter(int maxFailures, int maxFailuresPerAddress, int lockoutMinutes) {
		this(maxFailures, maxFailuresPerAddress, lockoutMinutes, System::currentTimeMillis);
	}

	LoginLimiter(int maxFailures, int maxFailuresPerAddress, int lockoutMinutes, LongSupplier clock) {
		if (lockoutMinutes <= 0) {
			throw new IllegalArgumentException("auth.lockout.minutes must be greater than 0");
		}
		this.maxFailures = Math.max(0, maxFailures);
		this.maxFailuresPerAddress = Math.max(0, maxFailuresPerAddress);
		this.lockoutMs = lockoutMinutes * 60_000L;
		this.clock = clock;
	}

	/** A limiter that never locks anything, for tests and tools. */
	public static LoginLimiter disabled() {
		return new LoginLimiter(0, 0, 1);
	}

	/**
	 * The limiter for {@code auth.max.failures}, {@code auth.max.failures.per.address} and {@code auth.lockout.minutes}
	 * (defaults {@value #DEFAULT_MAX_FAILURES}, {@value #DEFAULT_MAX_FAILURES_PER_ADDRESS},
	 * {@value #DEFAULT_LOCKOUT_MINUTES}). An invalid value is logged and the default used.
	 */
	public static LoginLimiter fromProperties(Function<String, String> properties) {
		int perUser = intProperty(properties, "auth.max.failures", DEFAULT_MAX_FAILURES, 0);
		int perAddress = intProperty(properties, "auth.max.failures.per.address", DEFAULT_MAX_FAILURES_PER_ADDRESS, 0);
		int minutes = intProperty(properties, "auth.lockout.minutes", DEFAULT_LOCKOUT_MINUTES, 1);
		logger.info("[auth] brute-force protection: lock a username after {} failed sign-ins, an address after {}, "
				+ "for {} minutes (0: no limit)", perUser, perAddress, minutes);
		return new LoginLimiter(perUser, perAddress, minutes);
	}

	private static int intProperty(Function<String, String> properties, String key, int defaultValue, int min) {
		String raw = properties.apply(key);
		if (raw == null || raw.isBlank()) {
			return defaultValue;
		}
		try {
			int value = Integer.parseInt(raw.trim());
			if (value >= min) {
				return value;
			}
		} catch (NumberFormatException ignored) {
			// logged below
		}
		logger.error("[auth] {}={} is not a whole number of at least {}; using {}", key, raw, min, defaultValue);
		return defaultValue;
	}

	/**
	 * Call before checking a password.
	 *
	 * @throws LockedOutException when the username or the address is locked now
	 */
	public void check(String username, String address) throws LockedOutException {
		long now = clock.getAsLong();
		long until = Math.max(lockedUntil(byUser, key(username), now), lockedUntil(byAddress, key(address), now));
		if (until > now) {
			throw new LockedOutException(Math.max(1, (until - now + 999) / 1000));
		}
	}

	/** Call after a wrong password or an unknown username. */
	public void failed(String username, String address, String channel) {
		long now = clock.getAsLong();
		boolean userLocked = count(byUser, key(username), maxFailures, now);
		boolean addressLocked = count(byAddress, key(address), maxFailuresPerAddress, now);
		logger.warn("[auth] failed sign-in for '{}' from {} ({})", printable(username), printable(address), channel);
		if (userLocked) {
			logger.warn("[auth] username '{}' locked for {} minutes after {} failed sign-ins", printable(username),
					lockoutMs / 60_000, maxFailures);
		}
		if (addressLocked) {
			logger.warn("[auth] address {} locked for {} minutes after {} failed sign-ins", printable(address),
					lockoutMs / 60_000, maxFailuresPerAddress);
		}
		if (byUser.size() > CLEANUP_THRESHOLD || byAddress.size() > CLEANUP_THRESHOLD) {
			forgetStale(now);
		}
	}

	/** Call when a sign-in refused by {@link #check} was attempted, so the log shows it. */
	public void refused(String username, String address, String channel) {
		logger.warn("[auth] sign-in for '{}' from {} ({}) refused: locked after too many failures", printable(username),
				printable(address), channel);
	}

	/** Call after a successful sign-in: the username's failures are forgotten. */
	public void succeeded(String username) {
		byUser.remove(key(username));
	}

	private long lockedUntil(Map<String, Counter> map, String key, long now) {
		Counter c = map.get(key);
		if (c == null) {
			return 0;
		}
		synchronized (c) {
			return c.lockedUntilMs;
		}
	}

	/** Adds a failure; true when it locks the key. */
	private boolean count(Map<String, Counter> map, String key, int limit, long now) {
		if (limit <= 0) {
			return false;
		}
		Counter c = map.computeIfAbsent(key, k -> new Counter());
		synchronized (c) {
			if (c.lockedUntilMs > now) {
				return false; // already locked: a guess during the lock does not extend it
			}
			if (now - c.lastFailureMs > lockoutMs) {
				c.failures = 0; // the earlier failures are too old to count
			}
			c.failures++;
			c.lastFailureMs = now;
			if (c.failures >= limit) {
				c.failures = 0;
				c.lockedUntilMs = now + lockoutMs;
				return true;
			}
			return false;
		}
	}

	/** Drops counters whose last failure and lock are both over. */
	void forgetStale(long now) {
		for (Map<String, Counter> map : java.util.List.of(byUser, byAddress)) {
			for (Iterator<Map.Entry<String, Counter>> it = map.entrySet().iterator(); it.hasNext();) {
				Counter c = it.next().getValue();
				synchronized (c) {
					if (c.lockedUntilMs <= now && now - c.lastFailureMs > lockoutMs) {
						it.remove();
					}
				}
			}
		}
	}

	int trackedUsers() {
		return byUser.size();
	}

	private static String key(String value) {
		return value == null ? "" : value;
	}

	/** The value without control characters, at most 100 characters: usernames come from the client. */
	static String printable(String value) {
		if (value == null) {
			return "unknown";
		}
		StringBuilder out = new StringBuilder(Math.min(value.length(), 100));
		for (int i = 0; i < value.length() && out.length() < 100; i++) {
			char ch = value.charAt(i);
			out.append(Character.isISOControl(ch) ? '?' : ch);
		}
		return out.toString();
	}
}
