public class PartitionerRWResp {
    public String correlationId;
    public String jobId;
    public String status;         // COMPLETED | FAILED
    public String message;
    public Long   fileId;
    public String error;

    // Optional fields:
    public String contentBase64;  // for READ (not used in EXPORT)
    public Long   sizeBytes;      // size after op
    public String exportPath;     // for EXPORT
    public String physicalPath;   
    public String partitionId;
    public String storagePath;

    public static PartitionerRWResp ok(String corr, String jobId, Long fileId,
                                       String msg, String contentBase64,
                                       long sizeBytes, String exportPath, String physicalPath) {
        PartitionerRWResp r = new PartitionerRWResp();
        r.correlationId = corr;
        r.jobId = jobId;
        r.status = "COMPLETED";
        r.message = msg;
        r.fileId = fileId;
        r.contentBase64 = contentBase64;
        r.sizeBytes = sizeBytes;
        r.exportPath = exportPath;
        r.physicalPath = physicalPath;      
        r.storagePath = physicalPath;     // <= ADD

        return r;
    }

    public static PartitionerRWResp err(String corr, String jobId, Long fileId, String errMsg) {
        PartitionerRWResp r = new PartitionerRWResp();
        r.correlationId = corr;
        r.jobId = jobId;
        r.status = "FAILED";
        r.message = "FAILED";
        r.fileId = fileId;
        r.error = errMsg;
        return r;
    }
}