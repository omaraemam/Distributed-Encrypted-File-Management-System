package com.mycompany.javafxapplication1;

public class FileJobRequest {
    public String action;
    public String user;
    public String fileName;
    public Long sizeBytes;
    public Integer priority;
    public String replyTo;

    public FileJobRequest(String action, String user, String fileName, Long sizeBytes, Integer priority, String replyTo) {
        this.action = action;
        this.user = user;
        this.fileName = fileName;
        this.sizeBytes = sizeBytes;
        this.priority = priority;
        this.replyTo = replyTo;
    }
}