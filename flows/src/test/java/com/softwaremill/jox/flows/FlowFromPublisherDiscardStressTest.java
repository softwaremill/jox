package com.softwaremill.jox.flows;

import static com.softwaremill.jox.structured.Scopes.supervised;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow.Publisher;
import java.util.concurrent.Flow.Subscriber;
import java.util.concurrent.Flow.Subscription;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Timeout;

/** Checks that elements are emitted or discarded exactly once, when the publisher races cleanup. */
@Timeout(30)
class FlowFromPublisherDiscardStressTest {

    private static final int ELEMENTS = 1000;

    private final ThreadedPublisher publisher = new ThreadedPublisher();
    private final List<Integer> emitted = new CopyOnWriteArrayList<>();
    private final List<Integer> discarded = new CopyOnWriteArrayList<>();

    @RepeatedTest(100)
    void shouldDiscardExactlyOnceWithTake() throws Exception {
        // when
        flow().take(50).runDrain();

        // then
        assertExactlyOnce();
    }

    @RepeatedTest(100)
    void shouldDiscardExactlyOnceWhenDownstreamFails() throws Exception {
        // when
        assertThrows(
                RuntimeException.class,
                () ->
                        flow().runForeach(
                                        e -> {
                                            if (e == 50) {
                                                throw new RuntimeException("boom");
                                            }
                                        }));

        // then
        assertExactlyOnce();
    }

    @RepeatedTest(100)
    void shouldDiscardExactlyOnceWhenInterrupted() throws Exception {
        // when
        supervised(
                scope -> {
                    var flowFork =
                            scope.forkCancellable(
                                    () -> {
                                        flow().runDrain();
                                        return null;
                                    });
                    await().until(() -> emitted.size() >= 50);
                    try {
                        flowFork.cancel();
                    } catch (ExecutionException _) {
                        // the flow is expected to fail
                    }
                    return null;
                });

        // then
        assertExactlyOnce();
    }

    private Flow<Integer> flow() {
        return Flows.fromPublisher(publisher, discarded::add).tap(emitted::add);
    }

    private void assertExactlyOnce() throws Exception {
        var sent = new ArrayList<>(publisher.join());
        var all = new ArrayList<>(emitted);
        all.addAll(discarded);
        sent.sort(Integer::compareTo);
        all.sort(Integer::compareTo);
        assertEquals(sent, all);
    }

    /**
     * Emits {@code 1..ELEMENTS} on its own thread, respecting demand. After a cancel, sends 3 more
     * elements. Supports a single subscriber.
     */
    private static class ThreadedPublisher implements Publisher<Integer> {
        private final List<Integer> sent = new CopyOnWriteArrayList<>();
        private final CompletableFuture<Void> done = new CompletableFuture<>();

        @Override
        public void subscribe(Subscriber<? super Integer> subscriber) {
            var demand = new Semaphore(0);
            var subscription =
                    new Subscription() {
                        volatile boolean cancelled = false;

                        @Override
                        public void request(long n) {
                            demand.release((int) n);
                        }

                        @Override
                        public void cancel() {
                            cancelled = true;
                        }
                    };
            Thread.ofPlatform()
                    .start(
                            () -> {
                                try {
                                    subscriber.onSubscribe(subscription);
                                    int next = 1;
                                    while (next <= ELEMENTS && !subscription.cancelled) {
                                        if (demand.tryAcquire(1, TimeUnit.MILLISECONDS)) {
                                            sent.add(next);
                                            subscriber.onNext(next++);
                                        }
                                    }
                                    if (subscription.cancelled) {
                                        for (int i = 0; i < 3; i++) {
                                            sent.add(next);
                                            subscriber.onNext(next++);
                                        }
                                    } else {
                                        subscriber.onComplete();
                                    }
                                    done.complete(null);
                                } catch (Throwable t) {
                                    done.completeExceptionally(t);
                                }
                            });
        }

        /** Waits until the publisher finishes; returns all elements passed to {@code onNext}. */
        List<Integer> join() throws Exception {
            done.get(10, TimeUnit.SECONDS);
            return sent;
        }
    }
}
