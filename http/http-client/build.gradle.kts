import java.net.Socket
import java.util.Properties

plugins {
    id("smithy-java.module-conventions")
    id("smithy-java.jmh-conventions")
    // Runs EpollChannelScheduleTest under many thread schedules: ./gradlew :http:http-client:frayTest
    id("org.pastalab.fray.gradle") version "0.9.3"
}

description = "Smithy's generic blocking HTTP client with bidirectional streaming"

extra["displayName"] = "Smithy :: Java :: HTTP :: Client"
extra["moduleName"] = "software.amazon.smithy.java.http.client"

// Separate source set for benchmark server (runs in separate process for clean flame graphs)
sourceSets {
    create("jmhServer") {
        java.srcDir("src/jmhServer/java")
    }
}

val jmhServerImplementation by configurations.getting

dependencies {
    api(project(":http:http-api"))
    api(project(":logging"))

    // netty-common provides HashedWheelTimer: a single shared timer wheel backs the per-read
    // deadline watchdog in SSLEngineTransport (arm/cancel is O(1), no per-read epoll Selector).
    implementation("io.netty:netty-common:4.2.22.Final")

    // Experimental persistent-registration epoll socket backend (opt-in, Linux-only). Provides the
    // io.netty.channel.unix.Socket / io.netty.channel.epoll.{Native,EpollEventArray,Epoll} types the
    // EpollChannel/EpollReactor/EpollAccess classes use. The classes (compile) are cross-platform; the
    // native .so is pulled per-arch at runtime only and gated behind Epoll.isAvailable() so non-Linux
    // hosts (and the default NIO path) never load it.
    implementation("io.netty:netty-transport-native-epoll:4.2.22.Final")
    runtimeOnly("io.netty:netty-transport-native-epoll:4.2.22.Final:linux-x86_64")
    runtimeOnly("io.netty:netty-transport-native-epoll:4.2.22.Final:linux-aarch_64")

    // Netty for HTTP/2 integration tests
    testImplementation("io.netty:netty-all:4.2.22.Final")
    testImplementation("org.bouncycastle:bcpkix-jdk18on:1.87")
    // Jackson for HPACK test suite JSON parsing
    testImplementation("com.fasterxml.jackson.core:jackson-databind:2.23.1")

    // Jazzer for fuzz testing
    testImplementation(libs.jazzer.junit)
    testImplementation(libs.jazzer.api)
    testImplementation(libs.lincheck)

    // Add Apache HttpClient for benchmarking comparison
    jmh("org.apache.httpcomponents.client5:httpclient5:5.6.6")

    // Helidon WebClient for benchmarking comparison
    jmh("io.helidon.webclient:helidon-webclient:4.5.4")
    jmh("io.helidon.webclient:helidon-webclient-http2:4.5.4")

    // Netty for raw HTTP/2 benchmarking
    jmh("io.netty:netty-all:4.2.22.Final")

    jmh(project(":benchmarks:benchmark-commons"))

    // Productionized smithy transports for benchmarking
    jmh(project(":client:client-http"))
    jmh(project(":client:client-http-boringssl"))
    jmh(project(":client:client-core"))

    // Benchmark server dependencies (Netty runs in separate process)
    jmhServerImplementation("io.netty:netty-all:4.2.22.Final")
    jmhServerImplementation("org.bouncycastle:bcpkix-jdk18on:1.87")
}

// Fixed ports for benchmark server (matches BenchmarkServer.java defaults)
val benchmarkH1Port = 18080
val benchmarkH2Port = 18443
val benchmarkH2cPort = 18081

val benchmarkPidFile = layout.buildDirectory.file("benchmark-server.pid")

// Capture classpath at configuration time for config cache compatibility
val jmhServerClasspath = sourceSets["jmhServer"].runtimeClasspath

// Run this server jar with the JMH jar on the classpath for its dependencies.
val jmhServerJar by tasks.registering(Jar::class) {
    from(sourceSets["jmhServer"].output)
    archiveClassifier.set("jmh-server")
    manifest { attributes("Main-Class" to "software.amazon.smithy.java.http.client.BenchmarkServer") }
}

// Task to start the benchmark server in a background process
val startBenchmarkServer by tasks.registering {
    dependsOn("jmhServerClasses")
    notCompatibleWithConfigurationCache("Starts external process")

    doLast {
        val pidFile = benchmarkPidFile.get().asFile
        pidFile.parentFile.mkdirs()

        // Build classpath for server
        val serverClasspath = jmhServerClasspath.asPath

        val processBuilder =
            ProcessBuilder(
                "java",
                "-cp",
                serverClasspath,
                "software.amazon.smithy.java.http.client.BenchmarkServer",
            )
        processBuilder.inheritIO()

        val process = processBuilder.start()

        // Store PID for later cleanup
        pidFile.writeText(process.pid().toString())

        // Wait for server to be ready (try connecting)
        var attempts = 0
        var ready = false
        while (!ready && attempts < 50) {
            Thread.sleep(100)
            attempts++
            if (!process.isAlive) {
                pidFile.delete()
                throw GradleException("Benchmark server process exited before becoming ready")
            }
            try {
                Socket("localhost", benchmarkH2cPort).close()
                ready = true
            } catch (e: Exception) {
                // Server not ready yet
            }
        }

        if (!ready) {
            process.destroyForcibly()
            throw GradleException("Benchmark server failed to start (not ready after 5s)")
        }

        if (!process.isAlive) {
            pidFile.delete()
            throw GradleException("Benchmark server exited during startup")
        }

        println("Benchmark server started (PID: ${process.pid()})")
        println("  H1:  http://localhost:$benchmarkH1Port")
        println("  H2:  https://localhost:$benchmarkH2Port")
        println("  H2C: http://localhost:$benchmarkH2cPort")
    }
}

// Task to stop the benchmark server
val stopBenchmarkServer by tasks.registering {
    notCompatibleWithConfigurationCache("Stops external process")

    doLast {
        val pidFile = benchmarkPidFile.get().asFile
        if (pidFile.exists()) {
            val pid = pidFile.readText().trim().toLong()
            try {
                ProcessHandle.of(pid).ifPresent { handle ->
                    handle.destroy()
                    println("Stopped benchmark server (PID: $pid)")
                }
            } catch (e: Exception) {
                println("Warning: Could not stop server: ${e.message}")
            }
            pidFile.delete()
        }
    }
}

// External benchmark-server host. When non-null:
//   * the local startBenchmarkServer/stopBenchmarkServer hooks are skipped (you start the
//     server yourself on the remote host)
//   * -Djmh.bench.host=$externalBenchHost is forwarded into the forked JMH JVM so
//     BenchmarkSupport.BENCH_HOST resolves to the remote host
// Set via -Pjmh.bench.host=<host> or the BENCH_HOST env var.
val externalBenchHost =
    (project.findProperty("jmh.bench.host") as String?)?.takeIf { it.isNotBlank() }
        ?: System.getenv("BENCH_HOST")?.takeIf { it.isNotBlank() }

jmh {
    val includesProp = project.findProperty("jmh.includes")?.toString()
    val jvmArgsProp = project.findProperty("jmh.jvmArgsAppend")?.toString()
    val profilersProp = project.findProperty("jmh.profilers")?.toString()
    includes = if (includesProp != null) listOf(includesProp) else listOf(".*")

    warmupIterations = (project.findProperty("jmh.warmupIterations") as String?)?.toInt() ?: 3
    iterations = (project.findProperty("jmh.iterations") as String?)?.toInt() ?: 3
    fork = (project.findProperty("jmh.fork") as String?)?.toInt() ?: 1
    resultFormat = "CSV"
    resultsFile = project.file("build/reports/jmh/results.csv")
    val args = mutableListOf<String>()
    if (jvmArgsProp != null) {
        args += jvmArgsProp.split(Regex("\\s*;\\s*")).filter { it.isNotEmpty() }
    }
    // Forward -Pjmh.bench.host into the forked JMH JVM so BenchmarkSupport sees it.
    if (externalBenchHost != null) {
        args += "-Djmh.bench.host=$externalBenchHost"
    }
    if (args.isNotEmpty()) {
        jvmArgsAppend = args
    }
    if (profilersProp != null) {
        val profilerSpecs =
            if (profilersProp.contains(";;")) {
                profilersProp.split(Regex("\\s*;;\\s*")).filter { it.isNotEmpty() }
            } else {
                listOf(profilersProp)
            }
        profilers.addAll(profilerSpecs)
    }
    // Use standalone asprof for profiling instead of bundled async profiler
    // profilers.add("async:output=flamegraph")
    // profilers.add("gc")

    // JIT diagnostics - uncomment for trace-abort analysis
    // jvmArgsAppend = listOf(
    //     "-XX:+UnlockDiagnosticVMOptions",
    //     "-XX:+LogCompilation",
    //     "-XX:LogFile=build/reports/jmh/jit.log",
    //     "-XX:+TraceDeoptimization",
    //     "-XX:+PrintInlining"
    // )

    // Attach async-profiler via agentpath for profiling
    // val apLib = ...
    // jvmArgsAppend = listOf(...)
}

// Make jmh task auto-start/stop the benchmark server, unless an external host is targeted
// via -Pjmh.bench.host=<host> (or the BENCH_HOST env var). When an external host is used,
// start the server yourself on that host (java -jar build/libs/.../jmhServer.jar etc.).
tasks.named("jmh") {
    if (externalBenchHost == null) {
        dependsOn(startBenchmarkServer)
        finalizedBy(stopBenchmarkServer)
    }
    // Note: when targeting an external host (-Pjmh.bench.host=...), start the BenchmarkServer
    // yourself on that host — the local start/stop hooks are skipped here.
}

// The kernel simulator uses Java 22's foreign memory API to access socket buffers.
tasks.named<JavaCompile>("compileTestJava") {
    options.release.set(22)
}

tasks.test {
    maxHeapSize = "2g"
    // Lincheck loads an agent that instruments the classes of its JVM. It gets a task of its own.
    useJUnitPlatform { excludeTags("lincheck") }
    // The simulator uses MemorySegment.reinterpret to access native socket buffers.
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    System.getProperties().stringPropertyNames().filter { it.startsWith("epoll.conformance.") }.forEach {
        systemProperty(it, System.getProperty(it))
    }
}

// Model checking of small epoll transport scenarios: ./gradlew :http:http-client:lincheckTest
tasks.register<Test>("lincheckTest") {
    description = "Runs the Lincheck scenarios of the epoll transport."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("lincheck") }
    maxHeapSize = "2g"
    jvmArgs("--enable-native-access=ALL-UNNAMED", "-XX:+EnableDynamicAgentLoading")
    System.getProperty("epoll.lincheck.invocations")?.let { systemProperty("epoll.lincheck.invocations", it) }
}

pitest {
    jvmArgs.add("--enable-native-access=ALL-UNNAMED")
    // Run the epoll mutation tests with ./gradlew :http:http-client:pitest -PepollMutation.
    if (providers.gradleProperty("epollMutation").isPresent) {
        targetClasses.set(
            setOf(
                "software.amazon.smithy.java.http.client.connection.EpollChannel*",
                "software.amazon.smithy.java.http.client.connection.EpollKernelWaiter*",
                "software.amazon.smithy.java.http.client.connection.EpollReactor*",
            ),
        )
        targetTests.set(setOf("software.amazon.smithy.java.http.client.connection.EpollChannelSimulatedTest"))
        timeoutConstInMillis.set(20000)
    }
}
