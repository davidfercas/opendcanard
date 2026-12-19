package io.opencanard.rest;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import io.opencanard.user.User;
import io.opencanard.user.UserRepository;
import io.opencanard.user.UserService;


public class OpenCanardApiController {

	
	private static final Logger logger = LogManager.getLogger(OpenCanardApiController.class);
	
	private final Connection metadatadb;
	private final Connection duckdb;
	private final UserService userService;
	
	// Shared with AuthMiddleware, which verifies the tokens issued by handleLogin
	
	public OpenCanardApiController(Connection duckdb, Connection metadatadb, UserService userService) {
		super();
		this.metadatadb = metadatadb;
		this.duckdb = duckdb;
		this.userService = userService;
	}


	@io.javalin.openapi.OpenApi(
			path = "/health", 
			methods = io.javalin.openapi.HttpMethod.GET, 
			summary = "Get server status", 
			description = "Checks the operational status of the server and the underlying DuckDB engine.", 
			responses = {
					@io.javalin.openapi.OpenApiResponse(
							status = "200", 
							description = "Server is healthy and functioning properly", 
							content = @io.javalin.openapi.OpenApiContent(from = Map.class)) }
	)	
	public void handleHealthCheck(io.javalin.http.Context ctx) {
		ctx.json(Map.of("status", "UP", "engine", "DuckDB"));
	}
	
	
	@io.javalin.openapi.OpenApi(
			path = "/management/databases", 
			methods = io.javalin.openapi.HttpMethod.GET, 
			summary = "Get list of databases", 
			description = "Checks the list of databases in the DuckDB engine.", 
		    security = {
	            @io.javalin.openapi.OpenApiSecurity(name = "basicAuth")
	        },

	        tags = { "Management" },			
			responses = {
					@io.javalin.openapi.OpenApiResponse(
							status = "200", 
							description = "Server is healthy and functioning properly", 
							content = @io.javalin.openapi.OpenApiContent(from = Map.class)) ,
					@io.javalin.openapi.OpenApiResponse(
							status = "401",
							description = "Missing or invalid JWT token"
			         ),

			         @io.javalin.openapi.OpenApiResponse(
			        		 status = "403",
			        		 description = "User does not have ADMIN role"
			         )
			}
	)		
	
	public void listDatabases(io.javalin.http.Context ctx) {
		
		List<Map<String, Object>> databases = new ArrayList<>();
        
        requireAdmin(ctx);
        
        // Query the DuckDB catalog
        try (Statement stmt = this.duckdb.createStatement();
             ResultSet rs = stmt.executeQuery("PRAGMA show_databases;")) {
            
            while (rs.next()) {
                databases.add(Map.of(
                    "name", rs.getString("database_name")
                ));
            }
            
            ctx.json(databases);
        } catch (SQLException e) {
            logger.error("Failed to fetch databases", e);
            ctx.status(500).result("Internal Server Error: " + e.getMessage());
        }
	}
	
	
	public void listSchemas(io.javalin.http.Context ctx) {
		requireAdmin(ctx);

		List<Map<String, Object>> schemas = new ArrayList<>();

		// Query the DuckDB catalog
		try (Statement stmt = this.duckdb.createStatement();
				ResultSet rs = stmt.executeQuery("SELECT * FROM duckdb_schemas();")) {

			while (rs.next()) {
				schemas.add(Map.of(
						"oid", rs.getLong("oid"),
						"database_name", rs.getString("database_name"),
						"database_oid", rs.getLong("database_oid"),
						"schema_name", rs.getString("schema_name"),
						"comment", rs.getString("comment") != null ? rs.getString("comment") : "",
						"tags", rs.getObject("tags") != null ? rs.getObject("tags") : Collections.emptyMap(),
						"internal", rs.getBoolean("internal"),
						"sql", rs.getString("sql") != null ? rs.getString("sql") : ""));
			}

			ctx.json(schemas);
		} catch (SQLException e) {
			logger.error("Failed to fetch schemas", e);
			ctx.status(500).result("Internal Server Error: " + e.getMessage());
		}
	}

	@io.javalin.openapi.OpenApi(path = "/management/shutdown", methods = io.javalin.openapi.HttpMethod.POST,
			summary = "Stop the server", description = "Stops the server process immediately. Requires the admin role.",
			security = { @io.javalin.openapi.OpenApiSecurity(name = "basicAuth") }, tags = { "Management" },
			responses = { @io.javalin.openapi.OpenApiResponse(status = "200", description = "The server is shutting down"),
					@io.javalin.openapi.OpenApiResponse(status = "401", description = "Missing or invalid credentials"),
					@io.javalin.openapi.OpenApiResponse(status = "403", description = "User does not have the admin role") })
	public void shutdown(io.javalin.http.Context ctx) {
		requireAdmin(ctx);
		logger.info("Shutdown requested by '{}'", (Object) ctx.attribute("username"));
		io.opencanard.metrics.AuditLog.shutdown(ctx.attribute("username"), ctx.ip());
		ctx.result("Shutting down...");
		System.exit(0);
	}

	/** Counts a REST sign-in with a password in the metrics and writes it to the audit log (#29). */
	static void recordLogin(String username, String address, boolean success) {
		io.opencanard.metrics.Metrics.get().login("rest", success);
		io.opencanard.metrics.AuditLog.login("rest", username, address, success);
	}

	/**
	 * Readiness (#29): 200 when the metadata database answers and the Flight server has started, otherwise 503.
	 * {@code /health} only says the process is alive.
	 */
	@io.javalin.openapi.OpenApi(path = "/ready", methods = io.javalin.openapi.HttpMethod.GET,
			summary = "Is the server ready for queries",
			description = "200 {status: READY} when the metadata database answers and the Arrow Flight server has "
					+ "started; 503 {status: NOT_READY, reason} otherwise. No authentication.",
			responses = { @io.javalin.openapi.OpenApiResponse(status = "200"),
					@io.javalin.openapi.OpenApiResponse(status = "503") })
	public void handleReady(io.javalin.http.Context ctx) {
		String reason = null;
		if (!flightStarted.getAsBoolean()) {
			reason = "The Arrow Flight server has not started";
		} else {
			try (Connection c = ((org.duckdb.DuckDBConnection) metadatadb).duplicate();
					Statement st = c.createStatement();
					ResultSet rs = st.executeQuery("SELECT 1")) {
				rs.next();
			} catch (Exception e) {
				reason = "The metadata database does not answer: " + e.getMessage();
			}
		}
		if (reason == null) {
			ctx.json(Map.of("status", "READY"));
		} else {
			ctx.status(503).json(Map.of("status", "NOT_READY", "reason", reason));
		}
	}

	/** Set by the server once the Flight port listens; until then {@link #handleReady} answers 503. */
	private volatile java.util.function.BooleanSupplier flightStarted = () -> false;

	public void setFlightStarted(java.util.function.BooleanSupplier started) {
		this.flightStarted = started;
	}

	/** The user as stored in the metadata database now, or {@code null} if it does not exist (any more). */
	public User findUser(String username) {
		if (username == null) {
			return null;
		}
		try {
			return new UserRepository().getUser(this.metadatadb, username);
		} catch (Exception e) {
			logger.error("Cannot read user '{}'", username, e);
			return null;
		}
	}

	/** Throws 403 unless the authenticated user (set by AuthMiddleware) has the admin role. */
	private void requireAdmin(io.javalin.http.Context ctx) {
		List<String> roles = ctx.attribute("userRoles");
		if (roles == null || !roles.contains("admin")) {
			throw new io.javalin.http.ForbiddenResponse("You need the ADMIN role to perform this action.");
		}
	}


	@io.javalin.openapi.OpenApi(
		    path = "/api/login",
		    methods = io.javalin.openapi.HttpMethod.POST,
		    summary = "Login",
		    description = "Exchange credentials for a JWT token",
		    tags = { "Auth" },
		    requestBody = @io.javalin.openapi.OpenApiRequestBody(
		        required = true,
		        content = @io.javalin.openapi.OpenApiContent(from = LoginRequest.class)  // <-- clase propia
		    ),
		    responses = {
		        @io.javalin.openapi.OpenApiResponse(
		            status = "200",
		            description = "JWT token",
		            content = @io.javalin.openapi.OpenApiContent(from = LoginResponse.class)  // <-- clase propia
		        ),
		        @io.javalin.openapi.OpenApiResponse(status = "401", description = "Invalid credentials")
		    }
		)
	public void handleLogin(io.javalin.http.Context ctx){
        Map<String, String> body = ctx.bodyAsClass(Map.class);
        String username = body.get("username");
        String password = body.get("password");
        User user = authenticateUser(username, password);
        recordLogin(username, ctx.ip(), user != null);
       
        if (user != null) {
            // Generate the token
            String token = io.opencanard.auth.JwtTokens.issue(user);
            ctx.json(Map.of("token", token));
        } else {
            throw new io.javalin.http.UnauthorizedResponse("Invalid Credentials");
        }
        
	}
	
	public User authenticateUser(String username, String password) {

		// Decode and verify credentials...
		BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();

		UserRepository userRepository = new UserRepository();
		
		try {
			User user = userRepository.getUser(this.metadatadb, username);
			if (user == null || password == null) {
				return null;
			}
			if (encoder.matches(password, user.getPasswordHash())) {
				return user;
			}
			return null;
			
		} catch (Exception e) {
			logger.error(e);
			return null;
		}
				
	}

}
