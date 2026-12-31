package com.mycompany.javafxapplication1;

import javafx.application.Platform;
import javafx.fxml.FXML;
import javafx.scene.control.*;
import javafx.scene.control.cell.PropertyValueFactory;
import javafx.scene.layout.GridPane;
import javafx.stage.Stage;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** Admin-only screen: lists all users. */
public class AdminController {

    @FXML private TableView<AdminUser> usersTable;
    @FXML private Label statusLabel;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(4))
            .build();

    private SessionContext session;

    // --- NEW: local SQLite + sync manager (for simple MySQL↔SQLite sync) ---
    private DB local;
    private SyncManager sync;

    /** Inject the current session (must be admin). */
    public void init(SessionContext session) {
        this.session = session;
        if (session == null || !session.isAdmin()) {
            dialog(Alert.AlertType.ERROR, "Unauthorized", "Only admins can open this view.");
            closeStage();
            return;
        }

        // Init local cache + sync manager (no UI changes; just keeps SQLite in sync)
        try {
            local = new DB();
            sync  = new SyncManager(local, session.baseUrl());
            // Validate token and refresh local session values (role/email)
            sync.startupSync();
        } catch (Exception e) {
            e.printStackTrace();
            dialog(Alert.AlertType.ERROR, "Init error", "Failed to initialize local DB/Sync.");
            closeStage();
            return;
        }

        setupTableColumns();
        onRefresh(); // auto-load (same as your original)
    }

    @FXML
    public void initialize() {
        // In case the table is created before init(session) is called.
        if (usersTable != null && usersTable.getColumns().isEmpty()) {
            setupTableColumns();
        }
    }

    private void setupTableColumns() {
        usersTable.getColumns().clear();

        TableColumn<AdminUser, Long> idCol = new TableColumn<>("ID");
        idCol.setCellValueFactory(new PropertyValueFactory<>("id"));
        idCol.setPrefWidth(70);

        TableColumn<AdminUser, String> emailCol = new TableColumn<>("Email");
        emailCol.setCellValueFactory(new PropertyValueFactory<>("email"));
        emailCol.setPrefWidth(220);

        TableColumn<AdminUser, String> displayCol = new TableColumn<>("Display Name");
        displayCol.setCellValueFactory(new PropertyValueFactory<>("displayName"));
        displayCol.setPrefWidth(180);

        TableColumn<AdminUser, String> roleCol = new TableColumn<>("Role");
        roleCol.setCellValueFactory(new PropertyValueFactory<>("role"));
        roleCol.setPrefWidth(90);

        TableColumn<AdminUser, Boolean> activeCol = new TableColumn<>("Active");
        activeCol.setCellValueFactory(new PropertyValueFactory<>("active"));
        activeCol.setPrefWidth(80);

        TableColumn<AdminUser, String> createdCol = new TableColumn<>("Created At");
        createdCol.setCellValueFactory(new PropertyValueFactory<>("createdAt"));
        createdCol.setPrefWidth(160);

        TableColumn<AdminUser, String> updatedCol = new TableColumn<>("Updated At");
        updatedCol.setCellValueFactory(new PropertyValueFactory<>("updatedAt"));
        updatedCol.setPrefWidth(160);

        usersTable.getColumns().addAll(idCol, emailCol, displayCol, roleCol, activeCol, createdCol, updatedCol);
    }

    @FXML
    private void onRefresh() {
        if (session == null) return;

        setStatus("Loading users...");
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(session.baseUrl() + "/admin/users"))
                .header("Authorization", "Bearer " + session.token())
                .timeout(Duration.ofSeconds(8))
                .GET()
                .build();

        http.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .thenAccept(resp -> {
                    if (resp.statusCode() == 200) {
                        List<AdminUser> rows = parseUsersJson(resp.body());
                        Platform.runLater(() -> {
                            usersTable.getItems().setAll(rows);
                            setStatus("Loaded " + rows.size() + " users.");
                        });
                        // --- NEW: after successful load from MySQL → refresh SQLite cache via /users/list ---
                        try {
                            if (sync != null) sync.refreshUsersCacheIfAdmin();
                        } catch (Exception ignore) {}
                    } else if (resp.statusCode() == 401) {
                        Platform.runLater(() -> {
                            dialog(Alert.AlertType.ERROR, "Unauthorized", "Your admin session is not valid.");
                            setStatus("Unauthorized.");
                        });
                    } else {
                        Platform.runLater(() -> {
                            dialog(Alert.AlertType.ERROR, "Error " + resp.statusCode(), resp.body());
                            setStatus("Load failed: HTTP " + resp.statusCode());
                        });
                    }
                })
                .exceptionally(ex -> {
                    ex.printStackTrace();
                    Platform.runLater(() -> setStatus("Network error: " + ex.getMessage()));
                    return null;
                });
    }

    @FXML
    private void onClose() {
        closeStage();
    }

    private void setStatus(String s) {
        if (statusLabel != null) statusLabel.setText(s == null ? "" : s);
    }

    private void closeStage() {
        Stage stage = (Stage) (statusLabel != null ? statusLabel.getScene().getWindow()
                                                   : usersTable.getScene().getWindow());
        stage.close();
    }

    private void dialog(Alert.AlertType type, String title, String msg) {
        Alert a = new Alert(type);
        a.setTitle(title);
        a.setHeaderText(null);
        a.setContentText(msg);
        a.showAndWait();
    }

    /* --------- Minimal JSON parsing (array of objects) without external libs --------- */

    private List<AdminUser> parseUsersJson(String json) {
        // Expected: [{"id":1,"email":"..","displayName":"..","role":"admin","isActive":true,"createdAt":"..","updatedAt":".."}, ...]
        List<AdminUser> list = new ArrayList<>();
        if (json == null || json.isBlank()) return list;

        int i = 0, n = json.length();
        while (i < n) {
            // find next object
            int start = json.indexOf('{', i);
            if (start < 0) break;
            int end = findMatchingBrace(json, start);
            if (end < 0) break;

            String obj = json.substring(start, end + 1);
            AdminUser u = new AdminUser();
            u.id = parseLongField(obj, "id", -1L);
            u.email = parseStringField(obj, "email");
            u.displayName = parseStringField(obj, "displayName");
            u.role = parseStringField(obj, "role");
            u.active = parseBooleanField(obj, "isActive", false);
            u.createdAt = parseStringField(obj, "createdAt");
            u.updatedAt = parseStringField(obj, "updatedAt");
            list.add(u);

            i = end + 1;
        }
        return list;
    }

    private int findMatchingBrace(String s, int open) {
        int depth = 0;
        for (int i = open; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '{') depth++;
            if (c == '}') {
                depth--;
                if (depth == 0) return i;
            }
        }
        return -1;
    }

    private String parseStringField(String obj, String key) {
        String k = "\"" + key + "\"";
        int i = obj.indexOf(k);
        if (i < 0) return "";
        int colon = obj.indexOf(':', i + k.length());
        if (colon < 0) return "";
        int j = colon + 1;
        while (j < obj.length() && Character.isWhitespace(obj.charAt(j))) j++;
        if (j < obj.length() && obj.charAt(j) == '"') {
            j++;
            StringBuilder sb = new StringBuilder();
            boolean esc = false;
            while (j < obj.length()) {
                char c = obj.charAt(j++);
                if (esc) {
                    if (c == 'n') sb.append('\n');
                    else if (c == 'r') sb.append('\r');
                    else if (c == 't') sb.append('\t');
                    else sb.append(c);
                    esc = false;
                } else if (c == '\\') {
                    esc = true;
                } else if (c == '"') {
                    break;
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        }
        // unquoted literal fallback
        int start = j;
        while (j < obj.length() && ",}]".indexOf(obj.charAt(j)) == -1) j++;
        return obj.substring(start, j).trim();
    }

    private long parseLongField(String obj, String key, long def) {
        try {
            String s = parseStringField(obj, key);
            if (s == null || s.isBlank()) return def;
            return Long.parseLong(s.replace("\"", ""));
        } catch (Exception e) { return def; }
    }

    private boolean parseBooleanField(String obj, String key, boolean def) {
        String s = parseStringField(obj, key);
        if (s == null) return def;
        s = s.replace("\"", "").trim().toLowerCase();
        if ("true".equals(s)) return true;
        if ("false".equals(s)) return false;
        return def;
    }

    /* --------- Simple row model for TableView --------- */
    public static class AdminUser {
        private long id;
        private String email;
        private String displayName;
        private String role;
        private boolean active;
        private String createdAt;
        private String updatedAt;

        public long getId() { return id; }
        public String getEmail() { return email; }
        public String getDisplayName() { return displayName; }
        public String getRole() { return role; }
        public boolean getActive() { return active; }
        public String getCreatedAt() { return createdAt; }
        public String getUpdatedAt() { return updatedAt; }
    }

    @FXML
    private void onCreateUser() {
        if (session == null || !session.isAdmin()) {
            dialog(Alert.AlertType.ERROR, "Unauthorized", "Only admins can create users.");
            return;
        }
        Dialog<CreateUserForm> dlg = createUserDialog();
        dlg.showAndWait().ifPresent(form -> {
            if (form.email == null || form.email.isBlank() || form.password == null || form.password.isBlank()) {
                dialog(Alert.AlertType.WARNING, "Missing fields", "Email and password are required.");
                return;
            }
            String display = (form.displayName == null || form.displayName.isBlank()) ? form.email : form.displayName;
            String role = (form.role == null || form.role.isBlank()) ? "user" : form.role.trim().toLowerCase();
            if (!role.equals("user") && !role.equals("admin")) role = "user";

            String body = "{\"email\":\"" + displayQuotes(form.email) + "\","
                        + "\"password\":\"" + displayQuotes(form.password) + "\","
                        + "\"displayName\":\"" + displayQuotes(display) + "\","
                        + "\"role\":\"" + role + "\"}";

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(session.baseUrl() + "/admin/users"))
                    .header("Authorization", "Bearer " + session.token())
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(8))
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();

            setStatus("Creating user...");
            http.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                    .thenAccept(resp -> {
                        if (resp.statusCode() == 201) {
                            Platform.runLater(() -> {
                                setStatus("User created.");
                                // --- NEW: refresh local SQLite cache from server, then table ---
                                if (sync != null) sync.refreshUsersCacheIfAdmin();
                                onRefresh();
                            });
                        } else {
                            Platform.runLater(() -> {
                                dialog(Alert.AlertType.ERROR, "Create failed (HTTP " + resp.statusCode() + ")", resp.body());
                                setStatus("Create failed.");
                            });
                        }
                    })
                    .exceptionally(ex -> {
                        ex.printStackTrace();
                        Platform.runLater(() -> setStatus("Network error: " + ex.getMessage()));
                        return null;
                    });
        });
    }

    @FXML
    private void onDeleteUser() {
        if (session == null || !session.isAdmin()) {
            dialog(Alert.AlertType.ERROR, "Unauthorized", "Only admins can delete users.");
            return;
        }

        AdminUser sel = usersTable.getSelectionModel().getSelectedItem();
        if (sel == null) {
            dialog(Alert.AlertType.INFORMATION, "No selection", "Select a row to delete.");
            return;
        }

        // Prevent self-deletion by user ID (kept from your original)
        if (sel.getId() == session.userId()) {
            dialog(Alert.AlertType.WARNING, "Not allowed",
                   "You can't delete your own account while logged in as an admin.");
            return;
        }

        if (!confirm("Delete User",
                "Are you sure you want to delete user id=" + sel.getId() + " (" + sel.getEmail() + ")?")) {
            return;
        }

        HttpRequest req = HttpRequest.newBuilder()
            .uri(URI.create(session.baseUrl() + "/admin/user/" + sel.getId()))
            .header("Authorization", "Bearer " + session.token())
            .timeout(Duration.ofSeconds(8))
            .DELETE()
            .build();

        setStatus("Deleting user " + sel.getId() + "...");
        http.sendAsync(req, HttpResponse.BodyHandlers.ofString())
            .thenAccept((HttpResponse<String> resp) -> {
                if (resp.statusCode() == 200) {
                    Platform.runLater(() -> {
                        setStatus("User deleted.");
                        // --- NEW: refresh local SQLite cache from server, then table ---
                        if (sync != null) sync.refreshUsersCacheIfAdmin();
                        onRefresh();
                    });
                } else {
                    Platform.runLater(() -> {
                        dialog(Alert.AlertType.ERROR,
                               "Delete failed (HTTP " + resp.statusCode() + ")", resp.body());
                        setStatus("Delete failed.");
                    });
                }
            })
            .exceptionally(ex -> {
                ex.printStackTrace();
                Platform.runLater(() -> setStatus("Network error: " + ex.getMessage()));
                return null;
            });
    }

    @FXML
    private void onPromoteDemote() {
        if (session == null || !session.isAdmin()) {
            dialog(Alert.AlertType.ERROR, "Unauthorized", "Only admins can change roles.");
            return;
        }

        AdminUser sel = usersTable.getSelectionModel().getSelectedItem();
        if (sel == null) {
            dialog(Alert.AlertType.INFORMATION, "No selection", "Select a row to promote/demote.");
            return;
        }

        // Block changing your own role (kept from your original)
        if (sel.getId() == session.userId()) {
            dialog(Alert.AlertType.WARNING, "Not allowed",
                   "You can't change your own role while logged in.");
            return;
        }

        String newRole = sel.getRole().equalsIgnoreCase("admin") ? "user" : "admin";
        if (!confirm("Change Role",
                "Change role of user id=" + sel.getId() + " to '" + newRole + "'?")) {
            return;
        }

        String body = "{\"userId\":" + sel.getId() + ",\"role\":\"" + newRole + "\"}";
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(session.baseUrl() + "/admin/users/role"))
                .header("Authorization", "Bearer " + session.token())
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(8))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        setStatus("Updating role...");
        http.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .thenAccept(resp -> {
                    if (resp.statusCode() == 200) {
                        Platform.runLater(() -> {
                            setStatus("Role updated.");
                            // --- NEW: refresh local SQLite cache from server, then table ---
                            if (sync != null) sync.refreshUsersCacheIfAdmin();
                            onRefresh();
                        });
                    } else {
                        Platform.runLater(() -> {
                            dialog(Alert.AlertType.ERROR,
                                   "Role change failed (HTTP " + resp.statusCode() + ")", resp.body());
                            setStatus("Role change failed.");
                        });
                    }
                })
                .exceptionally(ex -> {
                    ex.printStackTrace();
                    Platform.runLater(() -> setStatus("Network error: " + ex.getMessage()));
                    return null;
                });
    }

    /* ------- Small UI helpers ------- */

    private boolean confirm(String title, String msg) {
        Alert a = new Alert(Alert.AlertType.CONFIRMATION);
        a.setTitle(title);
        a.setHeaderText(null);
        a.setContentText(msg);
        var res = a.showAndWait();
        return res.isPresent() && res.get() == ButtonType.OK;
    }

    private static String displayQuotes(String s) { return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\""); }

    private static class CreateUserForm {
        String email;
        String password;
        String displayName;
        String role; // "user" | "admin"
    }

    private Dialog<CreateUserForm> createUserDialog() {
        Dialog<CreateUserForm> dlg = new Dialog<>();
        dlg.setTitle("Create User");
        dlg.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);

        TextField email = new TextField();
        email.setPromptText("email");
        PasswordField pwd = new PasswordField();
        pwd.setPromptText("password");
        TextField display = new TextField();
        display.setPromptText("display name (optional)");

        ChoiceBox<String> role = new ChoiceBox<>();
        role.getItems().addAll("user", "admin");
        role.setValue("user");

        GridPane gp = new GridPane();
        gp.setHgap(8); gp.setVgap(8);
        gp.addRow(0, new Label("Email:"), email);
        gp.addRow(1, new Label("Password:"), pwd);
        gp.addRow(2, new Label("Display name:"), display);
        gp.addRow(3, new Label("Role:"), role);
        dlg.getDialogPane().setContent(gp);

        dlg.setResultConverter(btn -> {
            if (btn == ButtonType.OK) {
                CreateUserForm f = new CreateUserForm();
                f.email = email.getText();
                f.password = pwd.getText();
                f.displayName = display.getText();
                f.role = role.getValue();
                return f;
            }
            return null;
        });
        return dlg;
    }

    /** Returns true if the selected table user is the same as the logged-in admin. */
    private boolean isSelf(AdminUser sel) {
        if (sel == null || session == null) return false;

        // Prefer comparing by userId if SessionContext exposes it:
        try {
            // If you have session.userId(), uncomment this:
            // return sel.getId() == session.userId();
        } catch (Throwable ignore) { /* method may not exist in your SessionContext */ }

        // Fallback to email comparison (case-insensitive)
        try {
            String selEmail = sel.getEmail();
            // If you have session.email(), use it directly:
            // return selEmail != null && selEmail.equalsIgnoreCase(session.email());
            // If not, reflect to session.email():
            String me = (String) SessionContext.class.getMethod("email").invoke(session);
            return selEmail != null && me != null && selEmail.equalsIgnoreCase(me);
        } catch (Throwable ignore) {
            return false;
        }
    }

    // In com.mycompany.javafxapplication1.AdminController
    @FXML
    private void onViewAuditLog() {
        try {
            javafx.fxml.FXMLLoader fxm = new javafx.fxml.FXMLLoader(getClass().getResource("AuditLog.fxml"));
            javafx.scene.Parent root = fxm.load();
            AuditLogController c = fxm.getController();
            // Pass session to the new controller
            c.initWithSession(session);
            Stage stage = new Stage();
            stage.setTitle("Audit Log");
            stage.setScene(new javafx.scene.Scene(root, 900, 560));
            stage.initOwner(usersTable.getScene().getWindow());
            stage.show();
        } catch (Exception ex) {
            ex.printStackTrace();
            dialog(Alert.AlertType.ERROR, "Open Audit Log failed", ex.getMessage());
        }
    }
}