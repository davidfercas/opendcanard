package io.opencanard.rest;

/** Body of {@code PUT /api/me/password}. Used for the OpenAPI documentation. */
public class ChangePasswordRequest {
    public String currentPassword;
    public String newPassword;
}
