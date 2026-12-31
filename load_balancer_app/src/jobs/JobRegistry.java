import java.util.concurrent.ConcurrentHashMap;

public class JobRegistry {
    private final ConcurrentHashMap<String, JobRecord> map = new ConcurrentHashMap<>();

    public void put(JobRecord rec) {
        map.put(rec.job.jobId, rec);
    }

    public JobRecord get(String jobId) {
        return map.get(jobId);
    }

    public int size() {
        return map.size();
    }
}