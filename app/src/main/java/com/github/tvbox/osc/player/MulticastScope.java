package com.github.tvbox.osc.player;

import java.io.Closeable;
import java.io.InterruptedIOException;
import java.util.HashSet;
import java.util.Set;

/** 每次播放或每轮测速独占。取消后不允许迟到的加载任务继续持有组播资源。 */
public final class MulticastScope implements Closeable {
    public interface Resource extends Closeable {
        @Override void close();
    }

    private final Set<Resource> active = new HashSet<>();
    private volatile boolean closed;

    public boolean isClosed() { return closed; }

    public void register(Resource resource) throws InterruptedIOException {
        synchronized (this) {
            if (!closed) {
                active.add(resource);
                return;
            }
        }
        resource.close();
        throw new InterruptedIOException("组播任务已结束");
    }

    public synchronized void unregister(Resource resource) {
        active.remove(resource);
    }

    @Override public void close() {
        Resource[] pending;
        synchronized (this) {
            if (closed) return;
            closed = true;
            pending = active.toArray(new Resource[0]);
            active.clear();
        }
        // 不在集合锁内关闭套接字，接收线程也可能正在执行 close。
        for (Resource resource : pending) resource.close();
    }
}
