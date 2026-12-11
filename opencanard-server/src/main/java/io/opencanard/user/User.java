package io.opencanard.user;

import java.util.List;

public class User {

    private String username;
    private String passwordHash;
    private List<String> roles;
    /** When the password was last changed (epoch milliseconds), or {@code null} if never since creation. */
    private Long passwordChangedMs;

    public User(String username, String passwordHash, List<String> roles) {
        this(username, passwordHash, roles, null);
    }

    public User(String username, String passwordHash, List<String> roles, Long passwordChangedMs) {
        this.username = username;
        this.passwordHash = passwordHash;
        this.roles = roles;
        this.passwordChangedMs = passwordChangedMs;
    }

    public String getUsername() {
        return this.username;
    }

    public String getPasswordHash() {
        return this.passwordHash;
    }

    public List<String> getRoles() {
    	return this.roles;
    }

    /**
     * When the password was last changed or reset (epoch milliseconds), or {@code null} if it was never changed
     * since the user was created. Tokens issued before this moment are refused.
     */
    public Long getPasswordChangedMs() {
        return this.passwordChangedMs;
    }
}
