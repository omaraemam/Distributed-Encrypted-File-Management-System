public class PartitionerCreateResp {
    public String correlationId;
    public String jobId;
    public String status;       // COMPLETED | FAILED
    public String message;
    public Long   fileId;
    public String physicalPath;
    public Long   sizeBytes;
    public String error;

    public static PartitionerCreateResp ok(String corr, String jobId, Long fileId, String path, long size, String msg) {
        PartitionerCreateResp r = new PartitionerCreateResp();
        r.correlationId = corr;
        r.jobId = jobId;
        r.status = "COMPLETED";
        r.message = msg;
        r.fileId = fileId;
        r.physicalPath = path;
        r.sizeBytes = size;
        return r;
    }
    public static PartitionerCreateResp err(String corr, String jobId, Long fileId, String errMsg) {
        PartitionerCreateResp r = new PartitionerCreateResp();
        r.correlationId = corr;
        r.jobId = jobId;
        r.status = "FAILED";
        r.message = "FAILED";
        r.fileId = fileId;
        r.error = errMsg;
        return r;
    }
}