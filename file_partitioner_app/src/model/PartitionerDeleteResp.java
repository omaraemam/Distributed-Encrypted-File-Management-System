
// src/model/PartitionerDeleteResp.java
public class PartitionerDeleteResp {
    public String correlationId;
    public String jobId;
    public String status;       // COMPLETED | FAILED
    public String message;
    public Long   fileId;
    public String physicalPath; // optional helper

    public static PartitionerDeleteResp ok(String corr, String job, Long fid, String path, String msg) {
        PartitionerDeleteResp r = new PartitionerDeleteResp();
        r.correlationId = corr; r.jobId = job; r.fileId = fid;
        r.status = "COMPLETED"; r.physicalPath = path; r.message = msg;
        return r;
    }
    public static PartitionerDeleteResp err(String corr, String job, Long fid, String msg) {
        PartitionerDeleteResp r = new PartitionerDeleteResp();
        r.correlationId = corr; r.jobId = job; r.fileId = fid;
        r.status = "FAILED"; r.message = msg;
        return r;
    }
}