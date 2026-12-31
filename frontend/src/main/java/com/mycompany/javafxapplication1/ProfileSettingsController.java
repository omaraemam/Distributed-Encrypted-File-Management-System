package com.mycompany.javafxapplication1;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import java.nio.charset.StandardCharsets;
import java.time.Duration;

import javafx.application.Platform;
import javafx.event.ActionEvent;
import javafx.fxml.FXML;
import javafx.scene.control.*;
import javafx.stage.Stage;

/**
 * Controller for ProfileSettings.fxml
 *
 * This version:
 *  - Matches FXML handlers: onSaveDisplayName, onSavePassword, onClose
 *  - Does NOT call /auth/me on init (avoids 404 in your backend)
 *  - Updates display name via:
 *        1) PUT /users/{id}                 (if userId > 0)
 *        2) POST /profile/display-name      (fallback)
 *        3) POST /users/display-name        (extra fallback)
 *  - Updates password via:
 *        1) PUT /users/{id}/password        (if userId > 0)
 *        2) POST /auth/changePassword       (fallback camelCase)
 *        3) POST /auth/change-password      (fallback kebab-case)
 *
 * Adjust the endpoint list below to match your load balancer API if needed.
 */
public class ProfileSettingsController {

    // ---- FXML fields (must match fx:id in FXML) ----
    @FXML private TextField displayNameField;
    @FXML private Label nameStatus;

    @FXML private PasswordField currentPasswordField;
    @FXML private PasswordField newPasswordField;
    @FXML private PasswordField confirmPasswordField;
    @FXML private Label passwordStatus;

    // ---- State ----
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(8))
            .build();
    private SessionContext session; // Provided by SecondaryController.init(session)

    /** Called by SecondaryController after FXML load */
    public void init(SessionContext session) {
        this.session = session;

        // Optional: show current (known) display name
        if (session != null && session.displayName() != null && displayNameField != null) {
            displayNameField.setText(session.displayName());
        }

        if (nameStatus != null) nameStatus.setText("");
        if (passwordStatus != null) passwordStatus.setText("");
    }

    // ======================================================================
    // Display name: Save button -> onAction="#onSaveDisplayName"
    // ======================================================================
    @FXML
    private void onSaveDisplayName() {
        if (!ensureSession()) {
            setTextSafe(nameStatus, "No session. Please login again.");
            return;
        }

        final String newName = safeText(displayNameField).trim();
        if (newName.isBlank()) {
            setTextSafe(nameStatus, "Display name cannot be empty.");
            return;
        }

        setTextSafe(nameStatus, "Saving...");
        if (session.userId() > 0) {
            // Try PUT /users/{id}, then fallbacks if 404/405
            putDisplayNameById(newName);
        } else {
            // Fall back immediately when we don't have a numeric userId
            postDisplayNameFallbacks(newName);
        }
    }

    /** Primary: PUT /users/{id} {"displayName": "..."} */
    private void putDisplayNameById(String newName) {
        final String url = buildUrl("/users/" + session.userId());
        final String body = "{\"displayName\":\"" + escapeJson(newName) + "\"}";

        HttpRequest req = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .header("Authorization", "Bearer " + session.token())
            .header("Content-Type", "application/json; charset=utf-8")
            .timeout(Duration.ofSeconds(8))
            .method("PUT", HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
            .build();

        http.sendAsync(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            .thenAccept(resp -> Platform.runLater(() -> {
                if (is2xx(resp.statusCode())) {
                    setTextSafe(nameStatus, "Display name updated.");
                } else if (isNotImplemented(resp.statusCode())) {
                    // Backend might not have this route; try fallback(s)
                    postDisplayNameFallbacks(newName);
                } else {
                    setTextSafe(nameStatus, "Update failed: HTTP " + resp.statusCode() + " " + resp.body());
                }
            }))
            .exceptionally(ex -> {
                Platform.runLater(() -> setTextSafe(nameStatus, "Network error: " + ex.getMessage()));
                return null;
            });
    }

    /** Fallbacks: POST /profile/display-name or POST /users/display-name */
    private void postDisplayNameFallbacks(String newName) {
        final String body = "{\"displayName\":\"" + escapeJson(newName) + "\"}";

        // Try /profile/display-name first
        final String url1 = buildUrl("/profile/display-name");
        HttpRequest req1 = HttpRequest.newBuilder()
            .uri(URI.create(url1))
            .header("Authorization", "Bearer " + session.token())
            .header("Content-Type", "application/json; charset=utf-8")
            .timeout(Duration.ofSeconds(8))
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
            .build();

        http.sendAsync(req1, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            .thenAccept(resp -> Platform.runLater(() -> {
                if (is2xx(resp.statusCode())) {
                    setTextSafe(nameStatus, "Display name updated.");
                } else if (isNotImplemented(resp.statusCode())) {
                    // Try the extra fallback: /users/display-name
                    postDisplayNameExtraFallback(newName);
                } else {
                    setTextSafe(nameStatus, "Update failed (fallback): HTTP " + resp.statusCode() + " " + resp.body());
                }
            }))
            .exceptionally(ex -> {
                Platform.runLater(() -> setTextSafe(nameStatus, "Network error (fallback): " + ex.getMessage()));
                return null;
            });
    }

    private void postDisplayNameExtraFallback(String newName) {
        final String body = "{\"displayName\":\"" + escapeJson(newName) + "\"}";
        final String url = buildUrl("/users/display-name");

        HttpRequest req = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .header("Authorization", "Bearer " + session.token())
            .header("Content-Type", "application/json; charset=utf-8")
            .timeout(Duration.ofSeconds(8))
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
            .build();

        http.sendAsync(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            .thenAccept(resp -> Platform.runLater(() -> {
                if (is2xx(resp.statusCode())) {
                    setTextSafe(nameStatus, "Display name updated.");
                } else {
                    setTextSafe(nameStatus, "Update failed (extra fallback): HTTP " + resp.statusCode() + " " + resp.body());
                }
            }))
            .exceptionally(ex -> {
                Platform.runLater(() -> setTextSafe(nameStatus, "Network error (extra fallback): " + ex.getMessage()));
                return null;
            });
    }

    // ======================================================================
    // Password: Update button -> onAction="#onSavePassword"
    // ======================================================================
    @FXML
    private void onSavePassword() {
        if (!ensureSession()) {
            setTextSafe(passwordStatus, "No session. Please login again.");
            return;
        }

        final String current = safeText(currentPasswordField);
        final String next = safeText(newPasswordField);
        final String confirm = safeText(confirmPasswordField);

        if (current.isBlank() || next.isBlank() || confirm.isBlank()) {
            setTextSafe(passwordStatus, "Fill all password fields.");
            return;
        }
        if (!next.equals(confirm)) {
            setTextSafe(passwordStatus, "New password and confirmation do not match.");
            return;
        }
        if (next.length() < 6) { // tweak to your policy
            setTextSafe(passwordStatus, "New password must be at least 6 characters.");
            return;
        }

        setTextSafe(passwordStatus, "Updating password...");

        if (session.userId() > 0) {
            // Try PUT /users/{id}/password first
            putPasswordById(current, next);
        } else {
            // Try fallbacks immediately
            postChangePasswordFallbacks(current, next);
        }
    }

    /** Primary: PUT /users/{id}/password {"current": "...", "new": "..."} */
    private void putPasswordById(String current, String next) {
        final String url = buildUrl("/users/" + session.userId() + "/password");
        final String body = "{\"current\":\"" + escapeJson(current) + "\",\"new\":\"" + escapeJson(next) + "\"}";

        HttpRequest req = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .header("Authorization", "Bearer " + session.token())
            .header("Content-Type", "application/json; charset=utf-8")
            .timeout(Duration.ofSeconds(8))
            .method("PUT", HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
            .build();

        http.sendAsync(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            .thenAccept(resp -> Platform.runLater(() -> {
                if (is2xx(resp.statusCode())) {
                    setTextSafe(passwordStatus, "Password changed.");
                    clearPasswords();
                } else if (resp.statusCode() == 401 || resp.statusCode() == 403) {
                    setTextSafe(passwordStatus, "Invalid current password.");
                } else if (isNotImplemented(resp.statusCode())) {
                    // Backend might not have this route; try fallbacks
                    postChangePasswordFallbacks(current, next);
                } else {
                    setTextSafe(passwordStatus, "Update failed: HTTP " + resp.statusCode() + " " + resp.body());
                }
            }))
            .exceptionally(ex -> {
                Platform.runLater(() -> setTextSafe(passwordStatus, "Network error: " + ex.getMessage()));
                return null;
            });
    }

    /** Fallbacks: POST /auth/changePassword then POST /auth/change-password */
    private void postChangePasswordFallbacks(String current, String next) {
        final String body = "{\"current\":\"" + escapeJson(current) + "\",\"new\":\"" + escapeJson(next) + "\"}";

        // Try camelCase first: /auth/changePassword
        final String url1 = buildUrl("/auth/changePassword");
        HttpRequest req1 = HttpRequest.newBuilder()
            .uri(URI.create(url1))
            .header("Authorization", "Bearer " + session.token())
            .header("Content-Type", "application/json; charset=utf-8")
            .timeout(Duration.ofSeconds(8))
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
            .build();

        http.sendAsync(req1, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            .thenAccept(resp -> Platform.runLater(() -> {
                if (is2xx(resp.statusCode())) {
                    setTextSafe(passwordStatus, "Password changed.");
                    clearPasswords();
                } else if (resp.statusCode() == 401 || resp.statusCode() == 403) {
                    setTextSafe(passwordStatus, "Invalid current password.");
                } else if (isNotImplemented(resp.statusCode())) {
                    // Try kebab-case fallback next
                    postChangePasswordKebab(current, next);
                } else {
                    setTextSafe(passwordStatus, "Update failed (fallback): HTTP " + resp.statusCode() + " " + resp.body());
                }
            }))
            .exceptionally(ex -> {
                Platform.runLater(() -> setTextSafe(passwordStatus, "Network error (fallback): " + ex.getMessage()));
                return null;
            });
    }

    private void postChangePasswordKebab(String current, String next) {
        final String body = "{\"current\":\"" + escapeJson(current) + "\",\"new\":\"" + escapeJson(next) + "\"}";
        final String url = buildUrl("/auth/change-password");

        HttpRequest req = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .header("Authorization", "Bearer " + session.token())
            .header("Content-Type", "application/json; charset=utf-8")
            .timeout(Duration.ofSeconds(8))
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
            .build();

        http.sendAsync(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            .thenAccept(resp -> Platform.runLater(() -> {
                if (is2xx(resp.statusCode())) {
                    setTextSafe(passwordStatus, "Password changed.");
                    clearPasswords();
                } else if (resp.statusCode() == 401 || resp.statusCode() == 403) {
                    setTextSafe(passwordStatus, "Invalid current password.");
                } else {
                    setTextSafe(passwordStatus, "Update failed (extra fallback): HTTP " + resp.statusCode() + " " + resp.body());
                }
            }))
            .exceptionally(ex -> {
                Platform.runLater(() -> setTextSafe(passwordStatus, "Network error (extra fallback): " + ex.getMessage()));
                return null;
            });
    }

    private void clearPasswords() {
        if (currentPasswordField != null) currentPasswordField.clear();
        if (newPasswordField != null) newPasswordField.clear();
        if (confirmPasswordField != null) confirmPasswordField.clear();
    }

    // ======================================================================
    // Close button -> onAction="#onClose"
    // ======================================================================
    @FXML
    private void onClose(ActionEvent e) {
        Stage stage = null;
        // Try to resolve the current window from any known node
        if (displayNameField != null && displayNameField.getScene() != null) {
            stage = (Stage) displayNameField.getScene().getWindow();
        } else if (currentPasswordField != null && currentPasswordField.getScene() != null) {
            stage = (Stage) currentPasswordField.getScene().getWindow();
        }
        if (stage != null) stage.close();
    }

    // ======================================================================
    // Helpers
    // ======================================================================
    private boolean ensureSession() {
        return session != null && session.token() != null && !session.token().isBlank()
               && session.baseUrl() != null && !session.baseUrl().isBlank();
    }

    private static String safeText(TextInputControl c) {
        return (c == null || c.getText() == null) ? "" : c.getText();
    }

    private static void setTextSafe(Label l, String msg) {
        if (l != null) l.setText(msg);
    }

    private static String escapeJson(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /** Build a URL with no double slashes, using session.baseUrl() */
    private String buildUrl(String path) {
        String base = session.baseUrl();
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        if (!path.startsWith("/")) path = "/" + path;
        return base + path;
    }

    private static boolean is2xx(int code) { return code >= 200 && code < 300; }
    private static boolean isNotImplemented(int code) { return code == 404 || code == 405; }
}