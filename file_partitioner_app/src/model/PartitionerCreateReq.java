public class PartitionerCreateReq {
    public String correlationId;
    public String jobId;
    public String action;    // "CREATE"
    public Long   fileId;
    public String fileName;
    public String replyTo;
    public String mimeType;  // optional
}