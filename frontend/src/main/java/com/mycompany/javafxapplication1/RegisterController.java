package com.mycompany.javafxapplication1;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import javafx.application.Platform;
import javafx.event.ActionEvent;
import javafx.fxml.FXML;
import javafx.fxml.FXMLLoader;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.stage.Stage;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.prefs.Preferences;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class RegisterController {

    @FXML private Button registerBtn;
    @FXML private Button backLoginBtn;
    @FXML private PasswordField passPasswordField;
    @FXML private PasswordField rePassPasswordField;
    @FXML private TextField userTextField; // email

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(8))
            .build();

    // GUI -> LB via Docker DNS
    private static final String BASE = "http://load-balancer:1234";
    private static final Gson GSON = new Gson();

    // --- Simple validation config ---
    private static final int MIN_PASSWORD_LEN = 1;
    // RFC5322 is huge; use a practical, strict-enough regex:
    // local-part: letters/digits and common symbols, domain: labels + TLD at least 2 chars
    private static final Pattern EMAIL_RE = Pattern.compile(
            "^[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}$",
            Pattern.CASE_INSENSITIVE
    );

    @FXML
    private void initialize() {
        // UX: placeholders
        userTextField.setPromptText("you@example.com");
        passPasswordField.setPromptText("At least " + MIN_PASSWORD_LEN + " characters");
        rePassPasswordField.setPromptText("Re-type your password");

        // Disable Register until inputs are valid
        registerBtn.setDisable(true);

        // Live validation listeners
        userTextField.textProperty().addListener((obs, oldVal, newVal) -> validateForm());
        passPasswordField.textProperty().addListener((obs, oldVal, newVal) -> validateForm());
        rePassPasswordField.textProperty().addListener((obs, oldVal, newVal) -> validateForm());

        // Press Enter to register
        userTextField.setOnAction(e -> tryRegister());
        passPasswordField.setOnAction(e -> tryRegister());
        rePassPasswordField.setOnAction(e -> tryRegister());
    }

    private void validateForm() {
        String email = userTextField.getText() == null ? "" : userTextField.getText().trim();
        String p1 = passPasswordField.getText() == null ? "" : passPasswordField.getText();
        String p2 = rePassPasswordField.getText() == null ? "" : rePassPasswordField.getText();

        boolean emailOk = isValidEmail(email);
        boolean passOk = p1.length() >= MIN_PASSWORD_LEN;
        boolean matchOk = !p1.isBlank() && p1.equals(p2);

        registerBtn.setDisable(!(emailOk && passOk && matchOk));
    }

    private static boolean isValidEmail(String s) {
        if (s == null) return false;
        s = s.trim();
        if (!EMAIL_RE.matcher(s).matches()) return false;

        // Optional stricter rule: disallow raw IPs or localhost
        if (s.toLowerCase().endsWith("@localhost")) return false;

        // (You mentioned “like @gmail or anything like that” — this allows any valid domain,
        // including gmail/outlook/yahoo/company domains)
        return true;
    }

    private void tryRegister() {
        if (!registerBtn.isDisabled()) {
            registerBtnHandler(null);
        }
    }

    private void dialogueError(String headerMsg, String contentMsg) {
        Alert alert = new Alert(Alert.AlertType.ERROR);
        alert.setTitle("Error");
        alert.setHeaderText(headerMsg);
        alert.setContentText(contentMsg);
        alert.showAndWait();
    }

    private void dialogueInfo(String headerMsg, String contentMsg) {
        Alert alert = new Alert(Alert.AlertType.INFORMATION);
        alert.setTitle("Info");
        alert.setHeaderText(headerMsg);
        alert.setContentText(contentMsg);
        alert.showAndWait();
    }

    /** REGISTER: POST /auth/register -> get token -> fetch profile -> set session -> go secondary */
    @FXML
    private void registerBtnHandler(ActionEvent event) {
        String email = userTextField.getText() == null ? "" : userTextField.getText().trim();
        String pass = passPasswordField.getText() == null ? "" : passPasswordField.getText();
        String rePass = rePassPasswordField.getText() == null ? "" : rePassPasswordField.getText();

        if (email.isBlank() || pass.isBlank() || rePass.isBlank()) {
            dialogueError("Missing fields", "Please enter email and both password fields.");
            return;
        }
        if (!isValidEmail(email)) {
            dialogueError("Invalid email", "Please enter a valid email address (e.g., you@example.com).");
            return;
        }
        if (pass.length() < MIN_PASSWORD_LEN) {
            dialogueError("Weak password", "Password must be at least " + MIN_PASSWORD_LEN + " characters.");
            return;
        }
        if (!pass.equals(rePass)) {
            dialogueError("Password mismatch", "Passwords do not match. Please retype them.");
            rePassPasswordField.clear();
            return;
        }

        String json = "{\"email\":\"" + escapeJson(email) + "\","
                    + "\"password\":\"" + escapeJson(pass) + "\","
                    + "\"displayName\":\"" + escapeJson(email) + "\"}";

        registerBtn.setDisable(true);

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(BASE + "/auth/register"))
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build();

        http.sendAsync(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
            .thenAccept(resp -> {
                if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                    try {
                        // Prefer JSON token
                        String token = parseTokenFromJson(resp.body());
                        if (token == null) {
                            token = extractTokenWithRegex(resp.body());
                        }
                        if (token == null || token.isBlank()) {
                            throw new IllegalStateException("No token in register response");
                        }

                        SessionStore.saveToken(token);

                        // Parse profile inline or fetch /auth/me
                        Profile prof = tryParseProfileInline(resp.body());
                        if (prof == null) {
                            prof = fetchProfile(token);
                        }

                        SessionContext session = new SessionContext(
                                prof.id,
                                token,
                                prof.displayName == null ? email : prof.displayName,
                                BASE,
                                (prof.role == null || prof.role.isBlank())
                                        ? (prof.admin ? "admin" : "user")
                                        : prof.role
                        );

                        // Navigate with session
                        SessionContext finalSession = session;
                        String[] creds = new String[]{email, pass};
                        Platform.runLater(() -> {
                            dialogueInfo("Success", "Registered and signed in ✅");
                            goToSecondaryScene(finalSession, creds);
                        });

                    } catch (Exception parseEx) {
                        Platform.runLater(() -> {
                            passPasswordField.clear();
                            rePassPasswordField.clear();
                            dialogueError("Register OK but session failed",
                                    "Could not build session from response.\n" + parseEx.getMessage());
                        });
                    }
                } else {
                    Platform.runLater(() -> {
                        passPasswordField.clear();
                        rePassPasswordField.clear();
                        dialogueError("Register failed (HTTP " + resp.statusCode() + ")", resp.body());
                    });
                }
            })
            .exceptionally(ex -> {
                Platform.runLater(() -> {
                    passPasswordField.clear();
                    rePassPasswordField.clear();
                    dialogueError("Network error", ex.getMessage());
                });
                return null;
            })
            .whenComplete((v, t) ->
                Platform.runLater(() -> registerBtn.setDisable(false))
            );
    }

    @FXML
    private void backLoginBtnHandler(ActionEvent event) {
        Stage secondaryStage = new Stage();
        Stage primaryStage = (Stage) backLoginBtn.getScene().getWindow();
        try {
            FXMLLoader loader = new FXMLLoader(getClass().getResource("primary.fxml"));
            Parent root = loader.load();
            Scene scene = new Scene(root, 640, 480);
            secondaryStage.setScene(scene);
            secondaryStage.setTitle("Login");
            secondaryStage.show();
            primaryStage.close();
        } catch (Exception e) {
            e.printStackTrace();
            dialogueError("Load error", "Could not open login page.");
        }
    }

    /** Pass SessionContext to SecondaryController before showing */
    private void goToSecondaryScene(SessionContext session, String[] credentials) {
        try {
            Stage primaryStage = (Stage) registerBtn.getScene().getWindow();
            Stage secondaryStage = new Stage();

            FXMLLoader loader = new FXMLLoader(getClass().getResource("secondary.fxml"));
            Parent root = loader.load();
            Scene scene = new Scene(root, 640, 480);
            secondaryStage.setScene(scene);

            SecondaryController controller = loader.getController();
            controller.initSession(session);
            controller.initialise(credentials);

            secondaryStage.setTitle("Show users");
            secondaryStage.setUserData("some data sent from Register Controller");
            secondaryStage.show();
            primaryStage.close();
        } catch (Exception e) {
            e.printStackTrace();
            dialogueError("Navigation error", "Could not open next screen.");
        }
    }

    // ----------------- SessionStore -----------------
    public static class SessionStore {
        private static final Preferences prefs = Preferences.userRoot().node("comp20081/cloudapp");
        public static void saveToken(String token) { prefs.put("session_token", token); }
        public static String loadToken() { return prefs.get("session_token", null); }
        public static void clear() { prefs.remove("session_token"); }
    }

    // ----------------- Helpers -----------------
    private static String parseTokenFromJson(String body) {
        try {
            JsonObject obj = JsonParser.parseString(body).getAsJsonObject();
            if (obj.has("token")) return obj.get("token").getAsString();
        } catch (Exception ignore) {}
        return null;
    }

    private static String extractTokenWithRegex(String jsonish) {
        Matcher m = Pattern.compile("\"token\"\\s*:\\s*\"([^\"]+)\"").matcher(jsonish);
        return m.find() ? m.group(1) : null;
    }

    private static Profile tryParseProfileInline(String body) {
        try {
            JsonObject obj = JsonParser.parseString(body).getAsJsonObject();
            Profile p = new Profile();
            if (obj.has("id")) p.id = obj.get("id").getAsLong();
            if (obj.has("displayName")) p.displayName = obj.get("displayName").getAsString();
            if (obj.has("role")) p.role = safeLower(obj.get("role").getAsString());
            if (obj.has("admin")) p.admin = obj.get("admin").getAsBoolean();
            return (p.id > 0 ? p : null);
        } catch (Exception ignore) { return null; }
    }

    private Profile fetchProfile(String token) throws Exception {
        Profile p = tryFetchProfileFrom(BASE + "/auth/me", token);
        if (p != null) return p;
        p = tryFetchProfileFrom(BASE + "/api/me", token);
        if (p != null) return p;
        throw new IllegalStateException("Could not fetch profile from /auth/me or /api/me");
    }

    private Profile tryFetchProfileFrom(String url, String token) {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Authorization", "Bearer " + token)
                    .header("X-Session-Token", token)
                    .GET()
                    .timeout(Duration.ofSeconds(6))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                JsonObject obj = JsonParser.parseString(resp.body()).getAsJsonObject();
                Profile p = new Profile();
                if (obj.has("id")) p.id = obj.get("id").getAsLong();
                if (obj.has("userId")) p.id = Math.max(p.id, obj.get("userId").getAsLong());
                if (obj.has("displayName")) p.displayName = obj.get("displayName").getAsString();
                if (obj.has("name")) p.displayName = (p.displayName == null ? obj.get("name").getAsString() : p.displayName);
                if (obj.has("role")) p.role = safeLower(obj.get("role").getAsString());
                if (obj.has("admin")) p.admin = obj.get("admin").getAsBoolean();
                if (p.id <= 0) return null;
                return p;
            }
        } catch (Exception ignore) {}
        return null;
    }

    private static String escapeJson(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String safeLower(String s) {
        return s == null ? null : s.trim().toLowerCase();
    }

    private static final class Profile {
        long id;
        String displayName;
        String role;     // "admin" | "user"
        boolean admin;   // alternative boolean
    }
}