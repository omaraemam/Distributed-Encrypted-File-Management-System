package com.mycompany.javafxapplication1;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

/** Lightweight sync: session validate + admin users cache refresh. */
public class SyncManager {
    private final DB local;
    private final String baseUrl;

    public SyncManager(DB local, String baseUrl) {
        this.local = local;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length()-1) : baseUrl;
    }

    /** Validate token with /users/me → update local email/role or clear if invalid */
    public void startupSync() {
        try {
            String token = local.loadSession("token");
            if (token == null || token.isBlank()) return;

            HttpResponse r = httpGet("/users/me", token);
            if (r.code == 200) {
                String email = Json.minExtract(r.body, "email");
                String role  = Json.minExtract(r.body, "role");
                if (email != null) local.saveSession("email", email);
                if (role  != null) local.saveSession("role",  role);
            } else if (r.code == 401) {
                local.deleteSession("token");
                local.deleteSession("email");
                local.deleteSession("role");
            }
        } catch (Exception e) {
            System.err.println("[Sync] startupSync failed: " + e.getMessage());
        }
    }

    /** If admin → fetch full users list into SQLite users_cache */
    public void syncUsersCacheIfAdmin() {
        try {
            String role = local.loadSession("role");
            if (!"admin".equalsIgnoreCase(role)) return;
            String token = local.loadSession("token");
            if (token == null || token.isBlank()) return;

            HttpResponse full = httpGet("/users/list", token);
            if (full.code == 200) {
                List<UserRow> rows = Json.parseUsersArray(full.body);
                local.beginTx();
                try {
                    local.truncateUsersCache();
                    long maxTs = 0L;
                    for (UserRow u : rows) {
                        local.upsertUsersCache(u.id, u.email, u.role, u.updatedAt);
                        if (u.updatedAt > maxTs) maxTs = u.updatedAt;
                    }
                    local.setMeta("users_cache_last_sync", Long.toString(maxTs));
                    local.commitTx();
                } catch (Exception ex) {
                    local.rollbackTxQuiet();
                    throw ex;
                }
            }
        } catch (Exception e) {
            System.err.println("[Sync] users cache sync failed: " + e.getMessage());
        }
    }

    public void refreshUsersCacheIfAdmin() { syncUsersCacheIfAdmin(); }

    // --- HTTP helpers ---
    private HttpResponse httpGet(String path, String token) throws Exception {
        URL url = new URL(baseUrl + path);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("GET");
        if (token != null && !token.isBlank()) {
            conn.setRequestProperty("Authorization", "Bearer " + token);
        }
        conn.setRequestProperty("Accept", "application/json");
        conn.setConnectTimeout(4000);
        conn.setReadTimeout(4000);

        int code = conn.getResponseCode();
        BufferedReader br = new BufferedReader(new InputStreamReader(
            (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream(),
            java.nio.charset.StandardCharsets.UTF_8
        ));
        StringBuilder sb = new StringBuilder();
        for (String line; (line = br.readLine()) != null; ) sb.append(line);
        return new HttpResponse(code, sb.toString());
    }

    private static class HttpResponse { int code; String body; HttpResponse(int c, String b){code=c;body=b;} }
    public static class UserRow { public int id; public String email; public String role; public long updatedAt; }

    /** Minimal JSON parsing for our fixed shape. */
    public static class Json {
        public static String minExtract(String json, String key) {
            if (json == null) return null;
            String needle = "\"" + key + "\":";
            int i = json.indexOf(needle);
            if (i < 0) return null;
            int start = json.indexOf('"', i + needle.length());
            if (start < 0) return null;
            int end = json.indexOf('"', start + 1);
            if (end < 0) return null;
            return json.substring(start + 1, end);
        }
        public static List<UserRow> parseUsersArray(String json) {
            List<UserRow> list = new ArrayList<>();
            if (json == null) return list;
            String t = json.trim();
            if (!t.startsWith("[") || !t.endsWith("]")) return list;
            String body = t.substring(1, t.length()-1).trim();
            if (body.isEmpty()) return list;
            String[] parts = body.split("\\},\\s*\\{");
            for (String part : parts) {
                String obj = part;
                if (!obj.startsWith("{")) obj = "{" + obj;
                if (!obj.endsWith("}")) obj = obj + "}";
                UserRow u = new UserRow();
                u.id        = parseIntField(obj, "id");
                u.email     = parseStrField(obj, "email");
                u.role      = parseStrField(obj, "role");
                u.updatedAt = parseLongField(obj, "updated_at");
                if (u.email != null && u.role != null) list.add(u);
            }
            return list;
        }
        private static int parseIntField(String obj, String key) {
            try { String n = parseNumberString(obj, key); return n == null ? 0 : Integer.parseInt(n); }
            catch (Exception e) { return 0; }
        }
        private static long parseLongField(String obj, String key) {
            try { String n = parseNumberString(obj, key); return n == null ? 0L : Long.parseLong(n); }
            catch (Exception e) { return 0L; }
        }
        private static String parseNumberString(String obj, String key) {
            String needle = "\"" + key + "\":";
            int i = obj.indexOf(needle);
            if (i < 0) return null;
            int j = i + needle.length();
            int k = j;
            while (k < obj.length() && " -0123456789".indexOf(obj.charAt(k)) >= 0) k++;
            return obj.substring(j, k).trim().replaceAll("[^0-9-]", "");
        }
        private static String parseStrField(String obj, String key) {
            String needle = "\"" + key + "\":";
            int i = obj.indexOf(needle);
            if (i < 0) return null;
            int start = obj.indexOf('"', i + needle.length());
            if (start < 0) return null;
            int end = obj.indexOf('"', start + 1);
            if (end < 0) return null;
            return obj.substring(start + 1, end);
        }
    }
}