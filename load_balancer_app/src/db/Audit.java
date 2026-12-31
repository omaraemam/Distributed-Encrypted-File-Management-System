import java.sql.Connection;

/** Tiny facade that logs audit events to MySQL via AuditLogDao. */
public final class Audit {
    private Audit() {}

    /** Convenience: MQTT/unknown IP */
    public static void fileOp(long actorId,
                              String action,
                              Long targetId,
                              String targetHuman,   // we store filename here for readability
                              boolean success,
                              String details) {
        fileOpWithIp(actorId, action, targetId, targetHuman, success, details, "mqtt");
    }

    /** Full version with IP (use in HTTP handlers). */
    public static void fileOpWithIp(long actorId,
                                    String action,
                                    Long targetId,
                                    String targetHuman,
                                    boolean success,
                                    String details,
                                    String ip) {
        String actorEmail = "";
        try {
            String email = UserDao.findEmailById(actorId);
            actorEmail = (email == null ? "" : email);
        } catch (Exception ignore) {
            actorEmail = "";
        }

        try (Connection c = Db.getConnection()) {
            AuditLogDao.ensureSchema(c);
            AuditLogDao.log(
                    c,
                    actorId,
                    actorEmail,
                    action,
                    targetId,                 // we put fileId here (target_user_id)
                    (targetHuman == null || targetHuman.isBlank()) ? null : targetHuman, // filename into target_email
                    success,
                    ip,
                    details
            );
        } catch (Exception e) {
            // auditing must never break the main flow
            e.printStackTrace();
        }
    }
}