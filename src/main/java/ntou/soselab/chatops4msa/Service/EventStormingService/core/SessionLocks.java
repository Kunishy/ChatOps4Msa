package ntou.soselab.chatops4msa.Service.EventStormingService.core;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;

/**
 * One lock per session: the actions of one session run one at a time, in the order they were asked for, and a
 * session waiting for the AI (up to half a minute) does not hold up the others. Clearing everything waits for
 * all of them. An action may start another one of the same session; never one of another session.
 */
public final class SessionLocks {

    private final Map<String, ReentrantLock> locks = new ConcurrentHashMap<>();
    /** Shared by every session's actions; taken alone by {@link #alone}. */
    private final ReadWriteLock all = new ReentrantReadWriteLock();

    /** Runs work once nothing else of this session is running. */
    public <T> T with(String sessionId, Supplier<T> work) {
        all.readLock().lock();
        try {
            ReentrantLock lock = lock(sessionId);
            lock.lock();
            try {
                return work.get();
            } finally {
                lock.unlock();
            }
        } finally {
            all.readLock().unlock();
        }
    }

    public void run(String sessionId, Runnable work) {
        with(sessionId, () -> {
            work.run();
            return null;
        });
    }

    /** Runs work at once, or not at all when the session is busy: false. */
    public boolean ifFree(String sessionId, Runnable work) {
        if (!all.readLock().tryLock()) return false;
        try {
            ReentrantLock lock = lock(sessionId);
            if (!lock.tryLock()) return false;
            try {
                work.run();
                return true;
            } finally {
                lock.unlock();
            }
        } finally {
            all.readLock().unlock();
        }
    }

    /** Runs work while no session is doing anything. */
    public <T> T alone(Supplier<T> work) {
        all.writeLock().lock();
        try {
            return work.get();
        } finally {
            all.writeLock().unlock();
        }
    }

    private ReentrantLock lock(String sessionId) {
        return locks.computeIfAbsent(sessionId, id -> new ReentrantLock(true));
    }
}
