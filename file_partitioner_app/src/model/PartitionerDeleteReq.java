
// src/model/PartitionerDeleteReq.java
public class PartitionerDeleteReq {
    public String correlationId;
    public String jobId;
    public String action;     // "DELETE"
    public Long   fileId;
    public String fileName;
    public String replyTo;    // usually lb/files/response or gui/files/response
}
