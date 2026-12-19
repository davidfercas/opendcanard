package io.opencanard.rest;

import java.sql.Connection;
import java.util.LinkedHashMap;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiParam;
import io.javalin.openapi.OpenApiResponse;
import io.javalin.openapi.OpenApiSecurity;
import io.opencanard.user.NotAllowedException;
import io.opencanard.user.NotFoundException;
import io.opencanard.user.Privileges;
import io.opencanard.user.UserConnections;

/**
 * The console's Extensions menu ({@code /api/extensions}): a user with the privilege
 * {@link Privileges#LOAD_EXTENSIONS} chooses which installed DuckDB extensions are loaded in its own database (#37).
 * See {@link io.opencanard.user.UserExtensions}. Admins use the metadata database and Administration &gt; Extensions instead.
 */
public class UserExtensionsController {

	private static final Logger logger = LogManager.getLogger(UserExtensionsController.class);

	private final UserConnections userConnections;

	public UserExtensionsController(UserConnections userConnections) {
		this.userConnections = userConnections;
	}

	@OpenApi(path = "/api/extensions", methods = HttpMethod.GET, summary = "My DuckDB extensions",
			description = "The extensions installed on the server, as seen in the user's database: {extensions: [{name, "
					+ "description, version, builtIn, loaded, enabled}]}. 'enabled' ones are loaded on every connection. "
					+ "Requires the privilege LOAD_EXTENSIONS.",
			security = { @OpenApiSecurity(name = "basicAuth") }, tags = { "Console" },
			responses = { @OpenApiResponse(status = "200", description = "The extensions"),
					@OpenApiResponse(status = "403", description = "No privilege LOAD_EXTENSIONS, or an admin") })
	public void list(Context ctx) {
		String login = ctx.attribute("username");
		if (!check(ctx, login)) {
			return;
		}
		try (Connection conn = userConnections.open(login)) {
			// the connection opens the database (loading the user's extensions) so 'loaded' is current
			ctx.json(Map.of("extensions", userConnections.extensions().list(login)));
		} catch (Exception e) {
			fail(ctx, "list", null, login, e);
		}
	}

	@OpenApi(path = "/api/extensions/{name}", methods = HttpMethod.PUT, summary = "Load an extension, now and always",
			description = "Remembers the installed extension and opens the user's database again with it loaded: it is "
					+ "loaded on every connection from now on. When queries of the user are still running, the database "
					+ "is opened again once they finish ('pending'). Requires the privilege LOAD_EXTENSIONS.",
			security = { @OpenApiSecurity(name = "basicAuth") }, tags = { "Console" },
			pathParams = { @OpenApiParam(name = "name", required = true, description = "For example tpch") },
			responses = { @OpenApiResponse(status = "200", description = "The extension (with 'pending' or 'warning')"),
					@OpenApiResponse(status = "400", description = "Built in"),
					@OpenApiResponse(status = "403", description = "No privilege LOAD_EXTENSIONS, or an admin"),
					@OpenApiResponse(status = "404", description = "No installed extension has that name") })
	public void enable(Context ctx) {
		String login = ctx.attribute("username");
		String name = ctx.pathParam("name");
		if (!check(ctx, login)) {
			return;
		}
		try {
			userConnections.extensions().enable(login, name);
			answer(ctx, login, name, true);
		} catch (Exception e) {
			fail(ctx, "load", name, login, e);
		}
	}

	@OpenApi(path = "/api/extensions/{name}", methods = HttpMethod.DELETE, summary = "Stop loading an extension",
			description = "Forgets the extension and opens the user's database again without it (DuckDB cannot unload "
					+ "an extension from an open database). When queries of the user are still running, that happens once "
					+ "they finish ('pending'). Requires the privilege LOAD_EXTENSIONS.",
			security = { @OpenApiSecurity(name = "basicAuth") }, tags = { "Console" },
			pathParams = { @OpenApiParam(name = "name", required = true) },
			responses = { @OpenApiResponse(status = "200", description = "The extension (with 'pending')"),
					@OpenApiResponse(status = "403", description = "No privilege LOAD_EXTENSIONS, or an admin"),
					@OpenApiResponse(status = "404", description = "No installed extension has that name") })
	public void disable(Context ctx) {
		String login = ctx.attribute("username");
		String name = ctx.pathParam("name");
		if (!check(ctx, login)) {
			return;
		}
		try {
			userConnections.extensions().disable(login, name);
			answer(ctx, login, name, false);
		} catch (Exception e) {
			fail(ctx, "unload", name, login, e);
		}
	}

	/**
	 * Answers the extension as the user's database now has it. The connection opened here reopens the database with
	 * the new list of extensions; when running queries still hold it, the change is saved but applies once they
	 * finish: the answer then has {@code pending}.
	 */
	private void answer(Context ctx, String login, String name, boolean enabled) throws Exception {
		Map<String, Object> out;
		try (Connection conn = userConnections.open(login)) {
			out = new LinkedHashMap<>(userConnections.extensions().find(login, name));
		} catch (java.sql.SQLException e) {
			logger.info("'{}' changed extension {}; the database reopens later: {}", login, name, e.getMessage());
			out = new LinkedHashMap<>();
			out.put("name", name);
			out.put("enabled", enabled);
			out.put("loaded", !enabled);
			out.put("pending", "Saved. Your database is busy with running queries: the change applies when they finish.");
			ctx.json(out);
			return;
		}
		if (enabled && !Boolean.TRUE.equals(out.get("loaded"))) {
			out.put("warning", "Saved, but DuckDB could not load it. Ask an admin to check the extension.");
		}
		ctx.json(out);
	}

	/** Answers 403 and returns false unless the login is a non-admin with the privilege. */
	private boolean check(Context ctx, String login) {
		try {
			if (userConnections.worksOnMetadata(login)) {
				error(ctx, 403, "Admins use the metadata database: manage extensions in Administration › Extensions.");
				return false;
			}
			if (!userConnections.extensions().allowed(login)) {
				error(ctx, 403, "You need the privilege LOAD_EXTENSIONS to choose extensions. Ask an admin.");
				return false;
			}
			return true;
		} catch (Exception e) {
			logger.error("Cannot read the privileges of '{}'", login, e);
			error(ctx, 500, "Your privileges could not be read: " + e.getMessage());
			return false;
		}
	}

	private static void fail(Context ctx, String action, String name, String login, Exception e) {
		if (e instanceof NotFoundException) {
			error(ctx, 404, e.getMessage());
		} else if (e instanceof NotAllowedException) {
			error(ctx, 400, e.getMessage());
		} else if (e instanceof UserConnections.NoDatabaseException) {
			error(ctx, 403, e.getMessage());
		} else if (e instanceof java.sql.SQLException && name != null) {
			logger.warn("'{}' cannot {} {}: {}", login, action, name, e.getMessage());
			error(ctx, 400, "DuckDB could not " + action + " '" + name + "': " + e.getMessage());
		} else {
			logger.error("'{}' cannot {} extension {}", login, action, name, e);
			error(ctx, 500, e.getMessage());
		}
	}

	private static void error(Context ctx, int status, String message) {
		Map<String, Object> body = new LinkedHashMap<>();
		body.put("title", message);
		body.put("status", status);
		ctx.status(status).json(body);
	}
}
