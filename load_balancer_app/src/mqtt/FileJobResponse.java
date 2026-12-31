public class FileJobResponse {
    public String correlationId;
    public String jobId;
    public String status;   // "QUEUED" | "COMPLETED" | "FAILED"
    public String message;
}