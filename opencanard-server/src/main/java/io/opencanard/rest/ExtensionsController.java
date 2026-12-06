package io.opencanard.rest;

import java.util.List;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import io.javalin.http.BadRequestResponse;
import io.javalin.http.Context;
import io.javalin.http.ForbiddenResponse;
import io.javalin.http.NotFoundResponse;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiParam;
import io.javalin.openapi.OpenApiResponse;
import io.javalin.openapi.OpenApiSecurity;
import io.opencanard.extensions.ExtensionService;
import io.opencanard.user.NotAllowedException;
import io.opencanard.user.NotFoundException;
import io.opencanard.user.RoleService;

/**
 * The DuckDB extensions behind the console's Administration &gt; Extensions ({@code /management/extensions}): list,
 * install and uninstall. See {@link ExtensionService}. Admin role only.
 */
public class ExtensionsController {

	private static final Logger logger = LogManager.getLogger(ExtensionsController.class);

	private final ExtensionService extensions;

	public ExtensionsController(ExtensionService extensions) {
		this.extensions = extensions;
	}

	@OpenApi(path = "/management/extensions", methods = HttpMethod.GET, summary = "List DuckDB extensions",
			description = "Every extension of duckdb_extensions(): [{name, installed, loaded, version, installPath, "
					+ "installMode, installedFrom, description, builtIn, removable}]. 'installed' is shared by every "
					+ "database of the server; 'loaded' is for the metadata database. Requires the admin role.",
			security = { @OpenApiSecurity(name = "basicAuth") }, tags = { "Management" },
			responses = { @OpenApiResponse(status = "200", description = "List of extensions"),
					@OpenApiResponse(status = "403", description = "User does not have the admin role") })
	public void list(Context ctx) {
		requireAdmin(ctx);
		try {
			ctx.json(extensions.list());
		} catch (Exception e) {
			logger.error("Failed to list the DuckDB extensions", e);
			ctx.status(500).json(Map.of("title", "The extensions could not be listed: " + e.getMessage()));
		}
	}

	@OpenApi(path = "/management/extensions/{name}", methods = HttpMethod.PUT, summary = "Install a DuckDB extension",
			description = "Runs INSTALL <name>, which downloads the extension from DuckDB's repository. Installing an "
					+ "installed extension does nothing. Answers the extension. Requires the admin role.",
			security = { @OpenApiSecurity(name = "basicAuth") }, tags = { "Management" },
			pathParams = { @OpenApiParam(name = "name", required = true, description = "For example tpch") },
			responses = { @OpenApiResponse(status = "200", description = "The extension"),
					@OpenApiResponse(status = "400", description = "DuckDB could not install it"),
					@OpenApiResponse(status = "403", description = "User does not have the admin role"),
					@OpenApiResponse(status = "404", description = "DuckDB has no such extension") })
	public void install(Context ctx) {
		requireAdmin(ctx);
		String name = ctx.pathParam("name");
		try {
			ctx.json(extensions.install(name, ctx.attribute("username")));
		} catch (NotFoundException e) {
			throw new NotFoundResponse(e.getMessage());
		} catch (java.sql.SQLException e) {
			logger.warn("Installing the extension '{}' failed: {}", name, e.getMessage());
			throw new BadRequestResponse("DuckDB could not install '" + name + "': " + e.getMessage());
		} catch (Exception e) {
			logger.error("Installing the extension '{}' failed", name, e);
			ctx.status(500).json(Map.of("title", "The extension could not be installed: " + e.getMessage()));
		}
	}

	@OpenApi(path = "/management/extensions/{name}/load", methods = HttpMethod.POST,
			summary = "Load a DuckDB extension in the metadata database",
			description = "Runs LOAD <name> in the metadata database, which admins query. It stays loaded until the server "
					+ "restarts (DuckDB cannot unload). Users load extensions in their own database with the privilege "
					+ "LOAD_EXTENSIONS. Answers the extension. Requires the admin role.",
			security = { @OpenApiSecurity(name = "basicAuth") }, tags = { "Management" },
			pathParams = { @OpenApiParam(name = "name", required = true) },
			responses = { @OpenApiResponse(status = "200", description = "The extension"),
					@OpenApiResponse(status = "400", description = "Not installed, or DuckDB could not load it"),
					@OpenApiResponse(status = "403", description = "User does not have the admin role"),
					@OpenApiResponse(status = "404", description = "DuckDB has no such extension") })
	public void load(Context ctx) {
		requireAdmin(ctx);
		String name = ctx.pathParam("name");
		try {
			ctx.json(extensions.load(name, ctx.attribute("username")));
		} catch (NotFoundException e) {
			throw new NotFoundResponse(e.getMessage());
		} catch (NotAllowedException e) {
			throw new BadRequestResponse(e.getMessage());
		} catch (java.sql.SQLException e) {
			throw new BadRequestResponse("DuckDB could not load '" + name + "': " + e.getMessage());
		} catch (Exception e) {
			logger.error("Loading the extension '{}' failed", name, e);
			ctx.status(500).json(Map.of("title", "The extension could not be loaded: " + e.getMessage()));
		}
	}

	@OpenApi(path = "/management/extensions/{name}", methods = HttpMethod.DELETE,
			summary = "Uninstall a DuckDB extension",
			description = "Removes the extension file from DuckDB's extension directory (DuckDB has no UNINSTALL). "
					+ "Built-in extensions cannot be removed. A database that has it loaded keeps it until it is closed. "
					+ "Answers the extension. Requires the admin role.",
			security = { @OpenApiSecurity(name = "basicAuth") }, tags = { "Management" },
			pathParams = { @OpenApiParam(name = "name", required = true) },
			responses = { @OpenApiResponse(status = "200", description = "The extension"),
					@OpenApiResponse(status = "400", description = "Built in, or installed outside the extension directory"),
					@OpenApiResponse(status = "403", description = "User does not have the admin role"),
					@OpenApiResponse(status = "404", description = "DuckDB has no such extension") })
	public void uninstall(Context ctx) {
		requireAdmin(ctx);
		String name = ctx.pathParam("name");
		try {
			ctx.json(extensions.uninstall(name, ctx.attribute("username")));
		} catch (NotFoundException e) {
			throw new NotFoundResponse(e.getMessage());
		} catch (NotAllowedException e) {
			throw new BadRequestResponse(e.getMessage());
		} catch (Exception e) {
			logger.error("Uninstalling the extension '{}' failed", name, e);
			ctx.status(500).json(Map.of("title", "The extension could not be uninstalled: " + e.getMessage()));
		}
	}

	/** Throws 403 unless the authenticated user (set by AuthMiddleware from the users tables) has the admin role. */
	private static void requireAdmin(Context ctx) {
		List<String> userRoles = ctx.attribute("userRoles");
		if (userRoles == null || !userRoles.contains(RoleService.ADMIN)) {
			throw new ForbiddenResponse("You need the ADMIN role to perform this action.");
		}
	}
}
