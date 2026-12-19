package io.opencanard.rest;

import java.sql.Connection;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.eclipse.jetty.http.HttpVersion;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.SecureRequestCustomizer;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.SslConnectionFactory;
import org.eclipse.jetty.util.ssl.SslContextFactory;

import io.javalin.Javalin;
import io.javalin.openapi.plugin.OpenApiPlugin;
import io.javalin.openapi.plugin.swagger.SwaggerPlugin;
import io.opencanard.conf.TlsSettings;
import io.opencanard.query.RunningQueries;
import io.opencanard.settings.ServerSettings;
import io.opencanard.storage.StorageService;
import io.opencanard.user.UserConnections;
import io.opencanard.user.UserService;

/**
 * The REST API server (Javalin): wires the OpenAPI/Swagger plugins, the authentication middleware
 * and the routes, and owns the server lifecycle. OpenCanardServer only creates, starts and stops it.
 * <p>
 * Documentation is served at {@code /swagger} (UI) and {@code /openapi} (JSON), the plugin defaults.
 */
public class RestApiServer implements AutoCloseable {

	private static final Logger logger = LogManager.getLogger(RestApiServer.class);

	private final Javalin app;
	private final String host;
	private final int port;
	private final boolean https;

	/**
	 * @param host interface to listen on ({@code opencanard.rest.host}, else {@code opencanard.host}); {@code null}
	 *             or {@code 0.0.0.0} listens on all of them
	 * @param tls  certificate and key for HTTPS (#10), or {@code null} for plain HTTP
	 * @param loginLimiter brute-force protection shared with the Flight port (#26)
	 * @param trustForwardedFor take the client address from {@code X-Forwarded-For} (behind a reverse proxy)
	 */
	public RestApiServer(Connection duckdb, Connection metadatadb, UserService userService, UserConnections userConnections,
			StorageService storageService, RunningQueries runningQueries, ServerSettings settings,  String host, int port,
			TlsSettings tls, io.opencanard.auth.LoginLimiter loginLimiter, boolean trustForwardedFor) {
		this.host = host == null || host.isBlank() ? "0.0.0.0" : host.trim();
		this.port = port;
		this.https = tls != null;

		OpenCanardApiController controller = new OpenCanardApiController(duckdb, metadatadb, userService,
				loginLimiter, trustForwardedFor);
		RestRoutes routes = new RestRoutes(controller, new ConsoleController(userConnections, runningQueries,
				io.opencanard.conf.Config.getInt("console.history.size", ConsoleController.DEFAULT_HISTORY_SIZE)),
				new StorageController(storageService, userConnections), new AdminController(metadatadb, userService),
				new SettingsController(settings),
				new ExtensionsController(new io.opencanard.extensions.ExtensionService(metadatadb)),
				new UserExtensionsController(userConnections),
				new SourcesController(userConnections),
				new AccountController(userService, controller),
				new TpchController(userConnections, runningQueries, settings),
				new AuthMiddleware(controller));

		this.app = Javalin.create(config -> {
			config.registerPlugin(new OpenApiPlugin(openapi -> {
				openapi.withDefinitionConfiguration((version, builder) -> {
					builder.info(info -> {
						info.title("OpenCanard API");
						info.description("REST API to interact with OpenCanard server");
					});
				});
				openapi.withDefinitionProcessor(content -> {
					try {
						com.fasterxml.jackson.databind.node.ObjectNode components = content.has("components")
								? (com.fasterxml.jackson.databind.node.ObjectNode) content.get("components")
								: content.objectNode();

						com.fasterxml.jackson.databind.node.ObjectNode basicScheme = content.objectNode();
						basicScheme.put("type", "http");
						basicScheme.put("scheme", "basic");

						com.fasterxml.jackson.databind.node.ObjectNode securitySchemes = content.objectNode();
						securitySchemes.set("basicAuth", basicScheme);

						components.set("securitySchemes", securitySchemes);
						content.set("components", components);

					} catch (Exception e) {
						logger.error("Failed to inject security scheme", e);
					} finally {
						return content.toString();
					}
				});
			}));

			config.registerPlugin(new SwaggerPlugin());

			// The web console: files under src/main/resources/web, served at /opencanard-console/
			config.staticFiles.add(files -> {
				files.hostedPath = "/opencanard-console";
				files.directory = "/web";
				files.location = io.javalin.http.staticfiles.Location.CLASSPATH;
				files.headers = java.util.Map.of("Cache-Control", "no-cache");
			});

			config.jetty.port = this.port;
			if (tls != null) {
				// HTTPS only: this connector takes the place of Javalin's plain HTTP one on the same port
				config.jetty.addConnector((server, httpConfig) -> httpsConnector(server, httpConfig, tls));
			}
			routes.register(config.routes);
		});
	}

	/** An HTTPS connector on {@link #host}:{@link #port} with the certificate and key of {@code tls}. */
	private ServerConnector httpsConnector(Server server, HttpConfiguration httpConfig, TlsSettings tls) {
		SslContextFactory.Server ssl = new SslContextFactory.Server();
		ssl.setKeyStore(tls.keyStore());
		ssl.setKeyStorePassword(tls.keyStorePassword());
		ssl.setKeyManagerPassword(tls.keyStorePassword());

		HttpConfiguration httpsConfig = new HttpConfiguration(httpConfig);
		SecureRequestCustomizer secure = new SecureRequestCustomizer();
		// clients may reach the server by IP or another name than the certificate's; they check the name themselves
		secure.setSniHostCheck(false);
		httpsConfig.addCustomizer(secure);

		ServerConnector connector = new ServerConnector(server,
				new SslConnectionFactory(ssl, HttpVersion.HTTP_1_1.asString()), new HttpConnectionFactory(httpsConfig));
		connector.setHost(host);
		connector.setPort(port);
		return connector;
	}

	public void start() {
		app.start(host, port);
		String scheme = https ? "https" : "http";
		logger.info("REST API started on {}://{}:{} (web console at /opencanard-console/, Swagger UI at /swagger, OpenAPI document at /openapi)", scheme, host, port);
		System.out.println("REST API started at " + scheme + "://localhost:" + port);
	}

	public void stop() {
		app.stop();
		logger.info("REST API stopped");
	}

	@Override
	public void close() {
		stop();
	}
}
