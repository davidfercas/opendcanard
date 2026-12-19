package io.opencanard.rest;

import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import io.javalin.http.BadRequestResponse;
import io.javalin.http.Context;
import io.javalin.http.ForbiddenResponse;
import io.javalin.http.UnauthorizedResponse;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiRequestBody;
import io.javalin.openapi.OpenApiResponse;
import io.javalin.openapi.OpenApiSecurity;
import io.opencanard.auth.JwtTokens;
import io.opencanard.user.NotAllowedException;
import io.opencanard.user.NotFoundException;
import io.opencanard.user.User;
import io.opencanard.user.UserService;

/**
 * The account of the signed-in user ({@code /api/me/...}), for every role (#45).
 */
public class AccountController {

	private static final Logger logger = LogManager.getLogger(AccountController.class);

	private final UserService users;
	private final OpenCanardApiController controller;

	public AccountController(UserService users, OpenCanardApiController controller) {
		this.users = users;
		this.controller = controller;
	}

	@OpenApi(path = "/api/me/password", methods = HttpMethod.PUT, summary = "Change your password",
			description = "Changes the password of the signed-in user. 'currentPassword' must be right; "
					+ "'newPassword' follows the same rules as at user creation (not empty, at most 72 bytes) and must "
					+ "differ from the current one. Every token issued to the user before the change stops working "
					+ "(REST, web console and JWTs on the Flight port); the answer carries a new token for this session.",
			security = { @OpenApiSecurity(name = "basicAuth") }, tags = { "Auth" },
			requestBody = @OpenApiRequestBody(required = true,
					content = @OpenApiContent(from = ChangePasswordRequest.class)),
			responses = { @OpenApiResponse(status = "200", description = "{token}: a new token for this session",
					content = @OpenApiContent(from = LoginResponse.class)),
					@OpenApiResponse(status = "400", description = "Invalid new password"),
					@OpenApiResponse(status = "401", description = "Missing or invalid credentials"),
					@OpenApiResponse(status = "403", description = "The current password is wrong") })
	public void changePassword(Context ctx) {
		String username = ctx.attribute("username");
		Map<String, Object> body = AdminController.body(ctx);
		String current = AdminController.string(body, "currentPassword");
		String next = AdminController.string(body, "newPassword");
		try {
			users.changeOwnPassword(username, current, next);
		} catch (IllegalArgumentException e) {
			throw new BadRequestResponse(e.getMessage());
		} catch (NotAllowedException e) {
			// 403, not 401: the console must not take a wrong current password for an ended session
			throw new ForbiddenResponse(e.getMessage());
		} catch (NotFoundException e) {
			throw new UnauthorizedResponse("The user of this token no longer exists");
		} catch (Exception e) {
			logger.error("Failed to change the password of '{}'", username, e);
			ctx.status(500).json(Map.of("title", "The password could not be changed: " + e.getMessage()));
			return;
		}
		User user = controller.findUser(username);
		if (user == null) {
			throw new UnauthorizedResponse("The user of this token no longer exists");
		}
		ctx.json(Map.of("token", JwtTokens.issue(user)));
	}

	@OpenApi(path = "/api/me/sign-out-everywhere", methods = HttpMethod.POST, summary = "Sign out everywhere",
			description = "Ends every session of the signed-in user: every token issued before this call stops working "
					+ "on the REST API, in the web console and on the Flight port (also the tokens handed out after a "
					+ "Basic login there). The answer carries a new token for this session.",
			security = { @OpenApiSecurity(name = "basicAuth") }, tags = { "Auth" },
			responses = { @OpenApiResponse(status = "200", description = "{token}: a new token for this session",
					content = @OpenApiContent(from = LoginResponse.class)),
					@OpenApiResponse(status = "401", description = "Missing or invalid credentials") })
	public void signOutEverywhere(Context ctx) {
		String username = ctx.attribute("username");
		try {
			users.signOutEverywhere(username, username);
		} catch (NotFoundException e) {
			throw new UnauthorizedResponse("The user of this token no longer exists");
		} catch (Exception e) {
			logger.error("Failed to end the sessions of '{}'", username, e);
			ctx.status(500).json(Map.of("title", "The sessions could not be ended: " + e.getMessage()));
			return;
		}
		User user = controller.findUser(username);
		if (user == null) {
			throw new UnauthorizedResponse("The user of this token no longer exists");
		}
		ctx.json(Map.of("token", JwtTokens.issue(user)));
	}
}
