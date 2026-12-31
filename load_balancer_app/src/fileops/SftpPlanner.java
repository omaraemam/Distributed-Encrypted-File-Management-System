// SftpPlanner.java
import java.util.*;
import java.util.stream.Collectors;

public final class SftpPlanner {

    public static final String ENV_TARGETS   = "SFTP_TARGETS";   // e.g. "file-storage-1:22,file-storage-2:22"
    public static final String ENV_USER      = "SFTP_USER";      // default "ntu-user"
    public static final String ENV_BASE_DIR  = "SFTP_BASE_DIR";  // default "/data/chunks"
    public static final String ENV_MODE      = "SFTP_MODE";      // "hash" (default) | "roundrobin"

    public static final String DEFAULT_USER = "ntu-user";
    public static final String DEFAULT_BASE = "/data/chunks";

    public static class Target {
        public final String host;
        public final int port;
        public Target(String h, int p){ this.host=h; this.port=p; }
        @Override public String toString(){ return host + ":" + port; }
    }

    public static class Placement {
        public int chunkIndex;
        public String host;
        public int    port;
        public String user;
        public String relPath;  // "u<ownerId>/f<fileId>/<chunkIndex>.part"
    }

    private static final List<Target> TARGETS = parseTargets(
            getenvOrDefault(ENV_TARGETS, "") // empty → planner disabled
    );
    private static final String USER     = getenvOrDefault(ENV_USER, DEFAULT_USER);
    private static final String BASE_DIR = getenvOrDefault(ENV_BASE_DIR, DEFAULT_BASE);
    private static final String MODE     = getenvOrDefault(ENV_MODE, "hash");

    private static String getenvOrDefault(String k, String def){
        String v = System.getenv(k);
        return (v == null || v.isBlank()) ? def : v.trim();
    }

    private static List<Target> parseTargets(String csv){
        if (csv == null || csv.isBlank()) return List.of();
        List<Target> list = new ArrayList<>();
        for (String part : csv.split(",")) {
            String t = part.trim();
            if (t.isEmpty()) continue;
            String[] hp = t.split(":");
            String h = hp[0].trim();
            int p = (hp.length > 1 ? safeInt(hp[1].trim(), 22) : 22);
            list.add(new Target(h, p));
        }
        return Collections.unmodifiableList(list);
    }
    private static int safeInt(String s, int def){
        try { return Integer.parseInt(s); } catch(Exception e){ return def; }
    }

    /** Planner is enabled iff we have ≥1 SFTP targets configured. */
    public static boolean enabled(){ return !TARGETS.isEmpty(); }

    /** Returns host:port strings for scanning during READ/EXPORT/DELETE. */
    public static String[] scanTargets(){
        return TARGETS.stream().map(Target::toString).toArray(String[]::new);
    }

    /** Decide which target gets a given chunk. */
    private static Target pick(long fileId, Integer chunkIndex){
        if (TARGETS.isEmpty()) return null;
        if ("roundrobin".equalsIgnoreCase(MODE) && chunkIndex != null && chunkIndex >= 0) {
            int idx = Math.floorMod(chunkIndex, TARGETS.size());
            return TARGETS.get(idx);
        }
        // default: hash by fileId keeps all chunks of a file on the same target
        int idx = Math.floorMod(Long.hashCode(fileId), TARGETS.size());
        return TARGETS.get(idx);
    }

    /** Build placement for a specific chunk. */
    public static Placement planChunk(long ownerId, long fileId, int chunkIndex){
        Target t = pick(fileId, chunkIndex);
        if (t == null) return null;
        Placement p = new Placement();
        p.chunkIndex = chunkIndex;
        p.host = t.host;
        p.port = t.port;
        p.user = USER;
        // keep it simple & deterministic
        p.relPath = "u" + ownerId + "/f" + fileId + "/" + chunkIndex + ".part";
        return p;
    }

    /** Where chunks will live under the remote base directory. */
    public static String baseDir(){ return BASE_DIR; }
}