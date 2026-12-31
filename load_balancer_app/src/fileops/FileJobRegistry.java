import java.util.concurrent.ConcurrentHashMap;

public class FileJobRegistry {
    private static final ConcurrentHashMap<String, Long> map = new ConcurrentHashMap<>();

    public static void put(String jobId, Long fileId) {
        if (jobId != null && fileId != null) map.put(jobId, fileId);
    }

    public static Long get(String jobId) {
        return (jobId == null) ? null : map.get(jobId);
    }

    public static void remove(String jobId) {
        if (jobId != null) map.remove(jobId);
    }

    public static int size() {
        return map.size();
    }
}