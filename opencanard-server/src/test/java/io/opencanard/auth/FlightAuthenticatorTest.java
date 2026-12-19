package io.opencanard.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.Base64;
import java.util.List;

import org.apache.arrow.flight.CallHeaders;
import org.apache.arrow.flight.FlightCallHeaders;
import org.apache.arrow.flight.FlightRuntimeException;
import org.apache.arrow.flight.FlightStatusCode;
import org.apache.arrow.flight.auth2.CallHeaderAuthenticator.AuthResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.opencanard.TestMetadata;
import io.opencanard.user.User;

/** Every way a call on the Flight port is accepted or refused (#11, #25). */
class FlightAuthenticatorTest {

	private Connection metadata;
	private FlightAuthenticator authenticator;

	@BeforeEach
	void setUp() throws Exception {
		JwtTokens.configure(JwtTokensTest.SECRET, 60);
		metadata = TestMetadata.create();
		TestMetadata.addUser(metadata, "alice", "alice-password", "user");
		authenticator = new FlightAuthenticator(metadata);
	}

	@AfterEach
	void tearDown() throws Exception {
		metadata.close();
	}

	private static CallHeaders header(String value) {
		CallHeaders headers = new FlightCallHeaders();
		if (value != null) {
			headers.insert("Authorization", value);
		}
		return headers;
	}

	private static String basic(String credentials) {
		return "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8));
	}

	private void assertRefused(String authorization) {
		FlightRuntimeException e = assertThrows(FlightRuntimeException.class,
				() -> authenticator.authenticate(header(authorization)));
		assertEquals(FlightStatusCode.UNAUTHENTICATED, e.status().code(), String.valueOf(authorization));
	}

	@Test
	void basicCredentialsSignInAndHandOutABearerToken() {
		AuthResult result = authenticator.authenticate(header(basic("alice:alice-password")));
		assertEquals("alice", result.getPeerIdentity());

		CallHeaders answer = new FlightCallHeaders();
		result.appendToOutgoingHeaders(answer);
		String bearer = answer.get("Authorization");
		assertNotNull(bearer, "a Basic call answers with a bearer token");
		assertTrue(bearer.startsWith("Bearer "));
		assertEquals("alice", authenticator.authenticate(header(bearer)).getPeerIdentity());
	}

	@Test
	void wrongCredentialsAreRefusedWithTheSameError() {
		FlightRuntimeException wrongPassword = assertThrows(FlightRuntimeException.class,
				() -> authenticator.authenticate(header(basic("alice:wrong"))));
		FlightRuntimeException unknownUser = assertThrows(FlightRuntimeException.class,
				() -> authenticator.authenticate(header(basic("nobody:alice-password"))));
		assertEquals(FlightStatusCode.UNAUTHENTICATED, wrongPassword.status().code());
		assertEquals(wrongPassword.status().description(), unknownUser.status().description(),
				"no user enumeration");
	}

	@Test
	void malformedOrMissingHeadersAreRefused() {
		assertRefused(null);
		assertRefused(basic("alice:"));
		assertRefused(basic("no-colon"));
		assertRefused("Basic %%%not-base64%%%");
		assertRefused("Digest whatever");
		assertRefused("Bearer not-a-real-token");
	}

	@Test
	void theRestLoginJwtIsAccepted() {
		String jwt = JwtTokens.issue(new User("alice", "", List.of("user")));
		assertEquals("alice", authenticator.authenticate(header("Bearer " + jwt)).getPeerIdentity());
	}

	@Test
	void tokensOfADeletedUserStopWorking() throws Exception {
		String jwt = JwtTokens.issue(new User("alice", "", List.of("user")));
		TestMetadata.deleteUser(metadata, "alice");
		assertRefused("Bearer " + jwt);
		assertRefused(basic("alice:alice-password"));
	}

	@Test
	void tokensIssuedBeforeAPasswordChangeStopWorking() throws Exception {
		String jwt = JwtTokens.issue(new User("alice", "", List.of("user")));
		TestMetadata.passwordChangedAt(metadata, "alice", System.currentTimeMillis() + 5_000);
		assertRefused("Bearer " + jwt);
	}

	@Test
	void aJwtForAUserThatDoesNotExistIsRefused() {
		String jwt = JwtTokens.issue(new User("nobody", "", List.of("admin")));
		assertRefused("Bearer " + jwt);
	}
}
