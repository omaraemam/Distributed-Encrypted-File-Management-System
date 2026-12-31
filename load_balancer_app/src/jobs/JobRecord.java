import java.time.Instant;

public class JobRecord {
    public final Job job;
    public volatile JobStatus status;

    public volatile Instant queuedAt;
    public volatile Instant dispatchedAt;
    public volatile Instant startedAt;
    public volatile Instant finishedAt;

    public volatile String workerThread;
    public volatile JobResult result;
    public volatile String errorMessage;

    public JobRecord(Job job) {
        this.job = job;
        this.status = JobStatus.QUEUED;
        this.queuedAt = Instant.now();
    }
}