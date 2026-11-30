/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server.loadgen;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.smithy.java.benchmarks.server.WireFixture;
import software.amazon.smithy.java.benchmarks.server.loadgen.RateGenerator.Result;
import software.amazon.smithy.java.benchmarks.server.loadgen.RateGenerator.StopRule;

/**
 * Both load models against the real server in every wire mode: HTTP/1.1 and HTTP/2, with and without TLS.
 */
@Timeout(120)
class WireModesTest {

    /** A response of a few bytes, and one that spans several TLS records and HTTP/2 DATA frames. */
    private static final String SMALL = "rpcv2Cbor_PutItemRequest_ShallowMap_S";
    private static final String LARGE = "rpcv2Cbor_GetItemOutput_L";

    private static long millis(long n) {
        return TimeUnit.MILLISECONDS.toNanos(n);
    }

    @ParameterizedTest
    @EnumSource(Wire.class)
    void theClosedLoopCompletesEveryRequest(Wire wire) throws Exception {
        for (String caseId : new String[] {SMALL, LARGE}) {
            try (var server = WireFixture.start(wire, caseId); var generator = new LoadGenerator()) {
                generator.wire(wire);
                generator.prepare(server.address(),
                        4,
                        server.request(),
                        server.status(),
                        server.headRequest(),
                        server.bodyBytes());
                var result = generator.run(400);
                assertThat(result.completed()).as(caseId).isEqualTo(400);
                assertThat(result.latency().count()).isEqualTo(400);
                // The same connections serve a second run: nothing was left half read.
                assertThat(generator.run(100).completed()).isEqualTo(100);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Wire.class)
    void theOpenLoopCompletesEveryArrival(Wire wire) throws Exception {
        for (String caseId : new String[] {SMALL, LARGE}) {
            try (var server = WireFixture.start(wire, caseId); var generator = new RateGenerator()) {
                generator.wire(wire);
                generator.prepare(server.address(),
                        8,
                        2,
                        server.request(),
                        server.status(),
                        server.headRequest(),
                        server.bodyBytes());
                generator.begin(1_000);
                Result result = generator.window(millis(500), LoadGenerator.WindowListener.NONE, StopRule.NEVER);
                generator.end();
                assertThat(result.planned).as(caseId).isBetween(499L, 501L);
                assertThat(result.completed).as(caseId).isEqualTo(result.planned);
                assertThat(result.failed + result.timedOut + result.unsent() + result.outstandingAtEnd).isZero();
                assertThat(result.conserved()).isTrue();
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Wire.class)
    void aReplacedConnectionIsSetUpAgainWithoutBlocking(Wire wire) throws Exception {
        try (var server = WireFixture.start(wire, SMALL); var generator = new RateGenerator()) {
            generator.wire(wire);
            generator.prepare(server.address(),
                    8,
                    1,
                    server.request(),
                    server.status(),
                    server.headRequest(),
                    server.bodyBytes());
            // A timeout no request can meet: whatever is in flight at a sweep times out and its connection is
            // replaced, which for TLS and HTTP/2 means a handshake and a preface inside the generator's loop.
            generator.timeoutNanos(1);
            generator.sweepNanos(millis(1));
            generator.begin(2_000);
            Result churn = generator.window(millis(500), LoadGenerator.WindowListener.NONE, StopRule.NEVER);
            generator.end();
            assertThat(churn.conserved()).isTrue();
            assertThat(churn.timedOut).as("requests that were in flight at a sweep").isPositive();
            assertThat(churn.replacedConnections).isPositive();

            // With an ordinary timeout again, the replacements carry every arrival.
            generator.timeoutNanos(RateGenerator.DEFAULT_TIMEOUT_NANOS);
            generator.begin(1_000);
            Result after = generator.window(millis(500), LoadGenerator.WindowListener.NONE, StopRule.NEVER);
            generator.end();
            assertThat(after.completed).isEqualTo(after.planned);
            assertThat(after.failed + after.timedOut + after.unsent() + after.outstandingAtEnd).isZero();
        }
    }
}
