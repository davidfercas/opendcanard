package io.opencanard.auth;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.function.Consumer;

import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.ServerBuilder;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;

/**
 * Makes the client's address of an Arrow Flight call known to {@link FlightAuthenticator}, which Arrow's
 * authentication API does not give (#26).
 * <p>
 * A gRPC interceptor on the whole server runs before Flight's own interceptors, and those run the header
 * authenticator synchronously while the call starts; this interceptor keeps the address in a thread-local for that
 * time. Install it with {@link #builderConsumer()} as the {@code grpc.builderConsumer} transport hint of the
 * {@code FlightServer.Builder}. If the hint is not honoured, {@link #current()} answers {@code "unknown"} and only the
 * per-username limit applies.
 */
public final class FlightRemoteAddress implements ServerInterceptor {

	/** The transport hint of {@code FlightServer.Builder} that receives the Netty server builder. */
	public static final String BUILDER_CONSUMER_HINT = "grpc.builderConsumer";

	private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

	/** The value for the {@value #BUILDER_CONSUMER_HINT} transport hint. */
	public static Consumer<ServerBuilder<?>> builderConsumer() {
		return builder -> builder.intercept(new FlightRemoteAddress());
	}

	/** The address of the client whose call is being authenticated on this thread, or {@code "unknown"}. */
	public static String current() {
		String address = CURRENT.get();
		return address == null ? "unknown" : address;
	}

	@Override
	public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call, Metadata headers,
			ServerCallHandler<ReqT, RespT> next) {
		String previous = CURRENT.get();
		CURRENT.set(format(call.getAttributes().get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR)));
		try {
			return next.startCall(call, headers);
		} finally {
			if (previous == null) {
				CURRENT.remove();
			} else {
				CURRENT.set(previous);
			}
		}
	}

	/** The IP address alone (no port: every connection of a client has another one). */
	static String format(SocketAddress address) {
		if (address instanceof InetSocketAddress inet) {
			return inet.getAddress() != null ? inet.getAddress().getHostAddress() : inet.getHostString();
		}
		return address == null ? null : address.toString();
	}
}
