package io.opencanard.user;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;

class UsernameValidatorTest {

	@Test
	void acceptsSafeNames() {
		for (String ok : List.of("alice", "a", "Bob_2", "x-y", "1abc", "a".repeat(64))) {
			assertTrue(UsernameValidator.isValid(ok), ok);
		}
	}

	@Test
	void refusesNamesThatAreNotSafeFileNames() {
		for (String bad : List.of("", "_alice", "-x", "a/b", "..", "a b", "con", "LPT1", "a".repeat(65), "\u00fc")) {
			assertFalse(UsernameValidator.isValid(bad), bad);
		}
		assertThrows(IllegalArgumentException.class, () -> UsernameValidator.validate(null));
	}

	@Test
	void theDatabaseFileStaysInItsDirectory() {
		Path dir = Path.of("/data/users");
		assertEquals(dir.resolve("alice.duckdb").toAbsolutePath(), UsernameValidator.databaseFile(dir, "alice"));
		assertThrows(IllegalArgumentException.class, () -> UsernameValidator.databaseFile(dir, "../alice"));
	}
}
