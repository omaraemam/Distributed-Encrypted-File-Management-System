public class MqttFileResponse {
    public String correlationId;
    public String jobId;
    public String status;   // QUEUED / COMPLETED / FAILED
    public String message;
    public Long fileId;     // NEW: present in CREATE_ACK

    public MqttFileResponse() {}

    public MqttFileResponse(String correlationId, String jobId, String status, String message) {
        this.correlationId = correlationId;
        this.jobId = jobId;
        this.status = status;
        this.message = message;
    }

    public MqttFileResponse(String correlationId, String jobId, String status, String message, Long fileId) {
        this.correlationId = correlationId;
        this.jobId = jobId;
        this.status = status;
        this.message = message;
        this.fileId = fileId;
    }
}