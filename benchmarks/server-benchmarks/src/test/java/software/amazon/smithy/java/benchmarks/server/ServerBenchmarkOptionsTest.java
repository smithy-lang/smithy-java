/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.benchmarks.server.ServerBenchmarkOptions.Window;

class ServerBenchmarkOptionsTest {

    @Test
    void defaultsAreHttpCurrentNettyAtOneConnectionAndTheOperatingPoint() {
        var options = ServerBenchmarkOptions.parse(new String[0]);

        assertThat(options.mode()).isEqualTo("http");
        assertThat(options.target()).isEqualTo("smithy-http");
        assertThat(options.concurrency()).containsExactly(1, 256);
        assertThat(options.serverCores()).isEqualTo(16);
        assertThat(options.quick()).isFalse();
        assertThat(options.injectSpinMicros()).isZero();
        assertThat(options.injectLockSleepMicros()).isZero();
        assertThat(options.openLoop()).as("both load models by default").isTrue();
        assertThat(options.closedLoop()).isTrue();
        assertThat(options.rates()).as("rates come from the rate table").isNull();
        assertThat(options.pool()).isEqualTo(2_048);
        assertThat(options.generatorThreads()).isEqualTo(16);
        assertThat(options.selfCheck()).isFalse();
        assertThat(options.output().toString()).startsWith("server-benchmark-").endsWith(".json");
    }

    @Test
    void selectsTheCanonicalCasesOfServerProtocols() {
        var all = ServerBenchmarkOptions.parse(new String[0]).selectCaseIds();
        var cbor = ServerBenchmarkOptions.parse(new String[] {"--protocol", "rpcv2Cbor"}).selectCaseIds();
        var filtered = ServerBenchmarkOptions.parse(new String[] {"--filter", "getobject_s,PutItemRequest_Baseline"})
                .selectCaseIds();

        assertThat(all).hasSize(29).doesNotHaveDuplicates();
        assertThat(all).allMatch(id -> id.startsWith("rpcv2Cbor_") || id.startsWith("restJson1_"));
        assertThat(cbor).hasSize(19).allMatch(id -> id.startsWith("rpcv2Cbor_"));
        assertThat(filtered).containsExactly("rpcv2Cbor_PutItemRequest_Baseline", "restJson1_GetObject_S");
    }

    @Test
    void benchmarkIdCarriesTheConcurrencyLevel() {
        assertThat(ServerBenchmarkOptions.benchmarkId("rpcv2Cbor_PutItemRequest_ShallowMap_M", 64))
                .isEqualTo("rpcv2Cbor_PutItemRequest_ShallowMap_M@c64");
    }

    @Test
    void theStandardWindowIsTwentyToSixtySecondsOfWarmupAndTenSecondsMeasured() {
        Window window = ServerBenchmarkOptions.parse(new String[0]).window();

        assertThat(window).isEqualTo(new Window(20, 60, 5, 10, 1, 10));
        assertThat(window.describe()).isEqualTo("warm up in one-second slices for at least 20 s, then until JIT "
                + "compilation stays below 2% of wall time for 5 consecutive slices, at most 60 s; System.gc(); then "
                + "a fixed 10 s wall-clock window");
    }

    @Test
    void quickShortensWarmupAndWindow() {
        Window window = ServerBenchmarkOptions.parse(new String[] {"--quick"}).window();

        assertThat(window.warmupMinSeconds()).isEqualTo(2);
        assertThat(window.warmupMaxSeconds()).isEqualTo(6);
        assertThat(window.measureSeconds()).isEqualTo(2);
    }

    @Test
    void parsesVerificationAndRunOptions() {
        var options = ServerBenchmarkOptions.parse(new String[] {
                "--concurrency",
                "4,16,4",
                "--quick",
                "--inject-spin-micros",
                "50",
                "--inject-lock-sleep-micros",
                "100",
                "--notes",
                "check",
                "--instance-type",
                "m7i.metal-24xl",
                "--server-cores",
                "4",
                "--output",
                "out.json"});

        assertThat(options.concurrency()).containsExactly(4, 16);
        assertThat(options.quick()).isTrue();
        assertThat(options.injectSpinMicros()).isEqualTo(50);
        assertThat(options.injectLockSleepMicros()).isEqualTo(100);
        assertThat(options.notes()).isEqualTo("check");
        assertThat(options.instanceType()).isEqualTo("m7i.metal-24xl");
        assertThat(options.output().toString()).isEqualTo("out.json");
        assertThat(options.serverCores()).isEqualTo(4);
    }

    @Test
    void acceptsEveryWireMode() {
        for (String mode : new String[] {"http", "https", "h2c", "h2", "H2"}) {
            var options = ServerBenchmarkOptions.parse(new String[] {"--mode", mode});
            assertThat(options.mode()).isEqualTo(mode.toLowerCase(java.util.Locale.ROOT));
            assertThat(options.wire().mode()).isEqualTo(options.mode());
        }
        assertThat(ServerBenchmarkOptions.parse(new String[] {"--mode", "https", "--target", "netty"}).wire().tls())
                .isTrue();
    }

    @Test
    void rejectsWhatIsNotImplemented() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> ServerBenchmarkOptions.parse(new String[] {"--mode", "h3"}))
                .withMessageContaining("Unknown mode");
        // The canned responder of the self-check speaks HTTP/1.1 in plaintext only, and Netty has no HTTP/2.
        assertThatIllegalArgumentException()
                .isThrownBy(() -> ServerBenchmarkOptions.parse(new String[] {"--mode", "h2", "--self-check"}))
                .withMessageContaining("--self-check");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> ServerBenchmarkOptions.parse(new String[] {"--mode", "h2c", "--target", "netty"}))
                .withMessageContaining("HTTP/2");
        assertThatIllegalArgumentException()
                .isThrownBy(() -> ServerBenchmarkOptions.parse(new String[] {"--protocol", "restXml"}));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> ServerBenchmarkOptions.parse(new String[] {"--concurrency", "0"}));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> ServerBenchmarkOptions.parse(new String[] {"--concurrency"}));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> ServerBenchmarkOptions.parse(new String[] {"--server-cores", "0"}));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> ServerBenchmarkOptions.parse(new String[] {"--no-capacity-probe"}));
        assertThatIllegalArgumentException().isThrownBy(() -> ServerBenchmarkOptions.parse(new String[] {"--nope"}));
        assertThatIllegalArgumentException().isThrownBy(() -> ServerTarget.create("new-engine"));
    }

    @Test
    void openLoopOptionsSelectTheLoadModelRatesPoolAndThreads() {
        var options = ServerBenchmarkOptions.parse(new String[] {
                "--load",
                "open",
                "--rates",
                "500, 2000,500",
                "--pool",
                "4096",
                "--generator-threads",
                "16",
                "--self-check"});

        assertThat(options.openLoop()).isTrue();
        assertThat(options.closedLoop()).isFalse();
        assertThat(options.rates()).containsExactly(500L, 2_000L);
        assertThat(options.pool()).isEqualTo(4_096);
        assertThat(options.generatorThreads()).isEqualTo(16);
        assertThat(options.selfCheck()).isTrue();
        assertThat(ServerBenchmarkOptions.parse(new String[] {"--load", "closed"}).openLoop()).isFalse();
        assertThat(ServerBenchmarkOptions.rateBenchmarkId("rpcv2Cbor_GetItemOutput_S", 630_000))
                .isEqualTo("rpcv2Cbor_GetItemOutput_S@r630000");
    }

    @Test
    void rejectsOpenLoopOptionsThatCannotWork() {
        Assertions
                .assertThatThrownBy(() -> ServerBenchmarkOptions.parse(new String[] {"--load", "sideways"}))
                .isInstanceOf(IllegalArgumentException.class);
        Assertions
                .assertThatThrownBy(() -> ServerBenchmarkOptions.parse(new String[] {"--rates", "0"}))
                .isInstanceOf(IllegalArgumentException.class);
        Assertions.assertThatThrownBy(
                () -> ServerBenchmarkOptions.parse(new String[] {"--pool", "4", "--generator-threads", "8"}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("--pool");
    }

    @Test
    void theOpenLoopWindowStopsTheLoadForTheCollectionAndSettlesBeforeMeasuring() {
        String text = Window.STANDARD.describeOpenLoop();

        assertThat(text).contains("contiguous one-second slices")
                .contains("stop the load and let it drain; System.gc() in the server and in the generator")
                .contains("for 1 to 10 s until, at the end of a second, no arrival is waiting for a connection and at "
                        + "most 1% had to wait during it")
                .contains("10 s window");
    }

    @Test
    void pointsSelectExactOpenLoopPointsAndTheirCases() {
        var options = ServerBenchmarkOptions.parse(new String[] {
                "--points",
                "rpcv2Cbor_GetItemOutput_S@r630000,restJson1_GetObject_S@r980000",
                "--log-generator-jvm"});
        RateTable table = RateTable.load();

        assertThat(options.selectCaseIds()).containsExactly("rpcv2Cbor_GetItemOutput_S", "restJson1_GetObject_S");
        assertThat(ServerBenchmark.pointRates(options, table, "rpcv2Cbor_GetItemOutput_S")).containsExactly(630_000L);
        assertThat(ServerBenchmark.pointRates(options, table, "restJson1_GetObject_S")).containsExactly(980_000L);
        assertThat(ServerBenchmark.rates(options, table, "restJson1_GetObject_S"))
                .as("the self-check still goes by the case's highest rate")
                .containsExactly(610_000L, 980_000L);
        assertThat(ServerBenchmark.generatorJvmFlags(options)).anyMatch(flag -> flag.startsWith("-Xlog:safepoint"));
        assertThat(ServerBenchmark.generatorJvmFlags(ServerBenchmarkOptions.parse(new String[0])))
                .noneMatch(flag -> flag.startsWith("-Xlog"));
        Assertions
                .assertThatThrownBy(() -> ServerBenchmarkOptions.parse(new String[] {"--points", "nonsense"}))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
