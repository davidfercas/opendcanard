package io.opencanard.query;

/**
 * A statement was refused before it ran because the user may not run that kind of statement, for example
 * {@code COPY ... TO} for a user with the privilege {@code READ_ONLY} (#13). The message is meant for the client.
 * Clients get it as HTTP 403 (web console) or {@code UNAUTHORIZED} (gRPC PERMISSION_DENIED) (Arrow Flight and Flight SQL).
 * <p>
 * It extends {@link QueryLimitException} so that every place that handles a refused query start handles it too.
 */
public class StatementNotAllowedException extends QueryLimitException {

	private static final long serialVersionUID = 1L;

	public StatementNotAllowedException(String message) {
		super(message);
	}
}
