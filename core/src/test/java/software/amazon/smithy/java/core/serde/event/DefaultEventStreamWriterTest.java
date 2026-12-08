/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.core.serde.event;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class DefaultEventStreamWriterTest {

    @Test
    void closeWithErrorReleasesWriterWaitingForActivation() throws Exception {
        EventStream<TestMessage.TestEvent> stream = EventStream.newWriter();
        var failure = new AtomicReference<Throwable>();
        var producer = Thread.ofVirtual().start(() -> {
            try {
                stream.asWriter().write(new TestMessage.TestEvent("event"));
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        awaitBlocked(producer);

        stream.closeWithError(new IllegalStateException("stream was dropped"));

        // Without the release, the producer waits the full 10 second activation timeout.
        assertTrue(producer.join(Duration.ofSeconds(2)), "producer should be released promptly");
        assertInstanceOf(IllegalStateException.class, failure.get());
    }

    @Test
    void closeReleasesWriterWaitingForActivation() throws Exception {
        EventStream<TestMessage.TestEvent> stream = EventStream.newWriter();
        var failure = new AtomicReference<Throwable>();
        var producer = Thread.ofVirtual().start(() -> {
            try {
                stream.asWriter().write(new TestMessage.TestEvent("event"));
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        awaitBlocked(producer);

        stream.close();

        assertTrue(producer.join(Duration.ofSeconds(2)), "producer should be released promptly");
        assertInstanceOf(IllegalStateException.class, failure.get());
    }

    @Test
    void closeBeforeActivationDoesNotThrow() {
        EventStream<TestMessage.TestEvent> stream = EventStream.newWriter();

        assertDoesNotThrow(stream::close);
    }

    private static void awaitBlocked(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        while (thread.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
    }
}
