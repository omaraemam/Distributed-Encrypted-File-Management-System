// SftpClient.java (File Partitioner)
// Minimal SFTP helper using JSch for sequential put/get/delete/mkdirs/list.
// Requires: jsch-0.1.55.jar (place in ./lib and ensure your start.sh classpath includes ./lib/*)

import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.SftpATTRS;
import com.jcraft.jsch.SftpException;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

public final class SftpClient {

    // -------- Env knobs (safe defaults) --------
    private static final String ENV_KEY_PATH     = "SFTP_KEY_PATH";        // path to private key
    private static final String ENV_KNOWN_HOSTS  = "SFTP_KNOWN_HOSTS";     // optional path
    private static final String ENV_CONN_TIMEOUT = "SFTP_CONNECT_TIMEOUT"; // ms
    private static final String ENV_SESS_TIMEOUT = "SFTP_SESSION_TIMEOUT"; // ms
    private static final String ENV_STRICT_HOSTS = "SFTP_STRICT_HOSTKEY";  // "true"|"false"

    private static final String DEFAULT_KEY_PATH = "/home/ntu-user/.ssh/id_ed25519_storage";
    private static final int    DEFAULT_CONN_MS  = 8000;
    private static final int    DEFAULT_SESS_MS  = 15000;
    private static final boolean DEFAULT_STRICT  = false;

    private static String getenvOrDefault(String k, String def) {
        String v = System.getenv(k);
        return (v == null || v.isBlank()) ? def : v.trim();
    }
    private static int getenvOrDefaultInt(String k, int def) {
        String v = System.getenv(k);
        if (v == null || v.isBlank()) return def;
        try { return Integer.parseInt(v.trim()); } catch (Exception ignore) { return def; }
    }
    private static boolean getenvOrDefaultBool(String k, boolean def) {
        String v = System.getenv(k);
        if (v == null || v.isBlank()) return def;
        return "true".equalsIgnoreCase(v.trim());
    }

    private static final String KEY_PATH     = getenvOrDefault(ENV_KEY_PATH, DEFAULT_KEY_PATH);
    private static final int    CONNECT_MS   = getenvOrDefaultInt(ENV_CONN_TIMEOUT, DEFAULT_CONN_MS);
    private static final int    SESSION_MS   = getenvOrDefaultInt(ENV_SESS_TIMEOUT, DEFAULT_SESS_MS);
    private static final boolean STRICT_HOST = getenvOrDefaultBool(ENV_STRICT_HOSTS, DEFAULT_STRICT);
    private static final String KNOWN_HOSTS  = getenvOrDefault(ENV_KNOWN_HOSTS, "");

    public SftpClient() {}

    // ---------- Public API ----------

    /** Upload bytes to remote (creates parent directories). */
    public void put(String host, int port, String user, String baseDir, String relPath, byte[] data) throws Exception {
        String remotePath = joinUnix(baseDir, relPath);
        withSftp(host, port, user, (sftp) -> {
            ensureParentDirs(sftp, remotePath);
            sftp.put(new java.io.ByteArrayInputStream(data), remotePath);
            return null;
        });
    }

    /** Download bytes from remote. Throws if not found. */
    public byte[] get(String host, int port, String user, String baseDir, String relPath) throws Exception {
        String remotePath = joinUnix(baseDir, relPath);
        return withSftp(host, port, user, (sftp) -> {
            try (InputStream in = sftp.get(remotePath);
                 ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int r;
                while ((r = in.read(buf)) != -1) bos.write(buf, 0, r);
                return bos.toByteArray();
            }
        });
    }

    /** True if file exists on remote target. */
    public boolean exists(String host, int port, String user, String baseDir, String relPath) throws Exception {
        String remotePath = joinUnix(baseDir, relPath);
        return withSftp(host, port, user, (sftp) -> {
            try {
                SftpATTRS attrs = sftp.lstat(remotePath);
                return (attrs != null);
            } catch (SftpException e) {
                // SSH_FX_NO_SUCH_FILE = 2
                if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) return false;
                throw e;
            }
        });
    }

    /** Delete a file; returns true if removed, false if already missing. */
    public boolean delete(String host, int port, String user, String baseDir, String relPath) throws Exception {
        String remotePath = joinUnix(baseDir, relPath);
        return withSftp(host, port, user, (sftp) -> {
            try {
                sftp.rm(remotePath);
                return true;
            } catch (SftpException e) {
                if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) return false;
                throw e;
            }
        });
    }

    /** Create all directories in a remote path (recursive). Accepts either full file path or dir path. */
    public void mkdirs(String host, int port, String user, String baseDir, String relDirOrFilePath, boolean inputIsFilePath) throws Exception {
        String path = joinUnix(baseDir, relDirOrFilePath);
        if (inputIsFilePath) {
            path = parentDir(path);
        }
        final String dirToCreate = path;
        withSftp(host, port, user, (sftp) -> { mkdirsRecursive(sftp, dirToCreate); return null; });
    }

    /** List file names in a directory filtered by (optional) suffix. Returns empty list if dir missing. */
    public List<String> list(String host, int port, String user, String baseDir, String relDir, String suffixFilter) throws Exception {
        String dir = joinUnix(baseDir, relDir);
        return withSftp(host, port, user, (sftp) -> {
            List<String> out = new ArrayList<>();
            try {
                @SuppressWarnings("rawtypes")
                java.util.Vector entries = sftp.ls(dir);
                for (Object o : entries) {
                    ChannelSftp.LsEntry e = (ChannelSftp.LsEntry) o;
                    String name = e.getFilename();
                    if (".".equals(name) || "..".equals(name)) continue;
                    if (suffixFilter != null && !suffixFilter.isBlank() && !name.endsWith(suffixFilter)) continue;
                    out.add(name);
                }
            } catch (SftpException e) {
                if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) return out; // dir doesn't exist -> empty
                throw e;
            }
            return out;
        });
    }

    // ---------- Internal plumbing ----------

    private interface SftpFn<T> { T apply(ChannelSftp sftp) throws Exception; }

    private <T> T withSftp(String host, int port, String user, SftpFn<T> fn) throws Exception {
        Session session = null;
        ChannelSftp sftp = null;
        try {
            JSch jsch = new JSch();

            // Optional known_hosts for stricter verification (disabled by default)
            if (!KNOWN_HOSTS.isBlank()) {
                try { jsch.setKnownHosts(KNOWN_HOSTS); } catch (Exception ignore) {}
            }
            // Identity (no passphrase assumed)
            jsch.addIdentity(KEY_PATH);

            session = jsch.getSession(user, host, port);

            // Config: disable host key checking by default (Docker dynamic hosts)
            Properties cfg = new Properties();
            cfg.put("StrictHostKeyChecking", STRICT_HOST ? "yes" : "no");
            // Prefer modern key exchange and ciphers (fallback to JSch defaults otherwise)
            cfg.put("kex", "curve25519-sha256,curve25519-sha256@libssh.org,diffie-hellman-group14-sha1");
            cfg.put("server_host_key", "ssh-ed25519,ssh-rsa");
            session.setConfig(cfg);

            session.connect(CONNECT_MS);
            session.setTimeout(SESSION_MS);

            com.jcraft.jsch.Channel ch = session.openChannel("sftp");
            ch.connect(CONNECT_MS);
            sftp = (ChannelSftp) ch;

            sftp.setFilenameEncoding("UTF-8");
            return fn.apply(sftp);

        } finally {
            try { if (sftp != null && sftp.isConnected()) sftp.disconnect(); } catch (Exception ignore) {}
            try { if (session != null && session.isConnected()) session.disconnect(); } catch (Exception ignore) {}
        }
    }

    private static void ensureParentDirs(ChannelSftp sftp, String remoteFilePath) throws Exception {
        String parent = parentDir(remoteFilePath);
        mkdirsRecursive(sftp, parent);
    }

    private static String parentDir(String path) {
        if (path == null || path.isBlank()) return "/";
        int idx = path.lastIndexOf('/');
        if (idx <= 0) return "/";
        return path.substring(0, idx);
    }

    private static void mkdirsRecursive(ChannelSftp sftp, String dir) throws Exception {
        String norm = normalizeUnix(dir);
        if (norm.equals("/")) return;

        String[] parts = norm.split("/");
        StringBuilder cur = new StringBuilder();
        for (String p : parts) {
            if (p == null || p.isBlank()) continue;
            cur.append('/').append(p);
            String path = cur.toString();
            try {
                SftpATTRS attrs = sftp.lstat(path);
                if (attrs != null && !attrs.isDir()) {
                    throw new IllegalStateException("Remote path exists but is not a directory: " + path);
                }
            } catch (SftpException e) {
                if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) {
                    try { sftp.mkdir(path); } catch (SftpException e2) {
                        // TOCTOU: directory may have been created by another process — recheck
                        try { sftp.lstat(path); } catch (SftpException e3) { throw e2; }
                    }
                } else {
                    throw e;
                }
            }
        }
    }

    // Join base + rel and normalize repeated slashes.
    public static String joinUnix(String base, String rel) {
        String a = normalizeUnix(base);
        String b = normalizeUnix(rel);
        if (a.endsWith("/")) a = a.substring(0, a.length() - 1);
        if (b.startsWith("/")) b = b.substring(1);
        return a + "/" + b;
    }

    private static String normalizeUnix(String p) {
        if (p == null) return "/";
        String s = p.replace('\\', '/').trim();
        // collapse multiple slashes
        s = s.replaceAll("/{2,}", "/");
        if (!s.startsWith("/")) s = "/" + s;
        // remove trailing slash except root
        if (s.length() > 1 && s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }
}