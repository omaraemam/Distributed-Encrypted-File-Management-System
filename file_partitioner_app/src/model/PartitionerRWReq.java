// src/model/PartitionerRWReq.java
public class PartitionerRWReq {
    public String correlationId;
    public String jobId;
    /**
     * "READ" | "WRITE" | "EXPORT" | "WRITE_CHUNK"
     * (We keep existing values; new action supports chunked writes)
     */
    public String action;

    public Long   fileId;
    public String fileName;
    public String replyTo;

    // For WRITE and WRITE_CHUNK:
    public String contentBase64;

    // ===== Chunking fields (existing) =====
    /** Zero-based index of this chunk */
    public Integer chunkIndex;
    /** Total number of chunks for the file */
    public Integer totalChunks;
    /** Optional hint for size (bytes) of each chunk (last may be smaller) */
    public Integer chunkSize;
    /** Optional flag that this is the final chunk */
    public Boolean isFinal;

    // ===== NEW: SFTP-based placement & discovery =====
    /** Owner is needed to deterministically compute relPath and directory (u<ownerId>/f<fileId>/...). */
    public Long ownerId;

    /**
     * For WRITE_CHUNK of THIS chunk:
     * LB precomputes where this chunk should be stored and sends exactly one Placement.
     * FP uses host/port/user under sftpBaseDir + relPath to perform SFTP PUT.
     */
    public Placement[] placements;

    /**
     * For READ / EXPORT / DELETE:
     * If we don't have explicit placements, FP can discover chunks by scanning targets.
     * Each entry is "host:port" (e.g., "file-storage-1:22").
     */
    public String[] scanTargets;

    /**
     * SFTP root directory on the storage container (defaults to "/data/chunks").
     * The final file path used is join(sftpBaseDir, placement.relPath).
     */
    public String sftpBaseDir;

    // ----- Nested type for SFTP placement -----
    public static class Placement {
        public Integer chunkIndex; // should match req.chunkIndex for WRITE_CHUNK
        public String host;        // service name reachable inside docker network
        public Integer port;       // usually 22 (or 2222 if you configure differently)
        public String user;        // typically "ntu-user"
        /** Relative path like "u<ownerId>/f<fileId>/<chunkIndex>.part" (no baseDir) */
        public String relPath;
    }
}
