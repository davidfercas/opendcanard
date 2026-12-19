package io.opencanard.auth;

import java.sql.Connection;

import org.apache.arrow.flight.CallHeaders;
import org.apache.arrow.flight.CallStatus;
import org.apache.arrow.flight.auth2.Auth2Constants;
import org.apache.arrow.flight.auth2.AuthUtilities;
import org.apache.arrow.flight.auth2.CallHeaderAuthenticator;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.duckdb.DuckDBConnection;

import com.auth0.jwt.exceptions.JWTVerificationException;

import io.opencanard.user.User;
import io.opencanard.user.UserRepository;

/**
 * Authentication of every call on the Arrow Flight port. Two kinds of {@code Authorization} header are accepted:
 * <ol>
 * <li>{@code Basic <base64(user:password)>}: checked against {@code opencanard_users} by
 * {@link OpenCanardAuthenticator}. The response carries {@code Authorization: Bearer <JWT>}, the same signed token as
 * the REST {@code POST /api/login}, which the client may send instead from then on;</li>
 * <li>{@code Bearer <JWT>}: verified by {@link JwtTokens} (signature, issuer, subject, expiry). The identity is the
 * token's subject.</li>
 * </ol>
 * Because the tokens are signed, not remembered, they survive a restart and every server with the same signing key
 * accepts them (#28). When more than half of a token's lifetime has passed, the answer carries a fresh one, which
 * Flight clients pick up, so a connection in use does not expire.
 * <p>
 * Anything else (no header, another scheme, a random token of a server before #28, a forged, unsigned, malformed or
 * expired token) is refused with {@code UNAUTHENTICATED}. Whatever the scheme, the user must still exist when the call
 * is made, and a token issued before the user's last password change or reset, or before the user signed out
 * everywhere, is refused. Basic sign-ins go through the {@link LoginLimiter} (#26) where one is given.
 */
public class FlightAuthenticator implements CallHeaderAuthenticator {

	private static final Logger logger = LogManager.getLogger(FlightAuthenticator.class);

	private final Connection metadatadb;
	private final CallHeaderAuthenticator basic;
	private final UserRepository users = new UserRepository();

	public FlightAuthenticator(Connection metadatadb) {
		this(metadatadb, new OpenCanardAuthenticator(metadatadb));
	}

	FlightAuthenticator(Connection metadatadb, CallHeaderAuthenticator basic) {
		this.metadatadb = metadatadb;
		this.basic = basic;
	}

	@Override
	public AuthResult authenticate(CallHeaders headers) {
		String bearer = AuthUtilities.getValueFromAuthHeader(headers, Auth2Constants.BEARER_PREFIX);
		if (bearer != null) {
			if (!JwtTokens.looksLikeJwt(bearer)) {
				// a random token handed out by a server before #28: those are gone after the upgrade
				throw CallStatus.UNAUTHENTICATED.withDescription("Unknown or expired bearer token, sign in again")
						.toRuntimeException();
			}
			JwtTokens.Verified token;
			try {
				token = JwtTokens.verifyToken(bearer);
			} catch (JWTVerificationException e) {
				logger.info("[flight-auth] JWT refused: {}", e.getMessage());
				throw CallStatus.UNAUTHENTICATED.withDescription("Invalid or expired token, sign in again")
						.toRuntimeException();
			}
			User user = requireExistingUser(token.login);
			// A password change or reset, or "sign out everywhere", ends every token issued before it (#45, #28)
			if (JwtTokens.isRevoked(token.issuedAtMs, user)) {
				throw CallStatus.UNAUTHENTICATED
						.withDescription("This session was ended (password changed or signed out), sign in again")
						.toRuntimeException();
			}
			return result(user.getUsername(), JwtTokens.needsRefresh(token.issuedAtMs) ? JwtTokens.issue(user) : null);
		}

		// Basic credentials; anything else is refused there
		AuthResult checked = basic.authenticate(headers);
		User user = requireExistingUser(checked.getPeerIdentity());
		return result(user.getUsername(), JwtTokens.issue(user));
	}

	/** The identity of the call, and the token to send back in the answer's headers ({@code null}: none). */
	private static AuthResult result(String login, String token) {
		return new AuthResult() {
			@Override
			public String getPeerIdentity() {
				return login;
			}

			@Override
			public void appendToOutgoingHeaders(CallHeaders outgoingHeaders) {
				if (token != null) {
					outgoingHeaders.insert(Auth2Constants.AUTHORIZATION_HEADER, Auth2Constants.BEARER_PREFIX + token);
				}
			}
		};
	}

	private User requireExistingUser(String login) {
		User user;
		try (Connection c = ((DuckDBConnection) metadatadb).duplicate()) {
			user = login == null ? null : users.getUser(c, login);
		} catch (Exception e) {
			logger.error("[flight-auth] cannot look up user '{}'", login, e);
			throw CallStatus.UNAUTHENTICATED.withDescription("Internal error during login").toRuntimeException();
		}
		if (user == null) {
			throw CallStatus.UNAUTHENTICATED.withDescription("The user of this token no longer exists")
					.toRuntimeException();
		}
		return user;
	}
}
