import java.time.Instant;
import java.util.UUID;

public class Job {

    public final String jobId;
    public final String correlationId;   // keeps GUI <-> LB messages linked
    public final JobType type;

    public final String user;
    public final String fileName;

    public final long estimatedCost;     // used by SJN (e.g., file size)
    public final int priority;           // used by Priority Scheduling

    public final String replyTopic;      // GUI response topic

    public final Instant createdAt;
    public final long createdAtMillis;

    public Job(String correlationId,
               JobType type,
               String user,
               String fileName,
               long estimatedCost,
               int priority,
               String replyTopic) {

        this.jobId = UUID.randomUUID().toString();
        this.correlationId = (correlationId == null || correlationId.isBlank())
                ? UUID.randomUUID().toString()
                : correlationId;

        this.type = type;
        this.user = user;
        this.fileName = fileName;
        this.estimatedCost = estimatedCost;
        this.priority = priority;
        this.replyTopic = replyTopic;

        this.createdAt = Instant.now();
        this.createdAtMillis = System.currentTimeMillis();
    }

    @Override
    public String toString() {
        return "Job{id=" + jobId +
                ", corr=" + correlationId +
                ", type=" + type +
                ", user=" + user +
                ", file=" + fileName +
                ", cost=" + estimatedCost +
                ", prio=" + priority +
                ", replyTopic=" + replyTopic +
                "}";
    }
}