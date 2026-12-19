package io.opencanard.rest;

import io.javalin.config.RoutesConfig;

/**
 * The REST API route table. To add an endpoint, add a handler method to
 * {@link OpenCanardApiController} (with its {@code @OpenApi} annotation) and register it here.
 */
public class RestRoutes {

	private final OpenCanardApiController controller;
	private final AuthMiddleware authMiddleware;
	private final ConsoleController console;
	private final StorageController storages;
	private final AdminController admin;
	private final SettingsController settings;
	private final ExtensionsController extensions;
	private final UserExtensionsController userExtensions;
	private final SourcesController sources;
	private final AccountController account;
	private final TpchController tpch;

	public RestRoutes(OpenCanardApiController controller, ConsoleController console, StorageController storages,
			AdminController admin, SettingsController settings, ExtensionsController extensions,
			UserExtensionsController userExtensions, SourcesController sources, AccountController account,
			TpchController tpch, AuthMiddleware authMiddleware) {
		this.tpch = tpch;
		this.account = account;
		this.sources = sources;
		this.extensions = extensions;
		this.userExtensions = userExtensions;
		this.controller = controller;
		this.admin = admin;
		this.settings = settings;
		this.console = console;
		this.storages = storages;
		this.authMiddleware = authMiddleware;
	}

	private byte[] index;

	private synchronized byte[] indexPage() throws java.io.IOException {
		if (index == null) {
			try (java.io.InputStream in = RestRoutes.class.getResourceAsStream("/web/index.html")) {
				if (in == null) {
					throw new java.io.FileNotFoundException("web/index.html is not in the server jar");
				}
				index = in.readAllBytes();
			}
		}
		return index;
	}

	/**
	 * {@code GET /metrics}: off with {@code metrics.enabled=false} (404). Otherwise it needs the bearer token of
	 * {@code metrics.token}, for Prometheus, or the credentials of an admin.
	 */
	private void metrics(io.javalin.http.Context ctx) throws Exception {
		if ("false".equalsIgnoreCase(String.valueOf(io.opencanard.conf.Config.get("metrics.enabled")).trim())) {
			throw new io.javalin.http.NotFoundResponse("Metrics are turned off (metrics.enabled=false)");
		}
		String token = io.opencanard.conf.Config.get("metrics.token");
		String header = ctx.header("Authorization");
		boolean tokenOk = token != null && !token.isBlank() && header != null && java.security.MessageDigest.isEqual(
				("Bearer " + token.trim()).getBytes(java.nio.charset.StandardCharsets.UTF_8),
				header.trim().getBytes(java.nio.charset.StandardCharsets.UTF_8));
		if (!tokenOk) {
			authMiddleware.handle(ctx);
			java.util.List<String> roles = ctx.attribute("userRoles");
			if (roles == null || !roles.contains("admin")) {
				throw new io.javalin.http.ForbiddenResponse("The metrics need the admin role or the metrics token");
			}
		}
		ctx.contentType("text/plain; version=0.0.4; charset=utf-8");
		ctx.result(io.opencanard.metrics.Metrics.get().render());
	}

	/** Writes a change made through the REST API to the audit log: not reads, queries or sign-ins. */
	static void auditChange(io.javalin.http.Context ctx) {
		String method = ctx.req().getMethod();
		if (method.equals("GET") || method.equals("HEAD") || method.equals("OPTIONS")) {
			return;
		}
		String path = ctx.path();
		if (path.startsWith("/api/login") || path.startsWith("/api/query") || path.startsWith("/api/queries")) {
			return; // sign-ins and queries have their own audit events
		}
		io.opencanard.metrics.AuditLog.adminChange(ctx.attribute("username"), ctx.ip(), method, path,
				ctx.statusCode());
	}

	public void register(RoutesConfig routes) {

		// PUBLIC LOGIN: exchange credentials for a token
		routes.post("/api/login", controller::handleLogin);

		// MIDDLEWARE: every management route requires Basic credentials or a Bearer token
		routes.before("/management/*", authMiddleware);

		// PUBLIC: liveness and readiness (#29)
		routes.get("/health", controller::handleHealthCheck);
		routes.get("/ready", controller::handleReady);

		// METRICS (#29): Prometheus text format, for an admin or with Authorization: Bearer <metrics.token>
		routes.get("/metrics", this::metrics);

		// AUDIT (#29): every change made through the API, after it ran (request bodies are never logged)
		routes.after("/management/*", RestRoutes::auditChange);
		routes.after("/api/*", RestRoutes::auditChange);

		// WEB CONSOLE: the page itself is static (see RestApiServer); its API needs a login, any role
		routes.get("/", ctx -> ctx.redirect("/opencanard-console/"));
		// Javalin ignores trailing slashes, so "/opencanard-console" and "/opencanard-console/" reach the same handler: redirect only the
		// form without the slash (the page's relative links need it) and serve the page for the other.
		routes.get("/opencanard-console", ctx -> {
			if (!ctx.path().endsWith("/")) {
				ctx.redirect("/opencanard-console/");
				return;
			}
			ctx.contentType("text/html; charset=utf-8");
			ctx.result(indexPage());
		});
		// Every /api/* call needs a login, except /api/login itself (Javalin ignores a trailing slash, so drop it too)
		routes.before("/api/*", ctx -> {
			String path = ctx.path().endsWith("/") ? ctx.path().substring(0, ctx.path().length() - 1) : ctx.path();
			if (!path.equals("/api/login")) {
				authMiddleware.handle(ctx);
			}
		});
		routes.get("/api/session", console::session);
		routes.put("/api/me/password", account::changePassword);
		routes.get("/api/tpch", tpch::status);
		routes.post("/api/tpch", tpch::generate);
		routes.get("/api/extensions", userExtensions::list);
		routes.put("/api/extensions/{name}", userExtensions::enable);
		routes.delete("/api/extensions/{name}", userExtensions::disable);
		routes.get("/api/catalog", console::catalog);
		routes.get("/api/columns", console::columns);
		routes.get("/api/table", console::table);
		routes.post("/api/query", console::query);
		routes.get("/api/queries", console::runningQueries);
		routes.post("/api/queries/{id}/cancel", console::cancelQuery);

		// S3 STORAGES of the logged-in user
		routes.get("/api/sources", sources::list);
		routes.post("/api/sources", sources::create);
		routes.post("/api/sources/test", sources::test);
		routes.get("/api/sources/{name}/catalog", sources::catalog);
		routes.put("/api/sources/{name}", sources::update);
		routes.delete("/api/sources/{name}", sources::delete);
		routes.get("/api/storages", storages::list);
		routes.post("/api/storages", storages::create);
		routes.post("/api/storages/test", storages::test);
		routes.get("/api/storages/{name}/objects", storages::objects);
		routes.put("/api/storages/{name}", storages::update);
		routes.delete("/api/storages/{name}", storages::delete);

		// MANAGEMENT (admin role)
		routes.get("/management/databases", controller::listDatabases);
		routes.get("/management/schemas", controller::listSchemas);
		routes.get("/management/users", admin::listUsers);
		routes.post("/management/users", admin::createUser);
		routes.put("/management/users/{username}/roles", admin::setUserRoles);
		routes.put("/management/users/{username}/password", admin::resetUserPassword);
		routes.delete("/management/users/{username}", admin::deleteUser);
		routes.get("/management/roles", admin::listRoles);
		routes.post("/management/roles", admin::createRole);
		routes.put("/management/roles/{name}", admin::updateRole);
		routes.delete("/management/roles/{name}", admin::deleteRole);
		routes.get("/management/privileges", admin::listPrivileges);
		routes.put("/management/users/{username}/privileges/{privilege}", admin::grantUserPrivilege);
		routes.delete("/management/users/{username}/privileges/{privilege}", admin::revokeUserPrivilege);
		routes.put("/management/roles/{name}/privileges/{privilege}", admin::grantRolePrivilege);
		routes.delete("/management/roles/{name}/privileges/{privilege}", admin::revokeRolePrivilege);
		routes.get("/management/settings", settings::list);
		routes.put("/management/settings", settings::update);
		routes.get("/management/extensions", extensions::list);
		routes.put("/management/extensions/{name}", extensions::install);
		routes.delete("/management/extensions/{name}", extensions::uninstall);
		routes.post("/management/extensions/{name}/load", extensions::load);
		routes.post("/management/shutdown", controller::shutdown);
	}
}
