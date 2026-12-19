package io.opencanard.user;

import java.util.List;

public class User {

    private String username;
    private String passwordHash;
    private List<String> roles;
    /** When the password was last changed (epoch milliseconds), or {@code null} if never since creation. */
    private Long passwordChangedMs;
    /** When the user's sessions were last ended ("sign out everywhere"), epoch ms, or {@code null}. */
    private Long tokensValidAfterMs;

    public User(String username, String passwordHash, List<String> roles) {
        this(username, passwordHash, roles, null, null);
    }

    public User(String username, String passwordHash, List<String> roles, Long passwordChangedMs) {
        this(username, passwordHash, roles, passwordChangedMs, null);
    }

    public User(String username, String passwordHash, List<String> roles, Long passwordChangedMs,
            Long tokensValidAfterMs) {
        this.username = username;
        this.passwordHash = passwordHash;
        this.roles = roles;
        this.passwordChangedMs = passwordChangedMs;
        this.tokensValidAfterMs = tokensValidAfterMs;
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

    /**
     * When every session of the user was last ended by "sign out everywhere" (epoch milliseconds), or {@code null}
     * if never (#28). Tokens issued before this moment are refused.
     */
    public Long getTokensValidAfterMs() {
        return this.tokensValidAfterMs;
    }

    /**
     * The latest of {@link #getPasswordChangedMs()} and {@link #getTokensValidAfterMs()}: tokens issued before it are
     * refused. {@code null} when neither ever happened.
     */
    public Long getTokensRevokedBeforeMs() {
        if (passwordChangedMs == null) {
            return tokensValidAfterMs;
        }
        if (tokensValidAfterMs == null) {
            return passwordChangedMs;
        }
        return Math.max(passwordChangedMs, tokensValidAfterMs);
    }
}
