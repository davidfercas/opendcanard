package io.opencanard.client;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import org.apache.arrow.flight.CallHeaders;
import org.apache.arrow.flight.CallOption;
import org.apache.arrow.flight.FlightCallHeaders;
import org.apache.arrow.flight.FlightClient;
import org.apache.arrow.flight.FlightDescriptor;
import org.apache.arrow.flight.FlightEndpoint;
import org.apache.arrow.flight.FlightInfo;
import org.apache.arrow.flight.FlightStream;
import org.apache.arrow.flight.HeaderCallOption;
import org.apache.arrow.flight.Location;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.VectorSchemaRoot;

/**
 * Small command-line Flight client for OpenCanard.
 *
 * <pre>
 * OpenCanardClient [--host &lt;host&gt;] [--port &lt;port&gt;] basic &lt;user&gt; &lt;password&gt; &lt;sql&gt;
 * OpenCanardClient [--host &lt;host&gt;] [--port &lt;port&gt;] token &lt;token&gt; &lt;sql&gt;
 * </pre>
 */
public class OpenCanardClient implements AutoCloseable {

    private static final String DEFAULT_HOST = "localhost";
    private static final int DEFAULT_PORT = 8815;

    private final BufferAllocator allocator;
    private final FlightClient client;
    private final CallOption auth;

    public OpenCanardClient(String host, int port, CallOption auth) {
        this.allocator = new RootAllocator(Long.MAX_VALUE);
        Location location = Location.forGrpcInsecure(host, port);
        this.client = FlightClient.builder(allocator, location).build();
        this.auth = auth;
    }

    /** Client that authenticates with Basic user/password. */
    public static OpenCanardClient withBasicAuth(String host, int port, String user, String password) {
        return new OpenCanardClient(host, port, createBasicAuthOption(user, password));
    }

    /** Client that authenticates with a Bearer token (Flight token or REST JWT). */
    public static OpenCanardClient withToken(String host, int port, String token) {
        return new OpenCanardClient(host, port, createBearerTokenOption(token));
    }

    public void query(String sql) throws Exception {
        FlightDescriptor descriptor = FlightDescriptor.command(sql.getBytes(StandardCharsets.UTF_8));

        FlightInfo info = client.getInfo(descriptor, auth);

        for (FlightEndpoint endpoint : info.getEndpoints()) {
            try (FlightStream stream = client.getStream(endpoint.getTicket(), auth)) {
                VectorSchemaRoot root = stream.getRoot();
                while (stream.next()) {
                    System.out.println(root.contentToTSVString());
                }
            }
        }
    }

    @Override
    public void close() {
        try {
            client.close();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        allocator.close();
    }

    /** Creates a CallOption for Basic Authentication (user/password). */
    private static CallOption createBasicAuthOption(String user, String pass) {
        String combined = user + ":" + pass;
        String encoded = Base64.getEncoder().encodeToString(combined.getBytes(StandardCharsets.UTF_8));
        CallHeaders headers = new FlightCallHeaders();
        headers.insert("Authorization", "Basic " + encoded);
        return new HeaderCallOption(headers);
    }

    /** Creates a CallOption for Bearer Token Authentication. */
    private static CallOption createBearerTokenOption(String token) {
        CallHeaders headers = new FlightCallHeaders();
        headers.insert("Authorization", "Bearer " + token);
        return new HeaderCallOption(headers);
    }

    // ------------------------------------------------------------------ command line

    private static void printUsage() {
        String cls = OpenCanardClient.class.getName();
        System.err.println("Usage:");
        System.err.println("  java -cp <classpath> " + cls + " [--host <host>] [--port <port>] basic <user> <password> <sql>");
        System.err.println("  java -cp <classpath> " + cls + " [--host <host>] [--port <port>] token <token> <sql>");
        System.err.println();
        System.err.println("Modes:");
        System.err.println("  basic   authenticate with user and password");
        System.err.println("  token   authenticate with a Bearer token (Flight token or the JWT from POST /api/login)");
        System.err.println();
        System.err.println("Options:");
        System.err.println("  --host  server host (default: " + DEFAULT_HOST + ")");
        System.err.println("  --port  Flight port (default: " + DEFAULT_PORT + ")");
        System.err.println("  --help  show this help");
        System.err.println();
        System.err.println("Quote the SQL (and any password with spaces or special characters), e.g.:");
        System.err.println("  java -cp <classpath> " + cls + " basic admin 'secret' \"SELECT 42 AS answer\"");
    }

    private static void fail(String message) {
        if (message != null) {
            System.err.println("Error: " + message);
            System.err.println();
        }
        printUsage();
        System.exit(1);
    }

    public static void main(String[] args) throws Exception {
        String host = DEFAULT_HOST;
        int port = DEFAULT_PORT;
        List<String> positional = new ArrayList<>();

        // Options first (--host, --port, --help), the rest are positional
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (positional.isEmpty() && (arg.equals("--help") || arg.equals("-h"))) {
                printUsage();
                System.exit(0);
            } else if (positional.isEmpty() && arg.equals("--host")) {
                if (i + 1 >= args.length) fail("--host needs a value");
                host = args[++i];
            } else if (positional.isEmpty() && arg.equals("--port")) {
                if (i + 1 >= args.length) fail("--port needs a value");
                try {
                    port = Integer.parseInt(args[++i]);
                } catch (NumberFormatException e) {
                    fail("--port must be a number");
                }
            } else {
                positional.add(arg);
            }
        }

        if (positional.isEmpty()) fail(null);

        String mode = positional.get(0).toLowerCase();
        OpenCanardClient client;
        String sql;

        switch (mode) {
            case "basic":
                if (positional.size() != 4) fail("basic needs exactly: <user> <password> <sql>");
                String user = positional.get(1);
                String password = positional.get(2);
                sql = positional.get(3);
                if (user.isEmpty()) fail("user must not be empty");
                client = withBasicAuth(host, port, user, password);
                break;
            case "token":
                if (positional.size() != 3) fail("token needs exactly: <token> <sql>");
                String token = positional.get(1);
                sql = positional.get(2);
                if (token.isEmpty()) fail("token must not be empty");
                client = withToken(host, port, token);
                break;
            default:
                fail("unknown mode '" + positional.get(0) + "' (use 'basic' or 'token')");
                return; // unreachable, keeps the compiler happy
        }

        if (sql.isBlank()) fail("sql must not be empty");

        try (OpenCanardClient c = client) {
            c.query(sql);
        }
    }
}