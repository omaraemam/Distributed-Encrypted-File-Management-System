public class FileJobRequest {
    public String action;     // "CREATE" | "UPLOAD" | "DOWNLOAD" | "DELETE"
    public String user;       // e.g., current logged-in username
    public String fileName;
    public Long   sizeBytes;  // for SJN; optional
    public Integer priority;  // 1..10; optional
    public String replyTo;    // must equal MqttConfig.GUI_FILES_RESPONSE

    public FileJobRequest(String action, String user, String fileName, Long sizeBytes, Integer priority, String replyTo) {
        this.action = action;
        this.user = user;
        this.fileName = fileName;
        this.sizeBytes = sizeBytes;
        this.priority = priority;
        this.replyTo = replyTo;
    }
}