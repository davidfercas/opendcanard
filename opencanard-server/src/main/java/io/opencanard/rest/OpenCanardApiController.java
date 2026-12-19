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
import io.javalin.http.Context;
import io.javalin.http.HttpResponseException;
import io.opencanard.auth.LoginLimiter;
import io.opencanard.auth.Passwords;
import io.opencanard.user.User;
import io.opencanard.user.UserRepository;
import io.opencanard.user.UserService;


public class OpenCanardApiController {

	
	private static final Logger logger = LogManager.getLogger(OpenCanardApiController.class);
	
	private final Connection metadatadb;
	private final Connection duckdb;
	private final UserService userService;
	// Brute-force protection shared with the Flight port (#26)
	private final LoginLimiter limiter;
	// Behind a reverse proxy: take the client address from X-Forwarded-For (auth.trust.forwarded.for)
	private final boolean trustForwardedFor;

	public OpenCanardApiController(Connection duckdb, Connection metadatadb, UserService userService) {
		this(duckdb, metadatadb, userService, LoginLimiter.disabled(), false);
	}

	public OpenCanardApiController(Connection duckdb, Connection metadatadb, UserService userService,
			LoginLimiter limiter, boolean trustForwardedFor) {
		super();
		this.metadatadb = metadatadb;
		this.duckdb = duckdb;
		this.userService = userService;
		this.limiter = limiter;
		this.trustForwardedFor = trustForwardedFor;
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
		ctx.result("Shutting down...");
		System.exit(0);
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
		        @io.javalin.openapi.OpenApiResponse(status = "401", description = "Invalid credentials"),
		        @io.javalin.openapi.OpenApiResponse(status = "429",
		            description = "Too many failed sign-ins for this user or address; see the Retry-After header")
		    }
		)
	public void handleLogin(io.javalin.http.Context ctx){
        Map<String, String> body = ctx.bodyAsClass(Map.class);
        String username = body.get("username");
        String password = body.get("password");
        User user = authenticateUser(ctx, username, password);
       
        if (user != null) {
            // Generate the token
            String token = io.opencanard.auth.JwtTokens.issue(user);
            ctx.json(Map.of("token", token));
        } else {
            throw new io.javalin.http.UnauthorizedResponse("Invalid Credentials");
        }
        
	}
	
	/**
	 * Checks a username and password from a REST call (login or Basic credentials) through the {@link LoginLimiter}.
	 *
	 * @return the user, or {@code null} for a wrong password or an unknown user (same answer, about the same time)
	 * @throws HttpResponseException 429 with a {@code Retry-After} header when the username or the client address is
	 *                               locked after too many failures
	 */
	public User authenticateUser(Context ctx, String username, String password) {
		String address = clientAddress(ctx);
		try {
			limiter.check(username, address);
		} catch (LoginLimiter.LockedOutException e) {
			limiter.refused(username, address, "REST");
			ctx.header("Retry-After", Long.toString(e.retryAfterSeconds()));
			throw new HttpResponseException(429, e.getMessage());
		}
		User user = null;
		try {
			user = username == null ? null : new UserRepository().getUser(this.metadatadb, username);
		} catch (Exception e) {
			logger.error("Cannot read user '{}'", username, e);
			return null;
		}
		if (!Passwords.matches(user, password)) {
			limiter.failed(username, address, "REST");
			return null;
		}
		limiter.succeeded(username);
		return user;
	}

	/** The client's IP address: the first X-Forwarded-For entry when auth.trust.forwarded.for is on. */
	String clientAddress(Context ctx) {
		if (trustForwardedFor) {
			String forwarded = ctx.header("X-Forwarded-For");
			if (forwarded != null && !forwarded.isBlank()) {
				return forwarded.split(",", 2)[0].trim();
			}
		}
		return ctx.ip();
	}

}
