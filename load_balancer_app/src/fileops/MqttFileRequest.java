public class MqttFileRequest {
    public String correlationId; // optional, GUI can send or leave null
    public String action;        // CREATE / UPLOAD / DOWNLOAD / DELETE
    public String user;          // for logs only (email/username)
    public String fileName;

    // NEW: required for CREATE (numeric users.id from MySQL)
    public Long ownerId;

    // NEW: optional, defaults to application/octet-stream
    public String mimeType;

    // kept for SJN/Priority compatibility, LB ignores these for CREATE
    public Long sizeBytes;       // optional (SJN uses it)
    public Integer priority;     // optional (LB ignores for CREATE)

    public String replyTo;       // topic to respond to (optional)

    @Override
    public String toString() {
        return "MqttFileRequest{corr=" + correlationId +
                ", action=" + action +
                ", user=" + user +
                ", ownerId=" + ownerId +
                ", fileName=" + fileName +
                ", mimeType=" + mimeType +
                ", sizeBytes=" + sizeBytes +
                ", priority=" + priority +
                ", replyTo=" + replyTo +
                "}";
    }
}