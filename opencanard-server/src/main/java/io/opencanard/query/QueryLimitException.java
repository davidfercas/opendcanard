package io.opencanard.query;

/**
 * A query was refused because its user, or the server, already runs the maximum number of queries an admin allows
 * (see {@link RunningQueries#setLimits}), or its result was stopped because it went over the row or size limit
 * ({@link RunningQueries#setResultLimits}). The message is meant for the client. Clients get it as HTTP 429 (web
 * console) or RESOURCE_EXHAUSTED (Arrow Flight and Flight SQL).
 */
public class QueryLimitException extends RuntimeException {

	private static final long serialVersionUID = 1L;

	public QueryLimitException(String message) {
		super(message);
	}
}
