package io.opencanard.rest;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import io.javalin.http.BadRequestResponse;
import io.javalin.http.Context;
import io.javalin.http.ForbiddenResponse;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiResponse;
import io.javalin.openapi.OpenApiSecurity;
import io.opencanard.settings.ServerSettings;
import io.opencanard.user.RoleService;

/**
 * The server-wide resource settings behind the console's Administration &gt; DuckDB settings
 * ({@code /management/settings}): DuckDB memory limit, threads and temporary directory of every database, query timeout
 * and the number of queries that may run at once. See {@link ServerSettings}. Admin role only.
 */
public class SettingsController {

	private static final Logger logger = LogManager.getLogger(SettingsController.class);

	private final ServerSettings settings;

	public SettingsController(ServerSettings settings) {
		this.settings = settings;
	}

	@OpenApi(path = "/management/settings", methods = HttpMethod.GET, summary = "List the server settings",
			description = "The resource settings that apply to every user: [{name, group, label, description, kind, "
					+ "value (set from the console, or null), effective (in force, \"\" for the default), source "
					+ "(console, properties or default), property, propertyValue, default, min, max, updatedAt, "
					+ "updatedBy}]. Requires the admin role.",
			security = { @OpenApiSecurity(name = "basicAuth") }, tags = { "Management" },
			responses = { @OpenApiResponse(status = "200", description = "{settings: [...]}"),
					@OpenApiResponse(status = "403", description = "User does not have the admin role") })
	public void list(Context ctx) {
		requireAdmin(ctx);
		ctx.json(Map.of("settings", settings.describe()));
	}

	@OpenApi(path = "/management/settings", methods = HttpMethod.PUT, summary = "Change server settings",
			description = "Changes the settings given in {\"values\": {\"memory_limit\": \"4GB\", \"threads\": 4, ...}}. "
					+ "An empty value (\"\" or null) removes the console's value, so opencanard.properties or the default "
					+ "applies again. All values are checked first: one invalid value changes nothing. DuckDB settings "
					+ "apply right away to every open database, the query limits to the next query (the timeout also to "
					+ "the queries running now). 'warnings' lists databases that take the new values only when they are "
					+ "opened again. Requires the admin role.",
			security = { @OpenApiSecurity(name = "basicAuth") }, tags = { "Management" },
			responses = { @OpenApiResponse(status = "200", description = "{settings: [...], warnings: [...]}"),
					@OpenApiResponse(status = "400", description = "Unknown setting or invalid value"),
					@OpenApiResponse(status = "403", description = "User does not have the admin role") })
	public void update(Context ctx) {
		requireAdmin(ctx);
		Map<String, Object> values = values(ctx);
		try {
			List<String> warnings = settings.update(values, ctx.attribute("username"));
			Map<String, Object> out = new LinkedHashMap<>();
			out.put("settings", settings.describe());
			out.put("warnings", warnings);
			ctx.json(out);
		} catch (IllegalArgumentException e) {
			throw new BadRequestResponse(e.getMessage());
		} catch (Exception e) {
			logger.error("Failed to change the server settings", e);
			ctx.status(500).json(Map.of("title", "The settings could not be changed: " + e.getMessage()));
		}
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> values(Context ctx) {
		Map<String, Object> body;
		try {
			body = ctx.bodyAsClass(Map.class);
		} catch (Exception e) {
			throw new BadRequestResponse("The body must be a JSON object like {\"values\": {\"threads\": 4}}");
		}
		Object v = body == null ? null : body.get("values");
		if (!(v instanceof Map)) {
			throw new BadRequestResponse("The body must be a JSON object like {\"values\": {\"threads\": 4}}");
		}
		return (Map<String, Object>) v;
	}

	/** Throws 403 unless the authenticated user (set by AuthMiddleware from the users tables) has the admin role. */
	private static void requireAdmin(Context ctx) {
		List<String> userRoles = ctx.attribute("userRoles");
		if (userRoles == null || !userRoles.contains(RoleService.ADMIN)) {
			throw new ForbiddenResponse("You need the ADMIN role to perform this action.");
		}
	}
}
