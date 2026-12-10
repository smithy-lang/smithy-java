/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.client.waiters;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.client.core.RequestOverrideConfig;
import software.amazon.smithy.java.client.waiters.matching.Matcher;
import software.amazon.smithy.java.client.waiters.models.GetFoosInput;
import software.amazon.smithy.java.client.waiters.models.GetFoosOutput;
import software.amazon.smithy.java.core.error.ModeledException;
import software.amazon.smithy.java.core.schema.Schema;
import software.amazon.smithy.java.core.serde.ShapeSerializer;
import software.amazon.smithy.model.shapes.ShapeId;

public class WaiterResultTest {
    private static final String ID = "test-id";

    @Test
    public void waitForReturnsOutputAndAttempts() {
        var done = new GetFoosOutput("DONE");
        var client = new MockClient(ID, List.of(new GetFoosOutput("BUILDING"), new GetFoosOutput("BUILDING"), done));
        var waiter = Waiter.builder(client::getFoosSync)
                .success(Matcher.output(o -> o.status().equals("DONE")))
                .backoffStrategy((attempt, remaining) -> 0)
                .build();

        var result = waiter.waitFor(new GetFoosInput(ID), Duration.ofSeconds(5));

        assertThat(result.output(), sameInstance(done));
        assertThat(result.expectOutput(), sameInstance(done));
        assertThat(result.attempts(), is(3));
        assertThat(result.elapsed().isNegative(), is(false));
    }

    @Test
    public void builtWaitersHaveTheBuilderName() {
        var client = new MockClient(ID, List.of());
        Waiter.Waitable<GetFoosInput, GetFoosOutput> poll = client::getFoosSync;
        var unnamed = Waiter.builder(poll).success(Matcher.output(o -> true)).build();
        var named = Waiter.builder(poll).name("FooDone").success(Matcher.output(o -> true)).build();

        assertThat(unnamed.name(), nullValue());
        assertThat(named.name(), equalTo("FooDone"));
    }

    @Test
    public void successfulErrorMatchHasNoOutput() {
        var client = new MockClient(ID, List.of(new GetFoosOutput("DELETING"), new NotFoundException()));
        var waiter = Waiter.builder(client::getFoosSync)
                .success(Matcher.errorType("NotFound"))
                .backoffStrategy((attempt, remaining) -> 0)
                .build();

        var result = waiter.waitFor(new GetFoosInput(ID), Duration.ofSeconds(5));

        assertThat(result.output(), nullValue());
        assertThat(result.attempts(), is(2));
        var e = assertThrows(IllegalStateException.class, result::expectOutput);
        assertThat(e.getMessage(), equalTo("Waiter ended on matched error NotFound and has no output"));
    }

    @Test
    public void expectOutputNamesModeledWaiters() {
        var client = new MockClient(ID, List.of(new NotFoundException()));
        var waiter = Waiter.fromResource(client::getFoosSync, WaiterResultTest.class, "SprocketDeleted");

        var result = waiter.waitFor(new GetFoosInput(ID), Duration.ofSeconds(5));

        assertThat(result.attempts(), is(1));
        var e = assertThrows(IllegalStateException.class, result::expectOutput);
        assertThat(e.getMessage(),
                equalTo("Waiter SprocketDeleted ended on matched error NotFound and has no output"));
    }

    @Test
    public void waitOptionsOverrideWaiterSettings() {
        List<RequestOverrideConfig> seenOverrides = new ArrayList<>();
        List<Integer> waiterBackoffCalls = new ArrayList<>();
        List<Integer> optionBackoffCalls = new ArrayList<>();
        var optionOverride = RequestOverrideConfig.builder().build();
        var waiter = recordingWaiter(seenOverrides);
        waiter.backoffStrategy((attempt, remaining) -> {
            waiterBackoffCalls.add(attempt);
            return 0;
        });
        waiter.overrideConfig(RequestOverrideConfig.builder().build());

        var result = waiter.waitFor(new GetFoosInput(ID),
                WaitOptions.builder()
                        .maxWaitTime(Duration.ofSeconds(5))
                        .backoffStrategy((attempt, remaining) -> {
                            optionBackoffCalls.add(attempt);
                            return 0;
                        })
                        .overrideConfig(optionOverride)
                        .build());

        assertThat(result.attempts(), is(2));
        assertThat(optionBackoffCalls, contains(1));
        assertThat(waiterBackoffCalls, empty());
        assertThat(seenOverrides, contains(sameInstance(optionOverride), sameInstance(optionOverride)));
    }

    @Test
    public void waitOptionsFallBackToWaiterSettings() {
        List<RequestOverrideConfig> seenOverrides = new ArrayList<>();
        List<Integer> waiterBackoffCalls = new ArrayList<>();
        var waiterOverride = RequestOverrideConfig.builder().build();
        var waiter = recordingWaiter(seenOverrides);
        waiter.backoffStrategy((attempt, remaining) -> {
            waiterBackoffCalls.add(attempt);
            return 0;
        });
        waiter.overrideConfig(waiterOverride);

        var result = waiter.waitFor(new GetFoosInput(ID),
                WaitOptions.builder().maxWaitTime(Duration.ofSeconds(5)).build());

        assertThat(result.attempts(), is(2));
        assertThat(waiterBackoffCalls, contains(1));
        assertThat(seenOverrides, contains(sameInstance(waiterOverride), sameInstance(waiterOverride)));
    }

    @Test
    public void waitUsesWaiterSettings() {
        List<RequestOverrideConfig> seenOverrides = new ArrayList<>();
        List<Integer> waiterBackoffCalls = new ArrayList<>();
        var waiterOverride = RequestOverrideConfig.builder().build();
        var waiter = recordingWaiter(seenOverrides);
        waiter.backoffStrategy((attempt, remaining) -> {
            waiterBackoffCalls.add(attempt);
            return 0;
        });
        waiter.overrideConfig(waiterOverride);

        waiter.wait(new GetFoosInput(ID), Duration.ofSeconds(5));

        assertThat(waiterBackoffCalls, contains(1));
        assertThat(seenOverrides, contains(sameInstance(waiterOverride), sameInstance(waiterOverride)));
    }

    @Test
    public void waitForThrowsOnFailureLikeWait() {
        var client = new MockClient(ID, List.of(new GetFoosOutput("BUILDING"), new GetFoosOutput("BROKEN")));
        var waiter = Waiter.builder(client::getFoosSync)
                .failure(Matcher.output(o -> o.status().equals("BROKEN")))
                .backoffStrategy((attempt, remaining) -> 0)
                .build();

        var e = assertThrows(WaiterFailureException.class,
                () -> waiter.waitFor(new GetFoosInput(ID), Duration.ofSeconds(5)));

        assertThat(e.getMessage(), equalTo("Waiter reached terminal, FAILURE state"));
        assertThat(e.getAttemptNumber(), is(2));
    }

    @Test
    public void waitForTimesOutLikeWait() {
        var client = new MockClient(ID, List.of(new GetFoosOutput("BUILDING"), new GetFoosOutput("BUILDING")));
        var waiter = Waiter.builder(client::getFoosSync)
                .success(Matcher.output(o -> o.status().equals("DONE")))
                .backoffStrategy((attempt, remaining) -> 20)
                .build();

        var e = assertThrows(WaiterFailureException.class,
                () -> waiter.waitFor(new GetFoosInput(ID),
                        WaitOptions.builder().maxWaitTime(Duration.ofMillis(5)).build()));

        assertThat(e.getMessage(), equalTo("Waiter timed out after 2 retry attempts."));
    }

    @Test
    public void waitOptionsRequireMaxWaitTime() {
        assertThrows(NullPointerException.class, () -> WaitOptions.builder().build());
    }

    private static Waiter<GetFoosInput, GetFoosOutput> recordingWaiter(List<RequestOverrideConfig> seenOverrides) {
        var client = new MockClient(ID, List.of(new GetFoosOutput("BUILDING"), new GetFoosOutput("DONE")));
        return Waiter.<GetFoosInput, GetFoosOutput>builder((input, override) -> {
            seenOverrides.add(override);
            return client.getFoosSync(input, override);
        })
                .success(Matcher.output(o -> o.status().equals("DONE")))
                .build();
    }

    private static final class NotFoundException extends ModeledException {
        private static final Schema SCHEMA = Schema.structureBuilder(ShapeId.from("smithy.example#NotFound"))
                .build();

        private NotFoundException() {
            super(SCHEMA, "not found");
        }

        @Override
        public void serializeMembers(ShapeSerializer serializer) {
            // do nothing
        }

        @Override
        public <T> T getMemberValue(Schema member) {
            return null;
        }
    }
}
