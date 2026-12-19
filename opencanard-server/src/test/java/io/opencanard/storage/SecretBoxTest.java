package io.opencanard.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SecretBoxTest {

	private final SecretBox box = new SecretBox("a passphrase".getBytes(StandardCharsets.UTF_8));

	@Test
	void encryptsAndDecrypts() {
		String stored = box.encrypt("s3cr3t", "alice/minio");
		assertTrue(stored.startsWith("v1:"));
		assertEquals("s3cr3t", box.decrypt(stored, "alice/minio"));
		assertNotEquals(stored, box.encrypt("s3cr3t", "alice/minio"), "a fresh nonce every time");
	}

	@Test
	void anotherKeyContextOrAlteredDataIsRefused() {
		String stored = box.encrypt("s3cr3t", "alice/minio");
		SecretBox other = new SecretBox("another passphrase".getBytes(StandardCharsets.UTF_8));
		assertThrows(IllegalStateException.class, () -> other.decrypt(stored, "alice/minio"));
		assertThrows(IllegalStateException.class, () -> box.decrypt(stored, "bob/minio"), "bound to its context");
		char[] chars = stored.toCharArray();
		chars[chars.length - 3] = chars[chars.length - 3] == 'A' ? 'B' : 'A';
		assertThrows(IllegalStateException.class, () -> box.decrypt(new String(chars), "alice/minio"));
		assertThrows(IllegalStateException.class, () -> box.decrypt("plain", "alice/minio"));
		assertThrows(IllegalStateException.class, () -> box.decrypt(null, "alice/minio"));
	}

	@Test
	void openCreatesAKeyFileOnceAndReusesIt(@TempDir Path dir) throws Exception {
		Path keyFile = dir.resolve("storage.key");
		SecretBox first = SecretBox.open(null, keyFile, null);
		assertTrue(Files.exists(keyFile));
		String stored = first.encrypt("x", "ctx");
		assertEquals("x", SecretBox.open("", keyFile, null).decrypt(stored, "ctx"));
	}

	@Test
	void openPrefersTheConfiguredKeyThenTheLegacyFile(@TempDir Path dir) throws Exception {
		Path keyFile = dir.resolve("storage.key");
		Path legacy = dir.resolve("legacy.key");
		Files.writeString(legacy, "legacy-key");
		String fromLegacy = SecretBox.open(null, keyFile, legacy).encrypt("x", "ctx");
		assertEquals("x", new SecretBox("legacy-key".getBytes(StandardCharsets.UTF_8)).decrypt(fromLegacy, "ctx"));
		String configured = SecretBox.open("configured", keyFile, legacy).encrypt("y", "ctx");
		assertEquals("y", new SecretBox("configured".getBytes(StandardCharsets.UTF_8)).decrypt(configured, "ctx"));
	}
}
