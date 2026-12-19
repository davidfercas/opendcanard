package io.opencanard.rest;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.Base64;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import io.javalin.Javalin;
import io.opencanard.TestMetadata;
import io.opencanard.auth.JwtTokens;
import io.opencanard.auth.JwtTokensTest;
import io.opencanard.user.User;

/**
 * The access rules of the REST API (#19, #25): every {@code /management/*} endpoint answers 401 without credentials and
 * 403 to a signed-in user without the {@code admin} role, and every console endpoint ({@code /api/*}) needs a login.
 * <p>
 * The routes are the real {@link RestRoutes}; the controllers get only the metadata database, which is enough because
 * the access checks run before any of them does its work.
 */
class ManagementRoutesTest {

	private static Connection metadata;
	private static Javalin app;
	private static String base;
	private static final HttpClient HTTP = HttpClient.newHttpClient();

	/** Every management route, as registered in {@link RestRoutes#register}. */
	static Stream<String[]> managementRoutes() {
		return Stream.of(new String[][] { //
				{ "GET", "/management/databases" }, //
				{ "GET", "/management/schemas" }, //
				{ "GET", "/management/users" }, //
				{ "POST", "/management/users" }, //
				{ "PUT", "/management/users/alice/roles" }, //
				{ "PUT", "/management/users/alice/password" }, //
				{ "DELETE", "/management/users/alice" }, //
				{ "GET", "/management/roles" }, //
				{ "POST", "/management/roles" }, //
				{ "PUT", "/management/roles/analysts" }, //
				{ "DELETE", "/management/roles/analysts" }, //
				{ "GET", "/management/privileges" }, //
				{ "PUT", "/management/users/alice/privileges/READ_ONLY" }, //
				{ "DELETE", "/management/users/alice/privileges/READ_ONLY" }, //
				{ "PUT", "/management/roles/user/privileges/READ_ONLY" }, //
				{ "DELETE", "/management/roles/user/privileges/READ_ONLY" }, //
				{ "GET", "/management/settings" }, //
				{ "PUT", "/management/settings" }, //
				{ "GET", "/management/extensions" }, //
				{ "PUT", "/management/extensions/tpch" }, //
				{ "DELETE", "/management/extensions/tpch" }, //
				{ "POST", "/management/extensions/tpch/load" }, //
				{ "POST", "/management/shutdown" } });
	}

	/** Console routes: any role, but a login. */
	static Stream<String[]> consoleRoutes() {
		return Stream.of(new String[][] { //
				{ "GET", "/api/session" }, { "PUT", "/api/me/password" }, { "GET", "/api/catalog" },
				{ "POST", "/api/query" }, { "GET", "/api/queries" }, { "POST", "/api/queries/abc12345/cancel" },
				{ "GET", "/api/storages" }, { "GET", "/api/sources" }, { "GET", "/api/extensions" },
				{ "GET", "/api/tpch" } });
	}

	@BeforeAll
	static void start() throws Exception {
		JwtTokens.configure(JwtTokensTest.SECRET, 60);
		metadata = TestMetadata.create();
		TestMetadata.addUser(metadata, "admin", "admin-password", "admin");
		TestMetadata.addUser(metadata, "bob", "bob-password", "user");

		OpenCanardApiController controller = new OpenCanardApiController(null, metadata, null);
		RestRoutes routes = new RestRoutes(controller, new ConsoleController(null, null),
				new StorageController(null, null), new AdminController(metadata, null), new SettingsController(null),
				new ExtensionsController(null), new UserExtensionsController(null), new SourcesController(null),
				new AccountController(null, controller), new TpchController(null, null, null),
				new AuthMiddleware(controller));
		int port;
		try (ServerSocket free = new ServerSocket(0)) {
			port = free.getLocalPort();
		}
		app = Javalin.create(config -> routes.register(config.routes));
		app.start("127.0.0.1", port);
		base = "http://127.0.0.1:" + port;
	}

	@AfterAll
	static void stop() throws Exception {
		if (app != null) {
			app.stop();
		}
		metadata.close();
	}

	private static int call(String method, String path, String authorization) throws Exception {
		HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + path)).method(method,
				method.equals("GET") || method.equals("DELETE") ? HttpRequest.BodyPublishers.noBody()
						: HttpRequest.BodyPublishers.ofString("{}"));
		request.header("Content-Type", "application/json");
		if (authorization != null) {
			request.header("Authorization", authorization);
		}
		return HTTP.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
	}

	private static String basic(String user, String password) {
		return "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
	}

	@ParameterizedTest(name = "{0} {1}")
	@MethodSource("managementRoutes")
	void managementNeedsCredentials(String method, String path) throws Exception {
		assertEquals(401, call(method, path, null));
		assertEquals(401, call(method, path, basic("bob", "wrong")));
		assertEquals(401, call(method, path, "Bearer not.a.token"));
	}

	@ParameterizedTest(name = "{0} {1}")
	@MethodSource("managementRoutes")
	void managementNeedsTheAdminRole(String method, String path) throws Exception {
		assertEquals(403, call(method, path, basic("bob", "bob-password")));
		String bobJwt = JwtTokens.issue(new User("bob", "", List.of("user")));
		assertEquals(403, call(method, path, "Bearer " + bobJwt));
	}

	@Test
	void aTokenClaimingTheAdminRoleDoesNotMakeAnAdmin() throws Exception {
		// roles come from the database, not from the token
		String forgedRoles = JwtTokens.issue(new User("bob", "", List.of("admin")));
		assertEquals(403, call("GET", "/management/users", "Bearer " + forgedRoles));
	}

	@ParameterizedTest(name = "{0} {1}")
	@MethodSource("consoleRoutes")
	void consoleNeedsALogin(String method, String path) throws Exception {
		assertEquals(401, call(method, path, null));
	}

	@Test
	void healthAndLoginArePublic() throws Exception {
		assertEquals(200, call("GET", "/health", null));
		assertEquals(401, call("POST", "/api/login", null)); // the body {} has no credentials
	}
}
