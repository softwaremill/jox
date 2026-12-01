package com.softwaremill.jox.flows;

import static com.softwaremill.jox.structured.Scopes.supervised;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow.Publisher;
import java.util.concurrent.Flow.Subscriber;
import java.util.concurrent.Flow.Subscription;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.RepetitionInfo;
import org.junit.jupiter.api.Timeout;

import com.softwaremill.jox.Channel;

/** Checks that elements are emitted or discarded exactly once, when the publisher races cleanup. */
@Timeout(30)
class FlowFromPublisherDiscardStressTest {

    private static final int ELEMENTS = 1000;

    private final ThreadedPublisher publisher = new ThreadedPublisher();
    private final List<Integer> emitted = new CopyOnWriteArrayList<>();
    private final List<Integer> discarded = new CopyOnWriteArrayList<>();

    @RepeatedTest(200)
    void shouldDiscardExactlyOnceWithTake(RepetitionInfo repetition) throws Exception {
        // given
        int k = random(repetition, 1, ELEMENTS);

        // when
        flow().take(k).runForeach(emitted::add);

        // then
        assertEquals(k, emitted.size());
        if (k < ELEMENTS) {
            assertTrue(publisher.cancelled());
        }
        assertExactlyOnce(repetition, "take " + k);
    }

    @RepeatedTest(200)
    void shouldDiscardExactlyOnceWhenDownstreamFails(RepetitionInfo repetition) throws Exception {
        // given
        int failAt = random(repetition, 1, ELEMENTS);

        // when
        assertThrows(
                RuntimeException.class,
                () ->
                        flow().runForeach(
                                        e -> {
                                            // the failing element was emitted as well
                                            emitted.add(e);
                                            if (e == failAt) {
                                                throw new RuntimeException("boom");
                                            }
                                        }));

        // then
        assertExactlyOnce(repetition, "fail at " + failAt);
    }

    @RepeatedTest(200)
    void shouldDiscardExactlyOnceWhenInterrupted(RepetitionInfo repetition) throws Exception {
        // given
        // leaves enough elements so that the publisher can't complete before the cancel
        int blockAt = random(repetition, 1, ELEMENTS - 2 * Channel.DEFAULT_BUFFER_SIZE);
        var blocked = new CountDownLatch(1);

        // when
        supervised(
                scope -> {
                    var flowFork =
                            scope.forkCancellable(
                                    () -> {
                                        flow().runForeach(
                                                        e -> {
                                                            emitted.add(e);
                                                            if (e == blockAt) {
                                                                blocked.countDown();
                                                                new CountDownLatch(1).await();
                                                            }
                                                        });
                                        return null;
                                    });
                    blocked.await();
                    try {
                        flowFork.cancel();
                    } catch (ExecutionException _) {
                        // the flow is expected to fail
                    }
                    return null;
                });

        // then
        assertTrue(publisher.cancelled());
        assertExactlyOnce(repetition, "cancel at " + blockAt);
    }

    private Flow<Integer> flow() {
        return Flows.fromPublisher(publisher, discarded::add);
    }

    /** Seeded with the repetition number, so that failures can be reproduced. */
    private static int random(RepetitionInfo repetition, int from, int to) {
        return new Random(repetition.getCurrentRepetition()).nextInt(from, to + 1);
    }

    private void assertExactlyOnce(RepetitionInfo repetition, String scenario) throws Exception {
        var sent = new ArrayList<>(publisher.join());
        var all = new ArrayList<>(emitted);
        all.addAll(discarded);
        sent.sort(Integer::compareTo);
        all.sort(Integer::compareTo);
        // sent elements are distinct, so this also rules out duplicates and overlaps
        assertEquals(
                sent,
                all,
                "repetition "
                        + repetition.getCurrentRepetition()
                        + ", "
                        + scenario
                        + ", emitted: "
                        + emitted
                        + ", discarded: "
                        + discarded);
    }

    /**
     * Emits {@code 1..ELEMENTS} on its own thread, respecting demand. After a cancel, sends 3 more
     * elements. Supports a single subscriber.
     */
    private static class ThreadedPublisher implements Publisher<Integer> {
        private final List<Integer> sent = new CopyOnWriteArrayList<>();
        private final CompletableFuture<Void> done = new CompletableFuture<>();
        private volatile boolean cancelled = false;

        @Override
        public void subscribe(Subscriber<? super Integer> subscriber) {
            var demand = new Semaphore(0);
            var subscription =
                    new Subscription() {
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
                                    while (next <= ELEMENTS && !cancelled) {
                                        if (demand.tryAcquire(1, TimeUnit.MILLISECONDS)) {
                                            sent.add(next);
                                            subscriber.onNext(next++);
                                        }
                                    }
                                    if (cancelled) {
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

        boolean cancelled() {
            return cancelled;
        }

        /** Waits until the publisher finishes; returns all elements passed to {@code onNext}. */
        List<Integer> join() throws Exception {
            done.get(10, TimeUnit.SECONDS);
            return sent;
        }
    }
}
