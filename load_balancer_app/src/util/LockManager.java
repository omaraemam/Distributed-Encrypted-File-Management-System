// package your.package.here;  // If you use packages, set the correct one and update imports in callers.

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * LockManager: lightweight, in-memory, per-file operation locks.
 *
 * Use this in the Load Balancer to serialize operations per fileId during:
 *   - READ / EXPORT (download)
 *   - WRITE / WRITE_CHUNK (upload)
 *   - DELETE
 *
 * This helps ensure data integrity and prevent conflicting operations without any DB schema changes.
 *
 * NOTES:
 *   - This is process-local. It works perfectly when you run a single LB instance.
 *   - If you later run multiple LB replicas, switch to a DB or distributed lock.
 *   - Locks are FAIR to reduce starvation risks under contention.
 *   - Always pair tryLock(...) with unlock(...), preferably in a try/finally.
 *
 * Example:
 *   if (!LockManager.tryLock(fileId, 3000)) {
 *       // busy -> NACK with a friendly message
 *       return;
 *   }
 *   try {
 *       // perform op (publish to FP, etc.)
 *   } finally {
 *       LockManager.unlock(fileId);
 *   }
 */
public final class LockManager {

    private LockManager() {}

    /** Holder for a fair ReentrantLock + ref counter so we can evict unused locks. */
    private static final class Entry {
        final ReentrantLock lock = new ReentrantLock(true); // fair
        final AtomicInteger refs = new AtomicInteger(0);
    }

    private static final Map<Long, Entry> LOCKS = new ConcurrentHashMap<>();

    /** Internal: get or create lock entry and bump its refCount. */
    private static Entry acquireEntry(long fileId) {
        Entry e = LOCKS.compute(fileId, (k, oldVal) -> {
            if (oldVal == null) oldVal = new Entry();
            oldVal.refs.incrementAndGet();
            return oldVal;
        });
        return e;
    }

    /** Internal: drop a ref and remove the lock entry if unused. */
    private static void releaseEntry(long fileId, Entry e) {
        if (e.refs.decrementAndGet() <= 0) {
            // Best-effort cleanup; only remove if it's the same instance and not locked.
            LOCKS.computeIfPresent(fileId, (k, cur) -> {
                if (cur == e && !cur.lock.isLocked()) {
                    return null; // remove
                }
                return cur;
            });
        }
    }

    /**
     * Try to lock this fileId within a timeout.
     *
     * @param fileId    the file id
     * @param timeoutMs max time to wait in milliseconds (>= 0)
     * @return true if locked, false if busy/timed out
     */
    public static boolean tryLock(long fileId, long timeoutMs) {
        if (timeoutMs < 0) timeoutMs = 0;
        Entry e = acquireEntry(fileId);
        boolean ok = false;
        try {
            ok = e.lock.tryLock(timeoutMs, TimeUnit.MILLISECONDS);
            return ok;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            if (!ok) {
                // Didn't get the lock -> drop our ref
                releaseEntry(fileId, e);
            }
        }
    }

    /**
     * Unlock a previously locked fileId.
     * Safe to call only if your code successfully obtained the lock.
     * Idempotent with respect to map cleanup (won't throw if map was already trimmed).
     */
    public static void unlock(long fileId) {
        Entry e = LOCKS.get(fileId);
        if (e == null) return;
        try {
            if (e.lock.isHeldByCurrentThread()) {
                e.lock.unlock();
            } else {
                // Not the owner thread; avoid IllegalMonitorStateException
                // This shouldn't happen if callers use try/finally in the same thread.
                System.err.println("[LockManager] unlock called by non-owner thread for fileId=" + fileId);
            }
        } finally {
            releaseEntry(fileId, e);
        }
    }

    // -------------------- Convenience wrappers --------------------

    /**
     * Execute a Runnable under a lock if acquired within timeout.
     * @return true if executed, false if lock could not be acquired in time.
     */
    public static boolean withLock(long fileId, long timeoutMs, Runnable action) {
        Objects.requireNonNull(action, "action");
        if (!tryLock(fileId, timeoutMs)) return false;
        try {
            action.run();
            return true;
        } finally {
            unlock(fileId);
        }
    }

    /**
     * Execute a Callable under a lock if acquired within timeout.
     * @return the callable result if executed; otherwise null (when lock fails).
     */
    public static <T> T withLock(long fileId, long timeoutMs, Callable<T> action) throws Exception {
        Objects.requireNonNull(action, "action");
        if (!tryLock(fileId, timeoutMs)) return null;
        try {
            return action.call();
        } finally {
            unlock(fileId);
        }
    }

    // -------------------- Optional helpers (diagnostics) --------------------

    /** Current number of distinct file locks tracked (not guaranteed exact due to race during cleanup). */
    public static int trackedLocks() {
        return LOCKS.size();
    }

    /** Whether a lock for this fileId exists and is currently locked (best-effort). */
    public static boolean isLocked(long fileId) {
        Entry e = LOCKS.get(fileId);
        return (e != null) && e.lock.isLocked();
    }
}