package com.softwaremill.jox.flows;

import static com.softwaremill.jox.structured.Scopes.supervised;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow.Publisher;
import java.util.concurrent.Flow.Subscriber;
import java.util.concurrent.Flow.Subscription;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.softwaremill.jox.Channel;
import com.softwaremill.jox.ChannelErrorException;
import com.softwaremill.jox.structured.JoxScopeExecutionException;
import com.softwaremill.jox.structured.ThrowingConsumer;

@Timeout(10)
class FlowFromPublisherDiscardTest {

    private final ManualPublisher<Integer> publisher = new ManualPublisher<>();
    private final List<Integer> emitted = new CopyOnWriteArrayList<>();
    private final List<Integer> discarded = new CopyOnWriteArrayList<>();
    private final CountDownLatch consumerEntered = new CountDownLatch(1);
    private final CountDownLatch releaseConsumer = new CountDownLatch(1);

    @Test
    void shouldDiscardBufferedElementsWhenPublisherFails() throws Exception {
        // given
        var boom = new RuntimeException("boom");
        var result = runForeachAsync(discarding(), this::blockOnFirst);
        var subscriber = publisher.awaitSubscriber();
        subscriber.onSubscribe(new RecordingSubscription());

        // when
        subscriber.onNext(1);
        consumerEntered.await();
        subscriber.onNext(2);
        subscriber.onNext(3);
        subscriber.onError(boom);
        releaseConsumer.countDown();

        // then
        var e = failure(result);
        assertInstanceOf(JoxScopeExecutionException.class, e);
        assertInstanceOf(ChannelErrorException.class, e.getCause());
        assertSame(boom, e.getCause().getCause());
        assertEquals(List.of(1), emitted);
        assertEquals(List.of(2, 3), discarded);
        assertExactlyOnce(3);
    }

    @Test
    void shouldFailWhenPublisherFailsWithEmptyBuffer() throws Exception {
        // given
        var boom = new RuntimeException("boom");
        var result = runForeachAsync(discarding(), this::blockOnFirst);
        var subscriber = publisher.awaitSubscriber();
        subscriber.onSubscribe(new RecordingSubscription());

        // when
        subscriber.onError(boom);

        // then
        var e = failure(result);
        assertInstanceOf(JoxScopeExecutionException.class, e);
        assertInstanceOf(ChannelErrorException.class, e.getCause());
        assertSame(boom, e.getCause().getCause());
        assertTrue(discarded.isEmpty());
        assertExactlyOnce(0);
    }

    @Test
    void shouldDiscardUndeliveredElementsWhenConsumerThrows() throws Exception {
        // given
        var boom = new RuntimeException("boom");
        var subscription = new RecordingSubscription();
        var result =
                runForeachAsync(
                        discarding(),
                        e -> {
                            blockOnFirst(e);
                            throw boom;
                        });
        var subscriber = publisher.awaitSubscriber();
        subscriber.onSubscribe(subscription);

        // when
        subscriber.onNext(1);
        consumerEntered.await();
        subscriber.onNext(2);
        subscriber.onNext(3);
        releaseConsumer.countDown();

        // then
        assertSame(boom, findInChain(failure(result), boom));
        assertTrue(subscription.cancelled);
        assertEquals(List.of(2, 3), discarded);
        assertExactlyOnce(3);
    }

    @Test
    void shouldDiscardUndeliveredElementsWhenTakeCompletes() throws Exception {
        // given
        var subscription = new RecordingSubscription();
        var result = runAsync(() -> discarding().tap(this::blockOnFirst).take(1).runToList());
        var subscriber = publisher.awaitSubscriber();
        subscriber.onSubscribe(subscription);

        // when
        subscriber.onNext(1);
        consumerEntered.await();
        subscriber.onNext(2);
        subscriber.onNext(3);
        releaseConsumer.countDown();

        // then
        assertEquals(List.of(1), result.get());
        assertTrue(subscription.cancelled);
        assertEquals(List.of(2, 3), discarded);
        assertExactlyOnce(3);
    }

    @Test
    void shouldDiscardBufferedElementsWhenConsumerIsInterrupted() throws Exception {
        var subscription = new RecordingSubscription();
        supervised(
                scope -> {
                    // given
                    var flowFork =
                            scope.forkCancellable(
                                    () -> {
                                        discarding().runForeach(this::blockOnFirst);
                                        return null;
                                    });
                    var subscriber = publisher.awaitSubscriber();
                    subscriber.onSubscribe(subscription);
                    subscriber.onNext(1);
                    consumerEntered.await();
                    subscriber.onNext(2);
                    subscriber.onNext(3);

                    // when
                    try {
                        flowFork.cancel();
                    } catch (ExecutionException _) {
                        // the flow is expected to fail
                    }
                    return null;
                });

        // then
        assertTrue(subscription.cancelled);
        assertEquals(List.of(2, 3), discarded);
        assertExactlyOnce(3);
    }

    @Test
    void shouldKeepConsumerErrorWhenCancelThrows() throws Exception {
        // given
        var boom = new RuntimeException("boom");
        var cancelFailed = new RuntimeException("cancel failed");
        var subscription =
                new RecordingSubscription() {
                    @Override
                    public void cancel() {
                        super.cancel();
                        throw cancelFailed;
                    }
                };
        var result =
                runForeachAsync(
                        discarding(),
                        e -> {
                            blockOnFirst(e);
                            throw boom;
                        });
        var subscriber = publisher.awaitSubscriber();
        subscriber.onSubscribe(subscription);

        // when
        subscriber.onNext(1);
        consumerEntered.await();
        subscriber.onNext(2);
        subscriber.onNext(3);
        releaseConsumer.countDown();

        // then
        assertSame(boom, findInChain(failure(result), boom));
        assertSame(cancelFailed, boom.getSuppressed()[0]);
        assertTrue(subscription.cancelled);
        assertEquals(List.of(2, 3), discarded);
        assertExactlyOnce(3);
    }

    @Test
    void shouldDeferInterruptsWhileDraining() throws Exception {
        // given
        Channel<Integer> channel = Channel.newBufferedChannel(3);
        channel.send(1);
        channel.send(2);
        channel.send(3);
        channel.done();
        var interruptedInCallback = new CopyOnWriteArrayList<Boolean>();
        Thread.currentThread().interrupt();

        // when
        Throwable discardError;
        boolean interruptedAfter;
        try {
            discardError =
                    Flows.drain(
                            channel,
                            e -> {
                                interruptedInCallback.add(Thread.currentThread().isInterrupted());
                                discarded.add(e);
                                if (e == 2) {
                                    Thread.currentThread().interrupt();
                                }
                            });
        } finally {
            interruptedAfter = Thread.interrupted();
        }

        // then
        assertNull(discardError);
        assertEquals(List.of(false, false, false), interruptedInCallback);
        assertTrue(interruptedAfter);
        assertEquals(List.of(1, 2, 3), discarded);
    }

    @Test
    void shouldDiscardAllBufferedElementsWhenOnDiscardThrows() throws Exception {
        // given
        var boom = new RuntimeException("boom");
        var result =
                runForeachAsync(
                        Flows.fromPublisher(publisher, this::discardAndThrow),
                        e -> {
                            blockOnFirst(e);
                            throw boom;
                        });
        var subscriber = publisher.awaitSubscriber();
        subscriber.onSubscribe(new RecordingSubscription());

        // when
        subscriber.onNext(1);
        consumerEntered.await();
        subscriber.onNext(2);
        subscriber.onNext(3);
        releaseConsumer.countDown();

        // then
        assertSame(boom, findInChain(failure(result), boom));
        assertEquals(1, boom.getSuppressed().length);
        var discardError = boom.getSuppressed()[0];
        assertEquals("discard 2", discardError.getMessage());
        assertEquals(1, discardError.getSuppressed().length);
        assertEquals("discard 3", discardError.getSuppressed()[0].getMessage());
        assertEquals(List.of(2, 3), discarded);
        assertExactlyOnce(3);
    }

    @Test
    void shouldKeepPublisherErrorWhenOnDiscardThrows() throws Exception {
        // given
        var boom = new RuntimeException("boom");
        var result =
                runForeachAsync(
                        Flows.fromPublisher(publisher, this::discardAndThrow), this::blockOnFirst);
        var subscriber = publisher.awaitSubscriber();
        subscriber.onSubscribe(new RecordingSubscription());

        // when
        subscriber.onNext(1);
        consumerEntered.await();
        subscriber.onNext(2);
        subscriber.onNext(3);
        subscriber.onError(boom);
        releaseConsumer.countDown();

        // then
        var e = failure(result);
        assertInstanceOf(JoxScopeExecutionException.class, e);
        var channelError = assertInstanceOf(ChannelErrorException.class, e.getCause());
        assertSame(boom, channelError.getCause());
        var suppressedMessages = new ArrayList<String>();
        for (Throwable s : channelError.getSuppressed()) {
            suppressedMessages.add(s.getMessage());
        }
        assertEquals(List.of("discard 2", "discard 3"), suppressedMessages);
        assertEquals(List.of(2, 3), discarded);
        assertExactlyOnce(3);
    }

    @Test
    void shouldCancelSecondSubscription() throws Exception {
        // given
        var first = new RecordingSubscription();
        var second = new RecordingSubscription();
        var result = runAsync(() -> discarding().runToList());
        var subscriber = publisher.awaitSubscriber();

        // when
        subscriber.onSubscribe(first);
        subscriber.onSubscribe(second);
        subscriber.onNext(1);
        subscriber.onComplete();

        // then
        emitted.addAll(result.get());
        assertTrue(second.cancelled);
        assertTrue(second.requests.isEmpty());
        assertFalse(first.cancelled);
        assertEquals(List.of((long) Channel.DEFAULT_BUFFER_SIZE), first.requests);
        assertEquals(List.of(1), emitted);
        assertExactlyOnce(1);
    }

    @Test
    void shouldDiscardElementWhenSendIsInterrupted() throws Exception {
        // given
        var result =
                runAsync(
                        () ->
                                ScopedValue.where(Flow.CHANNEL_BUFFER_SIZE, 1)
                                        .call(
                                                () -> {
                                                    discarding().runForeach(this::blockOnFirst);
                                                    return null;
                                                }));
        var subscriber = publisher.awaitSubscriber();
        subscriber.onSubscribe(new RecordingSubscription());
        subscriber.onNext(1);
        consumerEntered.await();
        subscriber.onNext(2);

        // when
        var sendFailure = new AtomicReference<Throwable>();
        var sender =
                new Thread(
                        () -> {
                            try {
                                subscriber.onNext(3);
                            } catch (Throwable t) {
                                sendFailure.set(t);
                            }
                        });
        sender.start();
        await().until(() -> sender.getState() == Thread.State.WAITING);
        sender.interrupt();
        sender.join();

        // then
        assertInstanceOf(InterruptedException.class, sendFailure.get().getCause());
        assertEquals(List.of(3), discarded);

        // the flow still completes with the elements that were sent
        releaseConsumer.countDown();
        subscriber.onComplete();
        result.get();
        assertEquals(List.of(1, 2), emitted);
        assertExactlyOnce(3);
    }

    @Test
    void shouldDiscardElementDeliveredAfterCancellation() throws Exception {
        // given
        var subscription = new RecordingSubscription();
        var result = runAsync(() -> discarding().take(1).runToList());
        var subscriber = publisher.awaitSubscriber();
        subscriber.onSubscribe(subscription);
        subscriber.onNext(1);
        emitted.addAll(result.get());

        // when
        subscriber.onNext(2);

        // then
        assertTrue(subscription.cancelled);
        assertEquals(List.of(1), emitted);
        assertEquals(List.of(2), discarded);
        assertExactlyOnce(2);
    }

    @Test
    void shouldSuppressOnDiscardErrorWhenSendIsInterrupted() throws Exception {
        // given
        var result =
                runAsync(
                        () ->
                                ScopedValue.where(Flow.CHANNEL_BUFFER_SIZE, 1)
                                        .call(
                                                () -> {
                                                    Flows.fromPublisher(
                                                                    publisher,
                                                                    this::discardAndThrow)
                                                            .runForeach(this::blockOnFirst);
                                                    return null;
                                                }));
        var subscriber = publisher.awaitSubscriber();
        subscriber.onSubscribe(new RecordingSubscription());
        subscriber.onNext(1);
        consumerEntered.await();
        subscriber.onNext(2);

        // when
        var sendFailure = new AtomicReference<Throwable>();
        var sender =
                new Thread(
                        () -> {
                            try {
                                subscriber.onNext(3);
                            } catch (Throwable t) {
                                sendFailure.set(t);
                            }
                        });
        sender.start();
        await().until(() -> sender.getState() == Thread.State.WAITING);
        sender.interrupt();
        sender.join();

        // then
        assertInstanceOf(InterruptedException.class, sendFailure.get().getCause());
        assertEquals("discard 3", sendFailure.get().getSuppressed()[0].getMessage());
        assertEquals(List.of(3), discarded);

        releaseConsumer.countDown();
        subscriber.onComplete();
        result.get();
        assertExactlyOnce(3);
    }

    @Test
    void shouldPropagateOnDiscardErrorForElementDeliveredAfterCancellation() throws Exception {
        // given
        var result =
                runAsync(
                        () ->
                                Flows.fromPublisher(publisher, this::discardAndThrow)
                                        .take(1)
                                        .runToList());
        var subscriber = publisher.awaitSubscriber();
        subscriber.onSubscribe(new RecordingSubscription());
        subscriber.onNext(1);
        emitted.addAll(result.get());

        // when
        Throwable sendFailure = null;
        try {
            subscriber.onNext(2);
        } catch (Throwable t) {
            sendFailure = t;
        }

        // then
        assertEquals("discard 2", sendFailure.getMessage());
        assertEquals(List.of(2), discarded);
        assertExactlyOnce(2);
    }

    @Test
    void shouldCancelSubscriptionArrivingAfterCancellation() throws Exception {
        // given
        var subscription = new RecordingSubscription();
        var subscriber = new AtomicReference<Subscriber<? super Integer>>();
        supervised(
                scope -> {
                    var flowFork =
                            scope.forkCancellable(
                                    () -> {
                                        discarding().runToList();
                                        return null;
                                    });
                    subscriber.set(publisher.awaitSubscriber());
                    try {
                        flowFork.cancel();
                    } catch (ExecutionException _) {
                        // the flow is expected to fail
                    }
                    return null;
                });

        // when
        subscriber.get().onSubscribe(subscription);

        // then
        assertTrue(subscription.cancelled);
        assertTrue(subscription.requests.isEmpty());
        assertExactlyOnce(0);
    }

    private Flow<Integer> discarding() {
        return Flows.fromPublisher(publisher, discarded::add);
    }

    private void discardAndThrow(Integer e) {
        discarded.add(e);
        throw new RuntimeException("discard " + e);
    }

    /** Records the element; on the first element, blocks until released. */
    private void blockOnFirst(Integer e) throws InterruptedException {
        emitted.add(e);
        if (e == 1) {
            consumerEntered.countDown();
            releaseConsumer.await();
        }
    }

    /** Checks that elements {@code 1..sent} were each either emitted or discarded, exactly once. */
    private void assertExactlyOnce(int sent) {
        var all = new ArrayList<Integer>(emitted);
        all.addAll(discarded);
        all.sort(Integer::compareTo);
        var expected = new ArrayList<Integer>();
        for (int i = 1; i <= sent; i++) {
            expected.add(i);
        }
        assertEquals(expected, all);
    }

    private static <T> CompletableFuture<Void> runForeachAsync(
            Flow<T> flow, ThrowingConsumer<T> consumer) {
        return runAsync(
                () -> {
                    flow.runForeach(consumer);
                    return null;
                });
    }

    private static <R> CompletableFuture<R> runAsync(Callable<R> c) {
        var result = new CompletableFuture<R>();
        Thread.ofVirtual()
                .start(
                        () -> {
                            try {
                                result.complete(c.call());
                            } catch (Throwable t) {
                                result.completeExceptionally(t);
                            }
                        });
        return result;
    }

    private static Throwable failure(CompletableFuture<?> result) throws InterruptedException {
        try {
            result.get();
            return fail("expected the flow to fail");
        } catch (ExecutionException e) {
            return e.getCause();
        }
    }

    private static Throwable findInChain(Throwable e, Throwable target) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t == target) {
                return t;
            }
        }
        return fail("not found in the cause chain: " + target, e);
    }

    /** Driven from the test thread; ignores demand; supports a single subscriber. */
    private static class ManualPublisher<T> implements Publisher<T> {
        private final CompletableFuture<Subscriber<? super T>> subscriber =
                new CompletableFuture<>();

        @Override
        public void subscribe(Subscriber<? super T> s) {
            subscriber.complete(s);
        }

        Subscriber<? super T> awaitSubscriber() throws Exception {
            return subscriber.get(5, TimeUnit.SECONDS);
        }
    }

    private static class RecordingSubscription implements Subscription {
        final List<Long> requests = new CopyOnWriteArrayList<>();
        volatile boolean cancelled = false;

        @Override
        public void request(long n) {
            requests.add(n);
        }

        @Override
        public void cancel() {
            cancelled = true;
        }
    }
}
