package io.opencanard.auth;

import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import io.opencanard.user.User;

/**
 * Checks a password against a user's bcrypt hash in about the same time whether the user exists or not (#26), so the
 * answer time does not tell an attacker which usernames exist: for an unknown user, or an empty password, the
 * password is checked against a dummy hash of the same cost.
 */
public final class Passwords {

	private static final BCryptPasswordEncoder ENCODER = new BCryptPasswordEncoder();
	/** Same cost as the stored hashes (BCryptPasswordEncoder's default, 10). */
	private static final String DUMMY_HASH = ENCODER.encode("opencanard-timing-equalizer");

	private Passwords() {
	}

	/** True if {@code user} exists and {@code password} is its password. */
	public static boolean matches(User user, String password) {
		if (user == null || password == null || password.isEmpty()) {
			check(password == null || password.isEmpty() ? "-" : password, DUMMY_HASH);
			return false;
		}
		return check(password, user.getPasswordHash());
	}

	private static boolean check(String password, String hash) {
		try {
			return hash != null && ENCODER.matches(password, hash);
		} catch (IllegalArgumentException e) {
			// a password longer than bcrypt's 72 bytes, or a malformed hash: never a match
			return false;
		}
	}
}
