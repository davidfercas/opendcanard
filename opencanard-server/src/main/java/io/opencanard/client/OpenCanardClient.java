package io.opencanard.client;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
 * OpenCanardClient [options] basic &lt;user&gt; &lt;password&gt; &lt;sql&gt;
 * OpenCanardClient [options] token &lt;token&gt; &lt;sql&gt;
 * </pre>
 */
public class OpenCanardClient implements AutoCloseable {

    private static final String DEFAULT_HOST = "localhost";
    private static final int DEFAULT_PORT = 8815;

    private final BufferAllocator allocator;
    private final FlightClient client;
    private final CallOption auth;

    /**
     * TLS options of the connection.
     *
     * @param enabled    connect with {@code grpc+tls://}
     * @param rootCerts  PEM file with the CA to trust (private CA), or {@code null} for the JVM trust store
     * @param clientCert PEM file with the client certificate (mutual TLS), or {@code null}
     * @param clientKey  PEM file with the client's PKCS#8 key (mutual TLS), or {@code null}
     */
    public record Tls(boolean enabled, String rootCerts, String clientCert, String clientKey) {
        public static final Tls OFF = new Tls(false, null, null, null);
    }

    public OpenCanardClient(String host, int port, CallOption auth) throws IOException {
        this(host, port, auth, Tls.OFF);
    }

    public OpenCanardClient(String host, int port, CallOption auth, Tls tls) throws IOException {
        Location location = tls.enabled() ? Location.forGrpcTls(host, port) : Location.forGrpcInsecure(host, port);
        this.allocator = new RootAllocator(Long.MAX_VALUE);
        try {
            FlightClient.Builder builder = FlightClient.builder(allocator, location);
            if (tls.enabled()) {
                if (tls.rootCerts() != null) {
                    builder.trustedCertificates(new ByteArrayInputStream(Files.readAllBytes(Path.of(tls.rootCerts()))));
                }
                if (tls.clientCert() != null) {
                    builder.clientCertificate(
                            new ByteArrayInputStream(Files.readAllBytes(Path.of(tls.clientCert()))),
                            new ByteArrayInputStream(Files.readAllBytes(Path.of(tls.clientKey()))));
                }
            }
            this.client = builder.build();
        } catch (IOException | RuntimeException e) {
            allocator.close();
            throw e;
        }
        this.auth = auth;
    }

    /** Client that authenticates with Basic user/password. */
    public static OpenCanardClient withBasicAuth(String host, int port, String user, String password, Tls tls)
            throws IOException {
        return new OpenCanardClient(host, port, createBasicAuthOption(user, password), tls);
    }

    /** Client that authenticates with a Bearer token (Flight token or REST JWT). */
    public static OpenCanardClient withToken(String host, int port, String token, Tls tls) throws IOException {
        return new OpenCanardClient(host, port, createBearerTokenOption(token), tls);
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
        System.err.println("  java -cp <classpath> " + cls + " [options] basic <user> <password> <sql>");
        System.err.println("  java -cp <classpath> " + cls + " [options] token <token> <sql>");
        System.err.println();
        System.err.println("Modes:");
        System.err.println("  basic   authenticate with user and password");
        System.err.println("  token   authenticate with a Bearer token (Flight token or the JWT from POST /api/login)");
        System.err.println();
        System.err.println("Options (before the mode):");
        System.err.println("  --host <host>            server host (default: " + DEFAULT_HOST + ")");
        System.err.println("  --port <port>            Flight port (default: " + DEFAULT_PORT + ")");
        System.err.println("  --tls                    connect with TLS (grpc+tls://)");
        System.err.println("  --tls-root-certs <pem>   CA to trust, for a private CA (implies --tls; default: the JVM trust store)");
        System.err.println("  --client-cert <pem>      client certificate for mutual TLS (implies --tls, needs --client-key)");
        System.err.println("  --client-key <pem>       client PKCS#8 private key for mutual TLS");
        System.err.println("  --help                   show this help");
        System.err.println();
        System.err.println("Quote the SQL (and any password with spaces or special characters), e.g.:");
        System.err.println("  java -cp <classpath> " + cls + " basic admin 'secret' \"SELECT 42 AS answer\"");
        System.err.println("  java -cp <classpath> " + cls + " --tls-root-certs ca.pem basic admin 'secret' \"SELECT 1\"");
    }

    private static void fail(String message) {
        if (message != null) {
            System.err.println("Error: " + message);
            System.err.println();
        }
        printUsage();
        System.exit(1);
    }

    /** The value after option {@code args[i]}, or a usage error. */
    private static String value(String[] args, int i) {
        if (i + 1 >= args.length || args[i + 1].isBlank()) {
            fail(args[i] + " needs a value");
        }
        return args[i + 1];
    }

    public static void main(String[] args) throws Exception {
        String host = DEFAULT_HOST;
        int port = DEFAULT_PORT;
        boolean tls = false;
        String rootCerts = null;
        String clientCert = null;
        String clientKey = null;
        List<String> positional = new ArrayList<>();

        // Options first, the rest are positional (so a password starting with "--" still works)
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (!positional.isEmpty()) {
                positional.add(arg);
                continue;
            }
            switch (arg) {
                case "--help":
                case "-h":
                    printUsage();
                    System.exit(0);
                    break;
                case "--host":
                    host = value(args, i++);
                    break;
                case "--port":
                    try {
                        port = Integer.parseInt(value(args, i++));
                    } catch (NumberFormatException e) {
                        fail("--port must be a number");
                    }
                    break;
                case "--tls":
                    tls = true;
                    break;
                case "--tls-root-certs":
                    rootCerts = value(args, i++);
                    tls = true;
                    break;
                case "--client-cert":
                    clientCert = value(args, i++);
                    tls = true;
                    break;
                case "--client-key":
                    clientKey = value(args, i++);
                    tls = true;
                    break;
                default:
                    if (arg.startsWith("--")) {
                        fail("unknown option " + arg);
                    }
                    positional.add(arg);
            }
        }

        if ((clientCert == null) != (clientKey == null)) fail("--client-cert and --client-key go together");
        if (positional.isEmpty()) fail(null);

        String mode = positional.get(0).toLowerCase();
        String sql;
        String user = null;
        String password = null;
        String token = null;

        switch (mode) {
            case "basic":
                if (positional.size() != 4) fail("basic needs exactly: <user> <password> <sql>");
                user = positional.get(1);
                password = positional.get(2);
                sql = positional.get(3);
                if (user.isEmpty()) fail("user must not be empty");
                break;
            case "token":
                if (positional.size() != 3) fail("token needs exactly: <token> <sql>");
                token = positional.get(1);
                sql = positional.get(2);
                if (token.isEmpty()) fail("token must not be empty");
                break;
            default:
                fail("unknown mode '" + positional.get(0) + "' (use 'basic' or 'token')");
                return; // unreachable, keeps the compiler happy
        }

        if (sql.isBlank()) fail("sql must not be empty");

        Tls tlsOptions = new Tls(tls, rootCerts, clientCert, clientKey);
        try (OpenCanardClient c = token != null ? withToken(host, port, token, tlsOptions)
                : withBasicAuth(host, port, user, password, tlsOptions)) {
            c.query(sql);
        }
    }
}
