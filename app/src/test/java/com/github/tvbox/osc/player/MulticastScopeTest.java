package com.github.tvbox.osc.player;

import org.junit.Test;
import java.io.InterruptedIOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

public class MulticastScopeTest {
    @Test public void switchingDoesNotCloseNewRouteOrSpeedTest() throws Exception {
        MulticastScope old = new MulticastScope();
        MulticastScope current = new MulticastScope();
        MulticastScope test = new MulticastScope();
        AtomicInteger releases = new AtomicInteger();
        old.register(releases::incrementAndGet);
        current.register(releases::incrementAndGet);
        test.register(releases::incrementAndGet);
        old.close();
        old.close();
        assertEquals(1, releases.get());
        assertFalse(current.isClosed());
        assertFalse(test.isClosed());
        test.close();
        assertEquals(2, releases.get());
        current.close();
        assertEquals(3, releases.get());
    }

    @Test public void alreadyReleasedResourceIsNotClosedTwice() throws Exception {
        MulticastScope scope = new MulticastScope();
        AtomicInteger releases = new AtomicInteger();
        MulticastScope.Resource resource = releases::incrementAndGet;
        scope.register(resource);
        resource.close();
        scope.unregister(resource);
        scope.close();
        assertEquals(1, releases.get());
    }

    @Test public void registrationAfterStopImmediatelyReleasesResource() throws Exception {
        MulticastScope scope = new MulticastScope();
        AtomicInteger releases = new AtomicInteger();
        scope.close();
        assertThrows(InterruptedIOException.class, () -> scope.register(releases::incrementAndGet));
        assertEquals(1, releases.get());
    }

    @Test public void stopRacingWithOpenCannotLoseResource() throws Exception {
        for (int i = 0; i < 100; i++) {
            MulticastScope scope = new MulticastScope();
            CountDownLatch start = new CountDownLatch(1);
            AtomicInteger releases = new AtomicInteger();
            FutureTask<Void> open = new FutureTask<>(() -> {
                start.await();
                try {
                    scope.register(releases::incrementAndGet);
                } catch (InterruptedIOException expected) {
                    assertTrue(scope.isClosed());
                }
                return null;
            });
            new Thread(open).start();
            start.countDown();
            scope.close();
            open.get(3, TimeUnit.SECONDS);
            assertEquals(1, releases.get());
        }
    }
}
