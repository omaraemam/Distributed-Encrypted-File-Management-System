import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

/**
 * PartitionerWorker
 *
 * - Handles CREATE / READ / WRITE / WRITE_CHUNK / EXPORT / DELETE
 * - Supports SFTP-first chunk placement and cross-node discovery/assembly.
 * - Local chunk vault path: /data/files/<fileId>/chunks/<idx>.part   (unchanged)
 * - FINAL file path (NEW):  /data/files/u<ownerId>/f<fileId>/<fileName>
 *
 * Notes for GUI "Open & Edit":
 *   - READ returns contentBase64 from the exact per-owner/per-file path or assembled.
 *   - WRITE with small payload (< CHUNK_SIZE) overwrites that exact final path.
 *   - WRITE with large payload re-chunks server-side (no accidental final).
 */
public class PartitionerWorker {

    // ---------------- SFTP helper ----------------
    private static final SftpClient SFTP = new SftpClient();

    // ---------------- DELETE DTOs ----------------
    public static class PartitionerDeleteReq {
        public String correlationId;
        public String jobId;
        public String action;
        public Long   fileId;
        public String fileName;
        public String replyTo;

        // SFTP discovery info (optional; when present we remove remote chunks)
        public Long     ownerId;
        public String[] scanTargets; // "host:port"
        public String   sftpBaseDir; // e.g., "/data/files"
    }

    public static class PartitionerDeleteResp {
        public String correlationId;
        public String jobId;
        public String status; // COMPLETED / FAILED
        public String message;
        public Long   fileId;
        public String physicalPath;

        public static PartitionerDeleteResp ok(String c, String j, Long id, String p, String msg){
            PartitionerDeleteResp r = new PartitionerDeleteResp();
            r.correlationId = c; r.jobId = j; r.fileId = id; r.physicalPath = p; r.status = "COMPLETED"; r.message = msg;
            return r;
        }
        public static PartitionerDeleteResp err(String c, String j, Long id, String msg){
            PartitionerDeleteResp r = new PartitionerDeleteResp();
            r.correlationId = c; r.jobId = j; r.fileId = id; r.status = "FAILED"; r.message = msg;
            return r;
        }
    }

    // Simple per-file lock objects (not persisted; good enough for single-process FP)
    private static final ConcurrentHashMap<Long, Object> FILE_LOCKS = new ConcurrentHashMap<>();
    private static Object lockFor(long fileId) { return FILE_LOCKS.computeIfAbsent(fileId, k -> new Object()); }

    // Effective CHUNK_SIZE: env/compose (MqttConfig) if set; else default 4 KB
    private static final int DEFAULT_CHUNK_SIZE = 4 * 1024;
    private static int effectiveChunkSize() {
        int c = MqttConfig.CHUNK_SIZE;
        return (c > 0 ? c : DEFAULT_CHUNK_SIZE);
    }

    // ---------------- Helpers: final file path ----------------

    /**
     * Compute the per-owner/per-file final path: /data/files/u<ownerId>/f<fileId>/<fileName>
     * If ownerId or fileId is missing (back-compat), falls back to /data/files/<fileName>.
     */
    private static Path finalPath(Path base, Long ownerId, Long fileId, String fileName) {
        if (ownerId != null && fileId != null) {
            Path dir = base.resolve("u" + ownerId).resolve("f" + fileId).normalize();
            return dir.resolve(fileName).normalize();
        }
        return base.resolve(fileName).normalize();
    }

    /** Ensure the parent dir for the final path exists and is safe. */
    private static void ensureFinalParent(Path base, Path finalPath) throws Exception {
        if (!finalPath.normalize().startsWith(base.normalize())) {
            throw new IllegalArgumentException("invalid final path");
        }
        Files.createDirectories(finalPath.getParent());
    }

    // ---------------- CREATE (unchanged behavior; still writes stub if configured) ----------------
    public PartitionerCreateResp create(PartitionerCreateReq req) throws Exception {
        if (req == null || req.fileName == null || req.fileName.isBlank())
            throw new IllegalArgumentException("invalid create req");

        Path base = Paths.get(MqttConfig.BASE_DIR).toAbsolutePath().normalize();
        Files.createDirectories(base);

        // NOTE: CreateReq may not carry ownerId today. To avoid widening LB DTOs now,
        // we keep the legacy behavior (optional stub at base/<fileName>).
        // Later we can extend CreateReq to include ownerId and switch to finalPath().
        Path filePath = base.resolve(req.fileName).normalize();
        if (!filePath.startsWith(base)) throw new IllegalArgumentException("invalid filename path");

        Path tmp = base.resolve(req.fileName + "." + tmpToken(req) + ".tmp").normalize();
        cleanupTmp(tmp);

        long written = 0;
        try (OutputStream out = Files.newOutputStream(tmp, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
            long toWrite = Math.max(0, MqttConfig.STUB_SIZE);
            if (toWrite > 0) writeZeros(out, toWrite);
            written = toWrite;
        }

        Files.move(tmp, filePath, REPLACE_EXISTING, ATOMIC_MOVE);

        return PartitionerCreateResp.ok(req.correlationId, req.jobId, req.fileId, filePath.toString(), written, "CREATED");
    }

    // ---------------- READ (prefers exact per-owner/per-file final; then SFTP; then local chunks) ----------------
    public PartitionerRWResp read(PartitionerRWReq req) throws Exception {
        if (req == null || req.fileName == null || req.fileName.isBlank())
            throw new IllegalArgumentException("invalid read req");

        Path base = Paths.get(MqttConfig.BASE_DIR).toAbsolutePath().normalize();
        Files.createDirectories(base);

        // 1) FINAL FILE (per-owner/per-file) WINS
        Path finalPath = finalPath(base, req.ownerId, req.fileId, req.fileName);
        ensureFinalParent(base, finalPath); // ensure dir exists for future writes but don't create file
        if (Files.exists(finalPath)) {
            byte[] data = Files.readAllBytes(finalPath);
            String b64 = java.util.Base64.getEncoder().encodeToString(data);
            return PartitionerRWResp.ok(req.correlationId, req.jobId, req.fileId,
                    "READ OK", b64, data.length, null, finalPath.toString());
        }

        // 2) Prefer SFTP discovery (for chunked/shared)
        if (sftpReadHintsPresent(req)) {
            if (req.fileId == null) throw new IllegalStateException("READ (SFTP): missing fileId");
            final long ownerId = req.ownerId;
            final long fileId  = req.fileId;

            synchronized (lockFor(fileId)) {
                // Determine indices
                List<Integer> indices;
                if (req.totalChunks != null && req.totalChunks > 0) {
                    indices = rangeList(0, req.totalChunks - 1);
                } else {
                    SortedSet<Integer> union = sftpListChunksUnion(req.scanTargets, req.sftpBaseDir, ownerId, fileId);
                    if (union.isEmpty()) throw new IllegalStateException("READ (SFTP): no chunks found for file " + fileId);
                    int max = union.last();
                    for (int i = 0; i <= max; i++) if (!union.contains(i))
                        throw new IllegalStateException("READ (SFTP): missing chunk " + i + " for file " + fileId);
                    indices = rangeList(0, max);
                }

                // Fetch all chunks
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                for (int idx : indices) {
                    byte[] chunk = sftpFetchChunk(req.scanTargets, req.sftpBaseDir, ownerId, fileId, idx);
                    if (chunk == null) throw new IllegalStateException("READ (SFTP): chunk " + idx + " not found anywhere");
                    bos.write(chunk);
                }
                byte[] data = bos.toByteArray();
                String b64  = java.util.Base64.getEncoder().encodeToString(data);
                return PartitionerRWResp.ok(req.correlationId, req.jobId, req.fileId,
                        "READ ASSEMBLED (sftp)", b64, data.length, null, null);
            }
        }

        // 3) Local chunk assembly fallback (legacy vault)
        if (req.fileId == null) {
            throw new IllegalStateException("File not found: no final and no fileId to locate chunks for " + req.fileName);
        }

        Path fileDir   = base.resolve(String.valueOf(req.fileId)).normalize();
        Path chunksDir = fileDir.resolve("chunks").normalize();
        if (!fileDir.startsWith(base) || !chunksDir.startsWith(base))
            throw new IllegalArgumentException("invalid staging path");

        // Optional self-heal empty final at the exact per-id path
        if (!Files.exists(finalPath) && !Files.exists(chunksDir)) {
            ensureFinalParent(base, finalPath);
            Files.write(finalPath, new byte[0], StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            String b64 = java.util.Base64.getEncoder().encodeToString(new byte[0]);
            return PartitionerRWResp.ok(req.correlationId, req.jobId, req.fileId,
                    "READ OK (self-healed empty final)", b64, 0, null, finalPath.toString());
        }

        if (!Files.exists(chunksDir)) {
            throw new IllegalStateException("File not found (no final and no chunks dir): " + chunksDir);
        }

        synchronized (lockFor(req.fileId)) {
            int total = (req.totalChunks != null && req.totalChunks > 0)
                    ? req.totalChunks
                    : detectTotalChunks(chunksDir);

            if (total <= 0 || !allChunksPresent(chunksDir, total)) {
                throw new IllegalStateException("File not found or incomplete chunks for id=" + req.fileId);
            }

            byte[] data = assembleToBytes(chunksDir, total);
            String b64  = java.util.Base64.getEncoder().encodeToString(data);
            return PartitionerRWResp.ok(req.correlationId, req.jobId, req.fileId,
                    "READ ASSEMBLED (local)", b64, data.length, null, null);
        }
    }

    // ---------------- WRITE (whole-buffer; conditionally chunk server-side) ----------------
    public PartitionerRWResp write(PartitionerRWReq req) throws Exception {
        if (req == null || req.fileName == null || req.fileName.isBlank())
            throw new IllegalArgumentException("invalid write req");
        if (req.contentBase64 == null || req.contentBase64.isBlank())
            throw new IllegalArgumentException("WRITE requires contentBase64");

        byte[] data = Base64.getDecoder().decode(req.contentBase64);
        int chunkSize = effectiveChunkSize();

        Path base = Paths.get(MqttConfig.BASE_DIR).toAbsolutePath().normalize();
        Files.createDirectories(base);

        // Final target path (uses ownerId/fileId if available; else legacy base/<fileName>)
        Path finalPath = finalPath(base, req.ownerId, req.fileId, req.fileName);
        ensureFinalParent(base, finalPath);

        // If payload is small (< CHUNK_SIZE): write a single final file (no chunking)
        if (data.length < chunkSize) {
            Path tmp = finalPath.getParent().resolve(req.fileName + "." + tmpToken(req) + ".tmp").normalize();

            try (OutputStream out = Files.newOutputStream(tmp, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
                out.write(data);
            }
            Files.move(tmp, finalPath, REPLACE_EXISTING, ATOMIC_MOVE);

            return PartitionerRWResp.ok(req.correlationId, req.jobId, req.fileId,
                    "WRITE OK (single)", null, data.length, null, finalPath.toString());
        }

        // Otherwise: CHUNK server-side (do NOT write final) -> requires fileId
        if (req.fileId == null) {
            throw new IllegalArgumentException("WRITE (chunked) requires fileId");
        }

        int totalChunks = chunkifyAndStore(base, req.fileId, req.fileName, data, chunkSize);

        String msg = "WRITE CHUNKED (server-side) totalChunks=" + totalChunks + " chunkSize=" + chunkSize;
        Path chunksDir = base.resolve(String.valueOf(req.fileId)).resolve("chunks").normalize();
        return PartitionerRWResp.ok(req.correlationId, req.jobId, req.fileId,
                msg, null, data.length, null, chunksDir.toString());
    }

    // ---------------- WRITE_CHUNK (SFTP first; finalize local when complete) ----------------
    public PartitionerRWResp writeChunk(PartitionerRWReq req) throws Exception {
        if (req == null) throw new IllegalArgumentException("invalid writeChunk req");
        if (req.fileId == null) throw new IllegalArgumentException("WRITE_CHUNK requires fileId");
        if (req.fileName == null || req.fileName.isBlank()) throw new IllegalArgumentException("WRITE_CHUNK requires fileName");
        if (req.contentBase64 == null || req.contentBase64.isBlank()) throw new IllegalArgumentException("WRITE_CHUNK requires contentBase64");
        if (req.chunkIndex == null || req.totalChunks == null) throw new IllegalArgumentException("WRITE_CHUNK requires chunkIndex and totalChunks");
        if (req.chunkIndex < 0 || req.totalChunks <= 0 || req.chunkIndex >= req.totalChunks)
            throw new IllegalArgumentException("Invalid chunk range (chunkIndex/totalChunks)");

        byte[] data = Base64.getDecoder().decode(req.contentBase64);

        // Preferred SFTP path (requires placement for THIS chunk)
        try {
            if (sftpWritePlacementPresent(req)) {
                var p = req.placements[0];
                final String host = p.host;
                final int    port = (p.port != null ? p.port : 22);
                final String user = (p.user != null && !p.user.isBlank())
                        ? p.user
                        : getenvOrDefault("SFTP_USER", "ntu-user");
                final String baseDir = req.sftpBaseDir;
                final String relPath = p.relPath;

                SFTP.put(host, port, user, baseDir, relPath, data);

                String remoteFull = SftpClient.joinUnix(baseDir, relPath);
                String msg = "CHUNK STORED (sftp " + host + ":" + port + ") idx=" + req.chunkIndex + "/" + (req.totalChunks - 1);
                return PartitionerRWResp.ok(req.correlationId, req.jobId, req.fileId,
                        msg, null, data.length, null, remoteFull);
            }
        } catch (Exception sftpErr) {
            return PartitionerRWResp.err(req.correlationId, req.jobId, req.fileId,
                    "SFTP write failed: " + sftpErr.getMessage());
        }

        // Fallback local chunk-vault
        Path base = Paths.get(MqttConfig.BASE_DIR).toAbsolutePath().normalize();
        Files.createDirectories(base);
        Path fileDir   = base.resolve(String.valueOf(req.fileId)).normalize();
        Path chunksDir = fileDir.resolve("chunks").normalize();
        if (!fileDir.startsWith(base) || !chunksDir.startsWith(base))
            throw new IllegalArgumentException("Invalid staging path");

        Files.createDirectories(chunksDir);
        Path partPathTmp = chunksDir.resolve(req.chunkIndex + ".part.tmp").normalize();
        Path partPath    = chunksDir.resolve(req.chunkIndex + ".part").normalize();

        try (OutputStream out = Files.newOutputStream(partPathTmp, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
            out.write(data);
        }
        Files.move(partPathTmp, partPath, REPLACE_EXISTING, ATOMIC_MOVE);

        // ---- Finalize if last chunk or all present ----
        synchronized (lockFor(req.fileId)) {
            boolean haveAll = allChunksPresent(chunksDir, req.totalChunks);
            boolean isFinal = Boolean.TRUE.equals(req.isFinal); // Hint from GUI/LB

            if (isFinal || haveAll) {
                // Assemble to final per-owner/per-file path
                Path finalPath = finalPath(base, req.ownerId, req.fileId, req.fileName);
                ensureFinalParent(base, finalPath);

                Path tmpOut = finalPath.getParent().resolve(req.fileName + "." + tmpToken(req) + ".assembling").normalize();
                assembleToPath(chunksDir, req.totalChunks, tmpOut);
                Files.move(tmpOut, finalPath, REPLACE_EXISTING, ATOMIC_MOVE);

                long finalSize = Files.size(finalPath);

                String msg = "CHUNK STORED + FINALIZED (local) idx=" + req.chunkIndex + "/" + (req.totalChunks - 1)
                           + (isFinal ? " [isFinal]" : " [all present]");
                return PartitionerRWResp.ok(req.correlationId, req.jobId, req.fileId,
                        msg, null, (int) finalSize, null, finalPath.toString());
            }
        }

        // Not finalized yet -> just ack this chunk
        return PartitionerRWResp.ok(req.correlationId, req.jobId, req.fileId,
                "CHUNK STORED (local) idx=" + req.chunkIndex + "/" + (req.totalChunks - 1),
                null, data.length, null, partPath.toString());
    }

    // ---------------- EXPORT (prefer final per-id path; else SFTP; else local chunks) ----------------
    public PartitionerRWResp export(PartitionerRWReq req) throws Exception {
        if (req == null || req.fileName == null || req.fileName.isBlank())
            throw new IllegalArgumentException("invalid export req");

        Path base   = Paths.get(MqttConfig.BASE_DIR).toAbsolutePath().normalize();
        Path export = Paths.get(MqttConfig.EXPORT_DIR).toAbsolutePath().normalize();
        Files.createDirectories(base);
        Files.createDirectories(export);

        Path dst = export.resolve(req.fileName).normalize();
        if (!dst.startsWith(export)) throw new IllegalArgumentException("invalid export path");

        // 0) If a final file exists at the exact per-id path -> copy it
        Path finalPath = finalPath(base, req.ownerId, req.fileId, req.fileName);
        if (Files.exists(finalPath)) {
            Files.copy(finalPath, dst, REPLACE_EXISTING);
            long size = Files.size(finalPath);
            return PartitionerRWResp.ok(req.correlationId, req.jobId, req.fileId,
                    "EXPORTED (from final)", null, size, dst.toString(), finalPath.toString());
        }

        // 1) Prefer SFTP assembly
        if (sftpReadHintsPresent(req)) {
            if (req.fileId == null) throw new IllegalStateException("EXPORT (SFTP): missing fileId");
            final long ownerId = req.ownerId;
            final long fileId  = req.fileId;

            synchronized (lockFor(fileId)) {
                // Determine indices
                List<Integer> indices;
                if (req.totalChunks != null && req.totalChunks > 0) {
                    indices = rangeList(0, req.totalChunks - 1);
                } else {
                    SortedSet<Integer> union = sftpListChunksUnion(req.scanTargets, req.sftpBaseDir, ownerId, fileId);
                    if (union.isEmpty()) {
                        PartitionerRWResp viaRead = exportViaReadFallback(req, dst);
                        if (viaRead != null) return viaRead;
                        throw new IllegalStateException("EXPORT (SFTP): no chunks found for file " + fileId);
                    }
                    int max = union.last();
                    for (int i = 0; i <= max; i++) if (!union.contains(i))
                        throw new IllegalStateException("EXPORT (SFTP): missing chunk " + i + " for file " + fileId);
                    indices = rangeList(0, max);
                }

                // Assemble by streaming to a temp export path (memory safe)
                Path tmp = export.resolve(req.fileName + "." + tmpToken(req) + ".assembling").normalize();
                try (OutputStream out = Files.newOutputStream(tmp,
                        StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
                    for (int idx : indices) {
                        byte[] chunk = sftpFetchChunk(req.scanTargets, req.sftpBaseDir, ownerId, fileId, idx);
                        if (chunk == null) throw new IllegalStateException("EXPORT (SFTP): chunk " + idx + " not found anywhere");
                        out.write(chunk);
                    }
                }
                Files.move(tmp, dst, REPLACE_EXISTING, ATOMIC_MOVE);
                long size = Files.size(dst);

                return PartitionerRWResp.ok(req.correlationId, req.jobId, req.fileId,
                        "EXPORTED (assembled sftp)", null, size, dst.toString(), null);
            }
        }

        // 2) Local fallback (legacy vault)
        if (req.fileId == null) {
            PartitionerRWResp viaRead = exportViaReadFallback(req, dst);
            if (viaRead != null) return viaRead;
            throw new IllegalStateException("File not found for export (no fileId): " + req.fileName);
        }

        Path fileDir   = base.resolve(String.valueOf(req.fileId)).normalize();
        Path chunksDir = fileDir.resolve("chunks").normalize();
        if (!fileDir.startsWith(base) || !chunksDir.startsWith(base))
            throw new IllegalArgumentException("invalid staging path");

        if (!Files.exists(chunksDir)) {
            PartitionerRWResp viaRead = exportViaReadFallback(req, dst);
            if (viaRead != null) return viaRead;

            throw new IllegalStateException("File not found for export (no chunks dir): " + req.fileName);
        }

        synchronized (lockFor(req.fileId)) {
            int total = (req.totalChunks != null && req.totalChunks > 0)
                    ? req.totalChunks
                    : detectTotalChunks(chunksDir);

            if (total <= 0 || !allChunksPresent(chunksDir, total)) {
                PartitionerRWResp viaRead = exportViaReadFallback(req, dst);
                if (viaRead != null) return viaRead;

                throw new IllegalStateException("Cannot export; incomplete chunks for id=" + req.fileId);
            }

            Path tmp = export.resolve(req.fileName + "." + tmpToken(req) + ".assembling").normalize();
            assembleToPath(chunksDir, total, tmp);
            Files.move(tmp, dst, REPLACE_EXISTING, ATOMIC_MOVE);
            long size = Files.size(dst);

            return PartitionerRWResp.ok(req.correlationId, req.jobId, req.fileId,
                    "EXPORTED (assembled local)", null, size, dst.toString(), null);
        }
    }

    /** Try to export by reusing READ() logic (handles small finals or SFTP assembly), returns null if not possible. */
    private PartitionerRWResp exportViaReadFallback(PartitionerRWReq req, Path dst) {
        try {
            PartitionerRWResp r = read(req);
            if (r != null && "COMPLETED".equalsIgnoreCase(r.status) && r.contentBase64 != null) {
                byte[] data = Base64.getDecoder().decode(r.contentBase64);
                Files.createDirectories(dst.getParent());
                Files.write(dst, data, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                return PartitionerRWResp.ok(req.correlationId, req.jobId, req.fileId,
                        "EXPORTED (fallback via READ)", null, data.length, dst.toString(), r.physicalPath);
            }
        } catch (Exception ignore) {
            // If READ fails, we fall back to existing error paths
        }
        return null;
    }

    // ---------------- DELETE (SFTP remove + local cleanup) ----------------
    public PartitionerDeleteResp delete(PartitionerDeleteReq req) {
        if (req == null || req.fileName == null || req.fileName.isBlank())
            return PartitionerDeleteResp.err(null, null, null, "invalid delete req");

        try {
            // 1) Try to remove all remote chunks via SFTP (best effort)
            if (req.ownerId != null && req.fileId != null
                    && req.sftpBaseDir != null && !req.sftpBaseDir.isBlank()
                    && req.scanTargets != null && req.scanTargets.length > 0) {
                sftpDeleteAll(req.scanTargets, req.sftpBaseDir, req.ownerId, req.fileId);
            }

            // 2) Local final file + local chunk staging dir cleanup
            Path base = Paths.get(MqttConfig.BASE_DIR).toAbsolutePath().normalize();

            Path finalPath = finalPath(base, req.ownerId, req.fileId, req.fileName);
            if (finalPath.startsWith(base)) {
                Files.deleteIfExists(finalPath);
                // try removing empty /u<owner>/f<fileId> dirs (best effort)
                try { Files.deleteIfExists(finalPath.getParent()); } catch (Exception ignore) {}
                try {
                    Path ownerDir = (req.ownerId != null) ? base.resolve("u" + req.ownerId) : null;
                    if (ownerDir != null) Files.deleteIfExists(ownerDir);
                } catch (Exception ignore) {}
            }

            if (req.fileId != null) {
                Path fileDir = base.resolve(String.valueOf(req.fileId)).normalize();
                if (fileDir.startsWith(base)) {
                    deleteDirectoryQuietly(fileDir);
                }
            }

            return PartitionerDeleteResp.ok(req.correlationId, req.jobId, req.fileId,
                    finalPath.toString(), "Removed (local+remote best-effort)");

        } catch (Exception e) {
            return PartitionerDeleteResp.err(req.correlationId, req.jobId, req.fileId, e.getMessage());
        }
    }

    // ===================== Helpers =====================

    // Split 'data' into <fileId>/chunks/<idx>.part files, each sized chunkSize (last may be smaller).
    // Returns totalChunks written. Does not create the final file.
    private int chunkifyAndStore(Path base, long fileId, String fileName, byte[] data, int chunkSize) throws Exception {
        if (chunkSize <= 0) throw new IllegalArgumentException("chunkSize must be > 0");

        Path fileDir   = base.resolve(String.valueOf(fileId)).normalize();
        Path chunksDir = fileDir.resolve("chunks").normalize();
        if (!fileDir.startsWith(base) || !chunksDir.startsWith(base))
            throw new IllegalArgumentException("Invalid staging path");

        Files.createDirectories(chunksDir);

        // Optional: clean existing .part files to avoid stale mix
        try {
            Files.list(chunksDir)
                 .filter(p -> p.getFileName().toString().endsWith(".part"))
                 .forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignore) {} });
        } catch (Exception ignore) {}

        int totalChunks = (data.length + chunkSize - 1) / chunkSize;
        for (int i = 0; i < totalChunks; i++) {
            int start = i * chunkSize;
            int end   = Math.min(start + chunkSize, data.length);
            byte[] slice = java.util.Arrays.copyOfRange(data, start, end);

            Path partTmp = chunksDir.resolve(i + ".part.tmp").normalize();
            Path part    = chunksDir.resolve(i + ".part").normalize();
            try (OutputStream out = Files.newOutputStream(partTmp,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
                out.write(slice);
            }
            Files.move(partTmp, part, REPLACE_EXISTING, ATOMIC_MOVE);
        }
        return totalChunks;
    }

    // ---- SFTP presence checks ----
    private static boolean sftpWritePlacementPresent(PartitionerRWReq req) {
        return req != null
                && req.ownerId != null
                && req.sftpBaseDir != null && !req.sftpBaseDir.isBlank()
                && req.placements != null && req.placements.length > 0
                && req.placements[0] != null
                && req.placements[0].host != null && !req.placements[0].host.isBlank()
                && req.placements[0].relPath != null && !req.placements[0].relPath.isBlank();
    }

    private static boolean sftpReadHintsPresent(PartitionerRWReq req) {
        return req != null
                && req.ownerId != null
                && req.sftpBaseDir != null && !req.sftpBaseDir.isBlank()
                && req.scanTargets != null && req.scanTargets.length > 0;
    }

    // ---- Discover all chunk indices across nodes ----
    private static SortedSet<Integer> sftpListChunksUnion(String[] scanTargets, String baseDir, long ownerId, long fileId) {
        SortedSet<Integer> union = new TreeSet<>();
        String relDir = "u" + ownerId + "/f" + fileId;
        for (String hp : scanTargets) {
            HostPort t = parseHostPort(hp);
            try {
                List<String> files = SFTP.list(t.host, t.port, userFromEnv(), baseDir, relDir, ".part");
                for (String name : files) {
                    if (name.endsWith(".part")) {
                        String n = name.substring(0, name.length() - 5);
                        try { union.add(Integer.parseInt(n)); } catch (NumberFormatException ignore) {}
                    }
                }
            } catch (Exception ignore) {
                // Node might be down/offline → best-effort discovery
            }
        }
        return union;
    }

    // ---- Fetch a single chunk from whichever target has it ----
    private static byte[] sftpFetchChunk(String[] scanTargets, String baseDir, long ownerId, long fileId, int idx) throws Exception {
        final String relPath = "u" + ownerId + "/f" + fileId + "/" + idx + ".part";
        for (String hp : scanTargets) {
            HostPort t = parseHostPort(hp);
            try {
                boolean ok = SFTP.exists(t.host, t.port, userFromEnv(), baseDir, relPath);
                if (!ok) continue;
                return SFTP.get(t.host, t.port, userFromEnv(), baseDir, relPath);
            } catch (Exception ignore) {
                // try next node
            }
        }
        return null;
    }

    // ---- Delete all chunks across nodes (best-effort) ----
    private static void sftpDeleteAll(String[] scanTargets, String baseDir, long ownerId, long fileId) {
        String relDir = "u" + ownerId + "/f" + fileId;
        for (String hp : scanTargets) {
            HostPort t = parseHostPort(hp);
            try {
                List<String> files = SFTP.list(t.host, t.port, userFromEnv(), baseDir, relDir, null);
                for (String f : files) {
                    try { SFTP.delete(t.host, t.port, userFromEnv(), baseDir, relDir + "/" + f); } catch (Exception ignore) {}
                }
                // best-effort cleanup
                try { sftpRmdirIfEmpty(t, SftpClient.joinUnix(baseDir, relDir)); } catch (Exception ignore) {}
                String relOwner = "u" + ownerId;
                try { sftpRmdirIfEmpty(t, SftpClient.joinUnix(baseDir, relOwner)); } catch (Exception ignore) {}
            } catch (Exception ignore) {
                // node might be down
            }
        }
    }

    private static void sftpRmdirIfEmpty(HostPort t, String absDir) throws Exception {
        // No-op placeholder.
    }

    // ---- Common helpers ----
    private static class HostPort { final String host; final int port; HostPort(String h, int p){host=h;port=p;} }
    private static HostPort parseHostPort(String hp) {
        if (hp == null || hp.isBlank()) return new HostPort("localhost", 22);
        String[] parts = hp.trim().split(":");
        String h = parts[0].trim();
        int p = 22;
        if (parts.length > 1) {
            try { p = Integer.parseInt(parts[1].trim()); } catch (Exception ignore) {}
        }
        return new HostPort(h, p);
    }
    private static String userFromEnv() {
        String u = System.getenv("SFTP_USER");
        return (u == null || u.isBlank()) ? "ntu-user" : u.trim();
    }
    private static List<Integer> rangeList(int a, int b) {
        List<Integer> out = new ArrayList<>(Math.max(0, b - a + 1));
        for (int i = a; i <= b; i++) out.add(i);
        return out;
    }

    // ---- Local assembly helpers ----

    private byte[] assembleToBytes(Path chunksDir, int totalChunks) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        for (int i = 0; i < totalChunks; i++) {
            Path p = chunksDir.resolve(i + ".part").normalize();
            if (!p.startsWith(chunksDir) || !Files.exists(p))
                throw new IllegalStateException("Missing chunk " + i + " during in-memory assembly");
            Files.copy(p, bos);
        }
        return bos.toByteArray();
    }

    private void assembleToPath(Path chunksDir, int totalChunks, Path outPath) throws Exception {
        try (OutputStream out = Files.newOutputStream(outPath,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
            for (int i = 0; i < totalChunks; i++) {
                Path p = chunksDir.resolve(i + ".part").normalize();
                if (!p.startsWith(chunksDir) || !Files.exists(p)) {
                    throw new IllegalStateException("Missing chunk " + i + " during export/finalize assembly");
                }
                Files.copy(p, out);
            }
        }
    }

    private int detectTotalChunks(Path chunksDir) {
        try {
            if (!Files.exists(chunksDir)) return -1;
            List<Integer> idxs = Files.list(chunksDir)
                    .filter(p -> p.getFileName().toString().endsWith(".part"))
                    .map(p -> {
                        String n = p.getFileName().toString().replace(".part", "");
                        try { return Integer.parseInt(n); } catch (Exception e) { return null; }
                    })
                    .filter(Objects::nonNull)
                    .sorted()
                    .collect(Collectors.toList());
            if (idxs.isEmpty()) return -1;
            int max = idxs.get(idxs.size() - 1);
            for (int i = 0; i <= max; i++) {
                if (!idxs.contains(i)) return -1;
            }
            return max + 1;
        } catch (Exception e) {
            return -1;
        }
    }

    private void cleanupTmp(Path tmp) {
        try { Files.deleteIfExists(tmp); } catch (Exception ignore) {}
    }

    private String tmpToken(Object req) {
        try {
            String base = java.util.UUID.randomUUID().toString();
            return base.replaceAll("[^A-Za-z0-9]", "").substring(0, 12);
        } catch (Exception e) {
            return "tmp" + System.currentTimeMillis();
        }
    }

    private static void writeZeros(OutputStream o, long n) throws Exception {
        byte[] buf = new byte[8192];
        long left = n;
        while (left > 0) {
            int w = (int)Math.min(buf.length, left);
            o.write(buf, 0, w);
            left -= w;
        }
    }

    private static boolean allChunksPresent(Path chunksDir, int total) {
        try {
            for (int i = 0; i < total; i++) {
                if (!Files.exists(chunksDir.resolve(i + ".part"))) return false;
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static void deleteDirectoryQuietly(Path dir) {
        try {
            if (!Files.exists(dir)) return;
            Files.walk(dir)
                .sorted(Comparator.reverseOrder())
                .forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (Exception ignore) {}
                });
        } catch (Exception ignore) {}
    }

    private static String getenvOrDefault(String k, String def) {
        String v = System.getenv(k);
        return (v == null || v.isBlank()) ? def : v.trim();
    }
}