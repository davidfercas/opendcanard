package io.opencanard.auth;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Date;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.auth0.jwt.JWT;
import com.auth0.jwt.JWTCreator;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.exceptions.JWTVerificationException;

import io.opencanard.user.User;

public class JwtTokensTest {

	public static final byte[] SECRET = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);
	static final Algorithm OURS = Algorithm.HMAC256(SECRET);
	static final User ALICE = new User("alice", "hash", List.of("user"));

	@BeforeEach
	void configure() {
		JwtTokens.configure(SECRET, 60);
	}

	private static Date in(long seconds) {
		return new Date(System.currentTimeMillis() + seconds * 1000);
	}

	private static JWTCreator.Builder valid() {
		return JWT.create().withIssuer(JwtTokens.ISSUER).withSubject("alice").withIssuedAt(new Date())
				.withExpiresAt(in(600));
	}

	@Test
	void anIssuedTokenVerifies() {
		String token = JwtTokens.issue(ALICE);
		assertEquals("alice", JwtTokens.verify(token));
		JwtTokens.Verified v = JwtTokens.verifyToken(token);
		assertNotNull(v.issuedAtMs);
		assertTrue(JwtTokens.looksLikeJwt(token));
	}

	@Test
	void aTokenSignedWithAnotherKeyIsRefused() {
		String forged = valid().sign(Algorithm.HMAC256("another-key-that-is-32-bytes-long!!"));
		assertThrows(JWTVerificationException.class, () -> JwtTokens.verify(forged));
	}

	@Test
	void anUnsignedTokenIsRefused() {
		String unsigned = valid().sign(Algorithm.none());
		assertThrows(JWTVerificationException.class, () -> JwtTokens.verify(unsigned));
	}

	@Test
	void anExpiredTokenIsRefused() {
		String expired = valid().withExpiresAt(in(-60)).sign(OURS);
		assertThrows(JWTVerificationException.class, () -> JwtTokens.verify(expired));
	}

	@Test
	void aTokenFromAnotherIssuerIsRefused() {
		String other = valid().withIssuer("someone-else").sign(OURS);
		assertThrows(JWTVerificationException.class, () -> JwtTokens.verify(other));
	}

	@Test
	void aTokenWithoutSubjectOrExpiryIsRefused() {
		String noSubject = JWT.create().withIssuer(JwtTokens.ISSUER).withExpiresAt(in(600)).sign(OURS);
		String emptySubject = valid().withSubject("").sign(OURS);
		String noExpiry = JWT.create().withIssuer(JwtTokens.ISSUER).withSubject("alice").sign(OURS);
		assertThrows(JWTVerificationException.class, () -> JwtTokens.verify(noSubject));
		assertThrows(JWTVerificationException.class, () -> JwtTokens.verify(emptySubject));
		assertThrows(JWTVerificationException.class, () -> JwtTokens.verify(noExpiry));
	}

	@Test
	void garbageIsRefused() {
		assertThrows(JWTVerificationException.class, () -> JwtTokens.verify("a.b.c"));
		assertThrows(JWTVerificationException.class, () -> JwtTokens.verify(""));
		assertThrows(JWTVerificationException.class, () -> JwtTokens.verify(null));
	}

	@Test
	void aNewKeyEndsEveryTokenSignedWithTheOldOne() {
		String token = JwtTokens.issue(ALICE);
		JwtTokens.configure("ffffffffffffffffffffffffffffffff".getBytes(StandardCharsets.UTF_8), 60);
		assertThrows(JWTVerificationException.class, () -> JwtTokens.verify(token));
	}

	@Test
	void configureRefusesShortSecretsAndBadLifetimes() {
		assertThrows(IllegalArgumentException.class, () -> JwtTokens.configure("short".getBytes(), 60));
		assertThrows(IllegalArgumentException.class, () -> JwtTokens.configure(null, 60));
		assertThrows(IllegalArgumentException.class, () -> JwtTokens.configure(SECRET, 0));
	}

	@Test
	void looksLikeJwtNeedsExactlyThreeParts() {
		assertTrue(JwtTokens.looksLikeJwt("a.b.c"));
		assertFalse(JwtTokens.looksLikeJwt("abc"));
		assertFalse(JwtTokens.looksLikeJwt("a.b"));
		assertFalse(JwtTokens.looksLikeJwt("a.b.c.d"));
		assertFalse(JwtTokens.looksLikeJwt(null));
	}

	@Test
	void tokensIssuedBeforeAPasswordChangeAreRefused() {
		long change = 1_700_000_000_000L;
		assertFalse(JwtTokens.issuedBeforePasswordChange(change - 5_000, null), "never changed");
		assertTrue(JwtTokens.issuedBeforePasswordChange(change - 5_000, change));
		assertFalse(JwtTokens.issuedBeforePasswordChange(change + 5_000, change));
		// same second as the change: the token handed out with the change itself stays valid
		assertFalse(JwtTokens.issuedBeforePasswordChange(change - (change % 1000), change + 999 - (change % 1000)));
		assertTrue(JwtTokens.issuedBeforePasswordChange(null, change), "no iat once the password changed");
	}

	@Test
	void loadSecretPrefersTheConfiguredValue(@TempDir Path dir) throws Exception {
		Path file = dir.resolve("jwt.key");
		byte[] configured = JwtTokens.loadSecret(new String(SECRET, StandardCharsets.UTF_8), file);
		assertArrayEquals(SECRET, configured);
		assertFalse(Files.exists(file), "no key file when a secret is configured");
		assertThrows(IllegalArgumentException.class, () -> JwtTokens.loadSecret("too-short", file));
	}

	@Test
	void loadSecretCreatesAPrivateKeyFileOnceAndReusesIt(@TempDir Path dir) throws Exception {
		Path file = dir.resolve("jwt.key");
		byte[] first = JwtTokens.loadSecret(null, file);
		assertTrue(first.length >= JwtTokens.MIN_SECRET_BYTES);
		assertArrayEquals(first, JwtTokens.loadSecret("  ", file));
		if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
			assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
		}
	}

	@Test
	void aTooShortKeyFileIsRefused(@TempDir Path dir) throws Exception {
		Path file = dir.resolve("jwt.key");
		Files.writeString(file, "short");
		assertThrows(IllegalArgumentException.class, () -> JwtTokens.loadSecret(null, file));
	}
}
