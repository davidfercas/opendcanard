package io.opencanard.metrics;

import java.lang.management.BufferPoolMXBean;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.OperatingSystemMXBean;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;

/**
 * The server's metrics in the Prometheus text format (version 0.0.4), served at {@code GET /metrics} (#29). JDK only,
 * no client library.
 * <p>
 * What is measured:
 * <ul>
 * <li>{@code opencanard_queries_total{protocol, status}}: queries that ended, by protocol (console, flight,
 * flight_sql) and status (ok, error, cancelled, timeout, refused);</li>
 * <li>{@code opencanard_query_duration_seconds{protocol}}: a histogram of their duration;</li>
 * <li>{@code opencanard_logins_total{channel, result}}: sign-ins with a password (rest, flight), success or
 * failure;</li>
 * <li>gauges registered by the server ({@link #gauge}): running queries, Arrow allocator memory, ...;</li>
 * <li>JVM and process: heap and non-heap memory, direct and mapped buffers, threads, garbage collections, open file
 * descriptors, CPU time, uptime.</li>
 * </ul>
 * One instance per JVM ({@link #get()}), so every part of the server records into it without wiring.
 */
public final class Metrics {

	private static final Metrics INSTANCE = new Metrics();

	/** Upper bounds of the duration buckets, in seconds. */
	static final double[] DURATION_BUCKETS = { 0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10, 30, 60, 300,
			900, 3600 };

	private record Gauge(String help, LongSupplier value) {
	}

	private static final class Histogram {
		final LongAdder[] buckets = new LongAdder[DURATION_BUCKETS.length];
		final LongAdder count = new LongAdder();
		final java.util.concurrent.atomic.DoubleAdder sum = new java.util.concurrent.atomic.DoubleAdder();

		Histogram() {
			for (int i = 0; i < buckets.length; i++) {
				buckets[i] = new LongAdder();
			}
		}

		void observe(double seconds) {
			for (int i = 0; i < DURATION_BUCKETS.length; i++) {
				if (seconds <= DURATION_BUCKETS[i]) {
					buckets[i].increment();
				}
			}
			count.increment();
			sum.add(seconds);
		}
	}

	private final Map<String, LongAdder> queries = new ConcurrentHashMap<>();
	private final Map<String, Histogram> durations = new ConcurrentHashMap<>();
	private final Map<String, LongAdder> logins = new ConcurrentHashMap<>();
	private final Map<String, Gauge> gauges = new ConcurrentHashMap<>();
	private final long startedMs = System.currentTimeMillis();

	Metrics() {
	}

	public static Metrics get() {
		return INSTANCE;
	}

	/** A query ended. {@code protocol} and {@code status} become labels: keep them to a few fixed values. */
	public void queryFinished(String protocol, String status, long durationNanos) {
		queries.computeIfAbsent(protocol + '\u0000' + status, k -> new LongAdder()).increment();
		durations.computeIfAbsent(protocol, k -> new Histogram()).observe(durationNanos / 1e9);
	}

	/** A query was refused before it started (a concurrency limit, a statement not allowed). */
	public void queryRefused(String protocol) {
		queries.computeIfAbsent(protocol + '\u0000' + "refused", k -> new LongAdder()).increment();
	}

	/** A sign-in with a password. */
	public void login(String channel, boolean success) {
		logins.computeIfAbsent(channel + '\u0000' + (success ? "success" : "failure"), k -> new LongAdder())
				.increment();
	}

	/**
	 * Registers (or replaces) a gauge read at every scrape. {@code name} must be a valid Prometheus metric name.
	 */
	public void gauge(String name, String help, LongSupplier value) {
		gauges.put(name, new Gauge(help, value));
	}

	/** Every metric in the Prometheus text format. */
	public String render() {
		StringBuilder out = new StringBuilder(8192);

		header(out, "opencanard_queries_total", "Queries that ended, by protocol and status.", "counter");
		for (Map.Entry<String, LongAdder> e : sorted(queries).entrySet()) {
			String[] k = e.getKey().split("\u0000", 2);
			out.append("opencanard_queries_total{protocol=\"").append(escape(k[0])).append("\",status=\"")
					.append(escape(k[1])).append("\"} ").append(e.getValue().sum()).append('\n');
		}

		header(out, "opencanard_query_duration_seconds", "Duration of the queries that ended.", "histogram");
		for (Map.Entry<String, Histogram> e : sorted(durations).entrySet()) {
			String protocol = escape(e.getKey());
			Histogram h = e.getValue();
			for (int i = 0; i < DURATION_BUCKETS.length; i++) {
				out.append("opencanard_query_duration_seconds_bucket{protocol=\"").append(protocol).append("\",le=\"")
						.append(number(DURATION_BUCKETS[i])).append("\"} ").append(h.buckets[i].sum()).append('\n');
			}
			long count = h.count.sum();
			out.append("opencanard_query_duration_seconds_bucket{protocol=\"").append(protocol)
					.append("\",le=\"+Inf\"} ").append(count).append('\n');
			out.append("opencanard_query_duration_seconds_sum{protocol=\"").append(protocol).append("\"} ")
					.append(number(h.sum.sum())).append('\n');
			out.append("opencanard_query_duration_seconds_count{protocol=\"").append(protocol).append("\"} ")
					.append(count).append('\n');
		}

		header(out, "opencanard_logins_total", "Sign-ins with a password, by channel and result.", "counter");
		for (Map.Entry<String, LongAdder> e : sorted(logins).entrySet()) {
			String[] k = e.getKey().split("\u0000", 2);
			out.append("opencanard_logins_total{channel=\"").append(escape(k[0])).append("\",result=\"")
					.append(escape(k[1])).append("\"} ").append(e.getValue().sum()).append('\n');
		}

		for (Map.Entry<String, Gauge> e : sorted(gauges).entrySet()) {
			long value;
			try {
				value = e.getValue().value().getAsLong();
			} catch (RuntimeException failed) {
				continue; // a gauge that cannot be read now is left out of this scrape
			}
			header(out, e.getKey(), e.getValue().help(), "gauge");
			out.append(e.getKey()).append(' ').append(value).append('\n');
		}

		jvm(out);
		return out.toString();
	}

	private void jvm(StringBuilder out) {
		MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
		header(out, "jvm_memory_used_bytes", "Used JVM memory, by area.", "gauge");
		out.append("jvm_memory_used_bytes{area=\"heap\"} ").append(memory.getHeapMemoryUsage().getUsed()).append('\n');
		out.append("jvm_memory_used_bytes{area=\"nonheap\"} ").append(memory.getNonHeapMemoryUsage().getUsed())
				.append('\n');
		header(out, "jvm_memory_max_bytes", "Maximum JVM memory, by area (-1: no limit).", "gauge");
		out.append("jvm_memory_max_bytes{area=\"heap\"} ").append(memory.getHeapMemoryUsage().getMax()).append('\n');
		out.append("jvm_memory_max_bytes{area=\"nonheap\"} ").append(memory.getNonHeapMemoryUsage().getMax())
				.append('\n');

		List<BufferPoolMXBean> pools = ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class);
		header(out, "jvm_buffer_pool_used_bytes", "Memory used by NIO buffer pools (direct, mapped).", "gauge");
		for (BufferPoolMXBean pool : pools) {
			out.append("jvm_buffer_pool_used_bytes{pool=\"").append(escape(pool.getName())).append("\"} ")
					.append(pool.getMemoryUsed()).append('\n');
		}

		header(out, "jvm_threads_live", "Live JVM threads.", "gauge");
		out.append("jvm_threads_live ").append(ManagementFactory.getThreadMXBean().getThreadCount()).append('\n');

		header(out, "jvm_gc_collection_seconds_total", "Time spent in garbage collection, by collector.", "counter");
		List<GarbageCollectorMXBean> gcs = new ArrayList<>(ManagementFactory.getGarbageCollectorMXBeans());
		for (GarbageCollectorMXBean gc : gcs) {
			out.append("jvm_gc_collection_seconds_total{gc=\"").append(escape(gc.getName())).append("\"} ")
					.append(number(Math.max(0, gc.getCollectionTime()) / 1000.0)).append('\n');
		}

		OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
		if (os instanceof com.sun.management.UnixOperatingSystemMXBean unix) {
			header(out, "process_open_fds", "Open file descriptors of the server process.", "gauge");
			out.append("process_open_fds ").append(unix.getOpenFileDescriptorCount()).append('\n');
			header(out, "process_max_fds", "Maximum open file descriptors of the server process.", "gauge");
			out.append("process_max_fds ").append(unix.getMaxFileDescriptorCount()).append('\n');
		}
		if (os instanceof com.sun.management.OperatingSystemMXBean sun) {
			header(out, "process_cpu_seconds_total", "CPU time used by the server process.", "counter");
			out.append("process_cpu_seconds_total ").append(number(Math.max(0, sun.getProcessCpuTime()) / 1e9))
					.append('\n');
		}
		header(out, "process_uptime_seconds", "Seconds since the server started.", "gauge");
		out.append("process_uptime_seconds ").append((System.currentTimeMillis() - startedMs) / 1000).append('\n');
	}

	private static void header(StringBuilder out, String name, String help, String type) {
		out.append("# HELP ").append(name).append(' ').append(help).append('\n');
		out.append("# TYPE ").append(name).append(' ').append(type).append('\n');
	}

	private static <V> Map<String, V> sorted(Map<String, V> map) {
		return new TreeMap<>(map);
	}

	/** A label value with {@code \}, {@code "} and new lines escaped. */
	static String escape(String value) {
		return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
	}

	static String number(double value) {
		if (value == Math.rint(value) && Math.abs(value) < 1e15) {
			return Long.toString((long) value);
		}
		return String.format(Locale.ROOT, "%s", value);
	}
}
