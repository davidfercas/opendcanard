package io.opencanard.query;

import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * The queries that are running right now, from the web console and from Arrow Flight (Python, JDBC, DBeaver).
 * <p>
 * A query is registered with {@link #start} before it runs and removed with {@link #finish} when it ends, in a
 * {@code finally} block that runs <b>before</b> its connection is closed. While a JDBC {@link Statement} executes
 * or its rows are read, it is attached to the query, so {@link #cancel} can interrupt it: the DuckDB driver's
 * {@code Statement.cancel()} interrupts the query running on that statement's connection. Every request works
 * on its own duplicated connection, so the interrupt never reaches another query.
 * <p>
 * Visibility: an admin sees and can cancel every query; any other user only their own.
 * <p>
 * Limits set by an admin ({@link #setLimits}, from {@link io.opencanard.settings.ServerSettings}): a query that runs
 * longer than the timeout is cancelled by a watchdog that checks every second, and {@link #start} refuses a query with
 * {@link QueryLimitException} when its user, or the server, already runs the maximum number of queries. Results sent
 * to Arrow Flight and Flight SQL clients are counted with {@link Query#beforeSending}, which stops a result over the
 * row or size limit ({@link #setResultLimits}).
 */
public class RunningQueries implements AutoCloseable {

	private static final Logger logger = LogManager.getLogger(RunningQueries.class);

	/** Ids sent by the browser: letters, digits and dashes, so they are safe in a URL. */
	private static final Pattern CLIENT_ID = Pattern.compile("[A-Za-z0-9-]{8,64}");

	/** Longest SQL kept for the list; a query with megabytes of literals should not travel on every refresh. */
	static final int MAX_SQL = 4000;

	public enum Source {
		CONSOLE("Console", "console"), FLIGHT("Arrow Flight", "flight"), FLIGHT_SQL("Arrow Flight SQL", "flight_sql");

		private final String label;
		private final String metric;

		Source(String label, String metric) {
			this.label = label;
			this.metric = metric;
		}

		public String label() {
			return label;
		}

		/** The value of the {@code protocol} label in the metrics and the audit log (#29). */
		public String metric() {
			return metric;
		}
	}

	public enum CancelResult {
		/** The interrupt was sent; the query ends with an error shortly. */
		CANCELLED,
		/** No running query has that id, or the caller may not see it. */
		NOT_FOUND
	}

	/** One running query. Thread-safe: the thread running it and the thread cancelling it both use it. */
	public static final class Query {
		private final String id;
		private final String login;
		private final Source source;
		private final String sql;
		private final Instant started = Instant.now();
		private final long startedNanos = System.nanoTime();
		/** The SQL as given (up to {@link #MAX_SQL} characters), for the audit log. */
		private final String fullSql;
		private Statement current;
		private boolean finished;
		/** The query ended with an error (#29). */
		private boolean failed;
		private String cancelledBy;
		/** The time limit, in seconds, the query was cancelled for; 0 when it was not cancelled by the timeout. */
		private long timedOutAfter;
		/** The result limits in force when the query started (0: none), and what was sent so far (#27). */
		private final long maxResultRows;
		private final long maxResultBytes;
		private long rowsSent;
		private long bytesSent;

		private Query(String id, String login, Source source, String sql, long maxResultRows, long maxResultBytes) {
			this.id = id;
			this.login = login;
			this.source = source;
			this.sql = sql.length() > MAX_SQL ? sql.substring(0, MAX_SQL) + "…" : sql;
			this.fullSql = sql.length() > MAX_SQL ? sql.substring(0, MAX_SQL) : sql;
			this.maxResultRows = maxResultRows;
			this.maxResultBytes = maxResultBytes;
		}

		/**
		 * Call before sending each batch of an Arrow Flight or Flight SQL result (#27).
		 *
		 * @param rows  rows in the batch
		 * @param bytes size of the batch's Arrow buffers
		 * @throws QueryLimitException when the batch would take the result over a limit set by an administrator; the
		 *                             batch must not be sent
		 */
		public synchronized void beforeSending(long rows, long bytes) {
			if (maxResultRows > 0 && rowsSent + rows > maxResultRows) {
				logger.info("[queries] result of query {} of '{}' stopped at {} rows (limit)", id, login, rowsSent);
				throw new QueryLimitException("The result has more than " + maxResultRows + " rows, the most an "
						+ "administrator allows per result. Add a LIMIT or a filter to the query.");
			}
			if (maxResultBytes > 0 && bytesSent + bytes > maxResultBytes) {
				logger.info("[queries] result of query {} of '{}' stopped at {} bytes (limit)", id, login, bytesSent);
				throw new QueryLimitException("The result is larger than " + (maxResultBytes / (1024 * 1024))
						+ " MB, the most an administrator allows per result. Select fewer columns or rows.");
			}
			rowsSent += rows;
			bytesSent += bytes;
		}

		/** Rows sent so far with {@link #beforeSending}. */
		public synchronized long rowsSent() {
			return rowsSent;
		}

		/** Call when the query fails (an error that is not a cancel), before {@link RunningQueries#finish}. */
		public synchronized void markFailed() {
			failed = true;
		}

		/** How the query ended, for the metrics and the audit log: ok, error, cancelled or timeout. */
		synchronized String outcome() {
			if (timedOutAfter > 0) {
				return "timeout";
			}
			if (cancelledBy != null) {
				return "cancelled";
			}
			return failed ? "error" : "ok";
		}
			
		public String getId() {
			return id;
		}

		public String getLogin() {
			return login;
		}

		/**
		 * Call right after creating each Statement of the query, before executing it. Fails if the query was
		 * cancelled already, so a script stops before its next statement.
		 */
		public synchronized void attach(Statement statement) throws SQLException {
			if (cancelledBy != null) {
				throw cancelledException();
			}
			current = statement;
		}

		/** Call when the statement is done (its rows read), before it is closed. */
		public synchronized void detach(Statement statement) {
			if (current == statement) {
				current = null;
			}
		}

		public synchronized boolean isCancelled() {
			return cancelledBy != null;
		}

		/** Who cancelled the query, or null. */
		public synchronized String cancelledBy() {
			return cancelledBy;
		}

		/** The error to report for a query that was cancelled. */
		public synchronized SQLException cancelledException() {
			if (timedOutAfter > 0) {
				return new SQLException("The query was cancelled: it ran longer than the time limit of " + timedOutAfter
						+ " seconds set by an administrator.", "57014");
			}
			String by = cancelledBy == null || cancelledBy.equals(login) ? "" : " by " + cancelledBy;
			return new SQLException("The query was cancelled" + by + ".", "57014");
		}

		/**
		 * Translates the error a cancelled query ends with ("INTERRUPT Error: Interrupted!") into a clear message.
		 * Other errors are returned as they are.
		 */
		public SQLException explain(SQLException e) {
			if (isCancelled()) {
				return cancelledException();
			}
			markFailed();
			return e;
		}

		private synchronized boolean cancel(String by) {
			if (finished) {
				return false;
			}
			if (cancelledBy == null) {
				cancelledBy = by;
			}
			if (current != null) {
				try {
					current.cancel();
				} catch (SQLException e) {
					logger.warn("[queries] interrupting query {} of '{}' failed: {}", id, login, e.getMessage());
				}
			}
			return true;
		}

		/** Cancels the query because it ran longer than {@code seconds}; false if it ended or was cancelled already. */
		private synchronized boolean timeOut(long seconds) {
			if (finished || cancelledBy != null) {
				return false;
			}
			timedOutAfter = seconds;
			return cancel("timeout");
		}

		private synchronized void markFinished() {
			finished = true;
			current = null;
		}

		private synchronized Map<String, Object> describe(Instant now) {
			Map<String, Object> out = new LinkedHashMap<>();
			out.put("id", id);
			out.put("user", login);
			out.put("source", source.label());
			out.put("sql", sql);
			out.put("startedAt", started.toString());
			out.put("elapsedMs", Math.max(0, now.toEpochMilli() - started.toEpochMilli()));
			out.put("state", cancelledBy == null ? "running" : "cancelling");
			return out;
		}
	}

	private final Map<String, Query> running = new ConcurrentHashMap<>();

	/** 0: no limit. Changed by {@link #setLimits}; read without locking. */
	private volatile long timeoutSeconds;
	private volatile long maxPerUser;
	private volatile long maxTotal;
	private volatile long maxResultRows;
	private volatile long maxResultBytes;

	private final ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "opencanard-query-timeout");
		t.setDaemon(true);
		return t;
	});

	public RunningQueries() {
		watchdog.scheduleWithFixedDelay(this::enforceTimeout, 1, 1, TimeUnit.SECONDS);
	}

	/**
	 * The limits set by an admin; 0 means no limit. They apply to queries that start from now on, and the timeout
	 * also to the ones already running.
	 */
	public void setLimits(long timeoutSeconds, long maxPerUser, long maxTotal) {
		this.timeoutSeconds = Math.max(0, timeoutSeconds);
		this.maxPerUser = Math.max(0, maxPerUser);
		this.maxTotal = Math.max(0, maxTotal);
		logger.info("[queries] limits: timeout {} s, {} per user, {} in total (0: no limit)", this.timeoutSeconds,
				this.maxPerUser, this.maxTotal);
	}

	/**
	 * The most rows and bytes one Arrow Flight or Flight SQL result may send (0: no limit). They apply to queries that
	 * start from now on (#27).
	 */
	public void setResultLimits(long maxRows, long maxBytes) {
		this.maxResultRows = Math.max(0, maxRows);
		this.maxResultBytes = Math.max(0, maxBytes);
		logger.info("[queries] result limits: {} rows, {} bytes (0: no limit)", this.maxResultRows, this.maxResultBytes);
	}

	/** Cancels the queries that have run longer than the timeout. Runs every second on the watchdog thread. */
	void enforceTimeout() {
		long limit = timeoutSeconds;
		if (limit <= 0) {
			return;
		}
		try {
			Instant deadline = Instant.now().minusSeconds(limit);
			for (Query q : running.values()) {
				if (q.started.isBefore(deadline) && q.timeOut(limit)) {
					logger.info("[queries] query {} of '{}' cancelled after {} s (time limit)", q.getId(), q.getLogin(),
							limit);
				}
			}
		} catch (RuntimeException e) {
			// never let the scheduled task die
			logger.error("[queries] the timeout check failed", e);
		}
	}

	/** Stops the timeout watchdog. */
	@Override
	public void close() {
		watchdog.shutdownNow();
	}

	/**
	 * Registers a query that is about to run. {@code requestedId} is the id the browser chose so it can cancel
	 * its own query before the answer arrives; it is ignored (a new id is made) when it is missing, malformed or
	 * already in use.
	 *
	 * @throws QueryLimitException when the user, or the server, already runs the maximum number of queries
	 */
	public synchronized Query start(String login, Source source, String sql, String requestedId) {
		try {
			checkConcurrency(login);
		} catch (QueryLimitException e) {
			io.opencanard.metrics.Metrics.get().queryRefused(source.metric());
			throw e;
		}
		String id = requestedId != null && CLIENT_ID.matcher(requestedId).matches() ? requestedId : null;
		while (true) {
			String candidate = id != null ? id : UUID.randomUUID().toString();
			Query q = new Query(candidate, login, source, sql == null ? "" : sql, maxResultRows, maxResultBytes);
			if (running.putIfAbsent(candidate, q) == null) {
				logger.debug("[queries] {} started {} for '{}'", source.label(), candidate, login);
				return q;
			}
			id = null; // taken: make one up
		}
	}

	/** Refuses a new query of {@code login} when a limit on running queries is reached. */
	private void checkConcurrency(String login) {
		long perUser = maxPerUser;
		long total = maxTotal;
		if (perUser <= 0 && total <= 0) {
			return;
		}
		int mine = 0;
		int all = 0;
		for (Query q : running.values()) {
			all++;
			if (q.getLogin().equals(login)) {
				mine++;
			}
		}
		if (perUser > 0 && mine >= perUser) {
			logger.info("[queries] '{}' refused a query: {} running, the limit per user is {}", login, mine, perUser);
			throw new QueryLimitException("You already have " + mine + " queries running, the most an administrator "
					+ "allows per user. Wait for one to finish or cancel it, then try again.");
		}
		if (total > 0 && all >= total) {
			logger.info("[queries] '{}' refused a query: {} running on the server, the limit is {}", login, all, total);
			throw new QueryLimitException("The server is already running " + all + " queries, the most an "
					+ "administrator allows. Try again in a moment.");
		}
	}

	/** Removes a query. Call it in a finally block before the query's connection is closed. */
	public void finish(Query q) {
		if (q == null) {
			return;
		}
		q.markFinished();
		if (running.remove(q.getId(), q)) {
			// once per query (#29)
			long nanos = System.nanoTime() - q.startedNanos;
			String outcome = q.outcome();
			io.opencanard.metrics.Metrics.get().queryFinished(q.source.metric(), outcome, nanos);
			io.opencanard.metrics.AuditLog.query(q.login, q.source.metric(), outcome, nanos / 1_000_000, -1,
					q.fullSql);
		}
	}

	/** The queries {@code login} may see, oldest first. */
	public List<Map<String, Object>> list(String login, boolean admin) {
		Instant now = Instant.now();
		List<Query> visible = new ArrayList<>();
		for (Query q : running.values()) {
			if (admin || q.getLogin().equals(login)) {
				visible.add(q);
			}
		}
		visible.sort(Comparator.comparing((Query q) -> q.started).thenComparing(Query::getId));
		List<Map<String, Object>> out = new ArrayList<>(visible.size());
		for (Query q : visible) {
			out.add(q.describe(now));
		}
		return out;
	}

	/** Cancels a query of {@code login}, or of anyone when {@code admin}. */
	public CancelResult cancel(String id, String login, boolean admin) {
		Query q = id == null ? null : running.get(id);
		if (q == null || !(admin || q.getLogin().equals(login))) {
			return CancelResult.NOT_FOUND;
		}
		if (!q.cancel(login)) {
			return CancelResult.NOT_FOUND; // it ended meanwhile
		}
		logger.info("[queries] '{}' cancelled query {} of '{}'", login, id, q.getLogin());
		return CancelResult.CANCELLED;
	}

	public int size() {
		return running.size();
	}
}
