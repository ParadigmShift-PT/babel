package pt.unl.fct.di.novasys.babel.core;

import org.junit.jupiter.api.Test;
import pt.unl.fct.di.novasys.babel.generic.ProtoTimer;
import pt.unl.fct.di.novasys.babel.internal.InternalEvent;
import pt.unl.fct.di.novasys.babel.internal.TimerEvent;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Exercises Babel's timer registry from several threads at once.
 *
 * <p>Babel is a singleton, so the registry behind {@code setupTimer} / {@code setupPeriodicTimer}
 * / {@code cancelTimer} is shared by every protocol in the process, and each protocol arms and
 * cancels from its own event thread. Two protocols reacting to the same notification therefore
 * write that one map concurrently — which is exactly what these tests do, without needing a
 * notification or a running protocol.
 *
 * <p>The tests reach the registry and the timer thread reflectively rather than through new
 * accessors: the three timer methods are a published contract that consumers across the
 * ecosystem depend on, and nothing should be added to it for a test's convenience.
 */
class BabelTimerRegistryTest {

    /** Threads arming and cancelling at the same time. */
    private static final int THREADS = 8;

    /** Timers each thread arms before any of them starts cancelling. */
    private static final int PER_THREAD = 500;

    /**
     * Bursts to run. One burst can get away with an unsafe map; the point of repeating is that a
     * table corruption only shows up on some of the resizes.
     */
    private static final int BURSTS = 10;

    /** Far enough out that nothing armed here can fire while the test is running. */
    private static final long NEVER_MS = 3_600_000L;

    private static final short PROBE_TIMER_ID = 9999;

    /** A timer payload with no behaviour; only its identity matters here. */
    private static final class ProbeTimer extends ProtoTimer {
        ProbeTimer() {
            super(PROBE_TIMER_ID);
        }

        @Override
        public ProtoTimer clone() {
            return this;
        }
    }

    /**
     * A protocol that only counts what Babel delivers to it. Its event thread is never started,
     * so counting in {@code deliverInternalEvent} is what a running protocol's queue would
     * otherwise hide. Protocol id 9999 is the workspace's test-harness slot.
     */
    private static final class ProbeProtocol extends GenericProtocol {
        final AtomicInteger delivered = new AtomicInteger();

        ProbeProtocol() {
            super("timer-registry-probe", (short) 9999);
        }

        @Override
        public void init(Properties props) {
            // nothing to initialise: this protocol is never registered or started
        }

        @Override
        void deliverInternalEvent(InternalEvent event) {
            delivered.incrementAndGet();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<Long, TimerEvent> registry(Babel babel) throws Exception {
        Field f = Babel.class.getDeclaredField("allTimers");
        f.setAccessible(true);
        return (Map<Long, TimerEvent>) f.get(babel);
    }

    /**
     * Starts Babel's timer thread without starting Babel, so a test can watch timers fire without
     * dragging in discovery, configuration and protocol threads. Idempotent: the singleton is
     * shared by every test in this JVM.
     */
    private static synchronized void startTimerThread(Babel babel) throws Exception {
        Field threadField = Babel.class.getDeclaredField("timersThread");
        threadField.setAccessible(true);
        Thread timers = (Thread) threadField.get(babel);
        if (timers.getState() != Thread.State.NEW) {
            return;
        }
        Field startTime = Babel.class.getDeclaredField("startTime");
        startTime.setAccessible(true);
        startTime.setLong(babel, System.currentTimeMillis());
        Field started = Babel.class.getDeclaredField("started");
        started.setAccessible(true);
        started.setBoolean(babel, true);
        timers.setDaemon(true);
        timers.start();
    }

    private static void awaitAtLeast(AtomicInteger counter, int target, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (counter.get() < target) {
            if (System.currentTimeMillis() > deadline) {
                fail("timer did not fire " + target + " time(s) within " + timeoutMs
                        + " ms; saw " + counter.get());
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("interrupted while waiting for a timer to fire");
            }
        }
    }

    /**
     * Arms from every thread at once, then cancels every id that was armed.
     *
     * <p>A timer that was armed and never fired must still be cancellable: a {@code null} here is
     * a registration the map dropped, which in a real system is a timer nobody can ever stop.
     * Arming in a burst before any cancelling is what drives the map through its resizes, which
     * is where an unsynchronised write loses an entry or corrupts the table.
     */
    @Test
    void concurrentArmingAndCancellingLosesNoTimer() throws Exception {
        Babel babel = Babel.getInstance();
        ProbeProtocol proto = new ProbeProtocol();
        Map<Long, TimerEvent> registry = registry(babel);
        ConcurrentLinkedQueue<Throwable> escaped = new ConcurrentLinkedQueue<>();

        for (int burst = 0; burst < BURSTS; burst++) {
            int before = registry.size();
            CountDownLatch armed = new CountDownLatch(THREADS);
            CountDownLatch cancelled = new CountDownLatch(THREADS);
            List<Thread> threads = new ArrayList<>(THREADS);
            ConcurrentLinkedQueue<Long> lost = new ConcurrentLinkedQueue<>();

            for (int i = 0; i < THREADS; i++) {
                Thread t = new Thread(() -> {
                    long[] ids = new long[PER_THREAD];
                    try {
                        for (int n = 0; n < PER_THREAD; n++) {
                            ids[n] = babel.setupTimer(new ProbeTimer(), proto, NEVER_MS);
                        }
                    } catch (Throwable e) {
                        escaped.add(e);
                    } finally {
                        armed.countDown();
                    }
                    try {
                        armed.await(30, TimeUnit.SECONDS);
                        for (long id : ids) {
                            if (id != 0 && babel.cancelTimer(id) == null) {
                                lost.add(id);
                            }
                        }
                    } catch (Throwable e) {
                        escaped.add(e);
                    } finally {
                        cancelled.countDown();
                    }
                }, "timer-registry-probe-" + i);
                // Daemon, so an unsafe map that spins forever in put() fails the build on the
                // latch timeout below instead of hanging it.
                t.setDaemon(true);
                threads.add(t);
                t.start();
            }

            assertTrue(cancelled.await(60, TimeUnit.SECONDS),
                    "arming and cancelling did not finish: a thread is stuck inside the timer registry");
            for (Thread t : threads) {
                t.join(5_000);
            }

            assertTrue(escaped.isEmpty(),
                    "exception escaped the timer registry: " + (escaped.isEmpty() ? "" : escaped.peek()));
            assertTrue(lost.isEmpty(), "burst " + burst + ": " + lost.size() + " of "
                    + (THREADS * PER_THREAD) + " armed timers could no longer be cancelled");
            assertEquals(before, registry.size(),
                    "burst " + burst + ": the registry did not return to its size after every timer was cancelled");
        }
    }

    /**
     * A one-shot that has fired is no longer monitored, so it must leave no entry behind.
     * Entries used to be removed in {@code cancelTimer} and nowhere else, so a process that armed
     * one-shots and did not cancel them grew this map for its whole life.
     */
    @Test
    void aFiredOneShotLeavesNoEntryBehind() throws Exception {
        Babel babel = Babel.getInstance();
        startTimerThread(babel);
        ProbeProtocol proto = new ProbeProtocol();

        long id = babel.setupTimer(new ProbeTimer(), proto, 40);
        awaitAtLeast(proto.delivered, 1, 5_000);

        assertFalse(registry(babel).containsKey(id),
                "a one-shot that has fired is still registered, so the registry only ever grows");
        assertNull(babel.cancelTimer(id),
                "cancelling a one-shot that already fired should report that it is not monitored");
    }

    /**
     * Cancelling a periodic timer has to stop it even when the cancel lands while the timer thread
     * is between delivering an occurrence and re-queueing the next one.
     */
    @Test
    void cancellingAPeriodicTimerStopsIt() throws Exception {
        Babel babel = Babel.getInstance();
        startTimerThread(babel);
        ProbeProtocol proto = new ProbeProtocol();

        long id = babel.setupPeriodicTimer(new ProbeTimer(), proto, 20, 20);
        awaitAtLeast(proto.delivered, 3, 5_000);

        assertNotNull(babel.cancelTimer(id), "a live periodic timer should be cancellable");
        int atCancel = proto.delivered.get();
        Thread.sleep(400);

        assertTrue(proto.delivered.get() <= atCancel + 1,
                "a cancelled periodic timer kept firing: " + (proto.delivered.get() - atCancel)
                        + " occurrences after the cancel");
        assertFalse(registry(babel).containsKey(id), "a cancelled timer is still registered");
    }
}
