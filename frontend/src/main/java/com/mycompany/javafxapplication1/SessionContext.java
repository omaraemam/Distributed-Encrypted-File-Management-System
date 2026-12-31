package com.mycompany.javafxapplication1;

/**
 * Immutable value object that carries the authenticated session.
 * Pass this to any controller that needs auth.
 */
public final class SessionContext {
    private final long userId;
    private final String token;
    private final String displayName;
    private final String baseUrl;
    private final String role; // "admin" | "user" (lowercase)

    public SessionContext(long userId, String token, String displayName, String baseUrl, String role) {
        this.userId = userId;
        this.token = token;
        this.displayName = displayName;
        this.baseUrl = baseUrl;
        this.role = role == null ? "user" : role.trim().toLowerCase();
    }

    public long userId() { return userId; }
    public String token() { return token; }
    public String displayName() { return displayName; }
    public String baseUrl() { return baseUrl; }
    public String role() { return role; }

    public boolean isAdmin() { return "admin".equals(role); }
}