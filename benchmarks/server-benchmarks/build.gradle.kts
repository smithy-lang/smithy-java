plugins {
    id("smithy-java.java-conventions")
    id("com.gradleup.shadow")
    application
    id("software.amazon.smithy.gradle.smithy-base")
}

description =
    "Server ops/CPU-sec benchmark: complete server-side request handling, driven by a replay load generator in a child JVM."

application {
    mainClass.set("software.amazon.smithy.java.benchmarks.server.ServerBenchmark")
    // Disable background JIT compilation for Gradle runs.
    applicationDefaultJvmArgs = listOf("-Xbatch")
}

val sharedModelDir = layout.projectDirectory.dir("../serde-benchmarks/model")

dependencies {
    implementation(project(":benchmarks:benchmark-commons"))

    smithyBuild(project(":codegen:codegen-plugin"))
    smithyBuild(project(":client:client-core"))
    smithyBuild(project(":client:client-rpcv2-cbor"))
    smithyBuild(project(":aws:client:aws-client-restjson"))
    smithyBuild(project(":aws:aws-sigv4"))
    smithyBuild(project(":aws:client:aws-client-core"))
    smithyBuild(project(":server:server-api"))

    implementation(libs.smithy.model)
    implementation(libs.smithy.aws.traits)
    implementation(libs.smithy.protocol.traits)
    implementation(libs.smithy.protocol.test.traits)
    implementation(libs.smithy.utils)

    implementation(project(":core"))
    implementation(project(":io"))
    implementation(project(":logging"))
    implementation(project(":context"))
    implementation(project(":framework-errors"))
    implementation(project(":http:http-api"))
    implementation(project(":http:http-hpack"))
    // The load generator's own TLS: BoringSSL, so that its crypto leaves nothing for its collector. The base jar
    // has the Java classes; the native library is in the per-platform artifacts, of which the host's is loaded.
    implementation(libs.netty.all)
    implementation("io.netty:netty-tcnative-boringssl-static:2.0.86.Final")
    runtimeOnly("io.netty:netty-tcnative-boringssl-static:2.0.86.Final:osx-aarch_64")
    runtimeOnly("io.netty:netty-tcnative-boringssl-static:2.0.86.Final:osx-x86_64")
    runtimeOnly("io.netty:netty-tcnative-boringssl-static:2.0.86.Final:linux-x86_64")
    runtimeOnly("io.netty:netty-tcnative-boringssl-static:2.0.86.Final:linux-aarch_64")
    implementation(project(":http:http-binding"))
    implementation(project(":codecs:json-codec", configuration = "shadow"))
    implementation(project(":codecs:cbor-codec"))

    // The servers under test.
    implementation(project(":server:server-api"))
    implementation(project(":server:server-core"))
    implementation(project(":server:server-http"))
    implementation(project(":server:server-netty"))
    implementation(project(":server:server-rpcv2-cbor"))
    implementation(project(":aws:server:aws-server-restjson"))

    // Generated clients produce each case's request bytes and check the first response. They do no I/O.
    implementation(project(":client:client-core"))
    implementation(project(":client:client-http"))
    implementation(project(":client:client-http-binding"))
    implementation(project(":client:client-rpcv2-cbor"))
    implementation(project(":endpoints"))
    implementation(project(":auth-api"))
    implementation(project(":retries-api"))
    implementation(project(":retries"))
    implementation(project(":aws:aws-sigv4"))
    implementation(project(":aws:aws-auth-api"))
    implementation(project(":aws:client:aws-client-core"))
    implementation(project(":aws:client:aws-client-restjson"))
    // Client protocols without a smithy-java server: used only to export the requests their clients send.
    implementation(project(":aws:client:aws-client-awsjson"))
    implementation(project(":aws:client:aws-client-awsquery"))
    implementation(project(":codecs:xml-codec"))

    // Typed inputs and outputs from protocol-test params, as in the client benchmark.
    implementation(project(":protocol-test-harness"))
}

// One canonical case list for client and server benchmarks: reuse the client benchmark's file.
val canonicalBenchmarkList by tasks.registering(Sync::class) {
    group = "build"
    description = "Copy the canonical benchmark id list from the client e2e benchmark."
    from("../e2e-benchmarks/src/main/resources") {
        include("software/amazon/smithy/java/benchmarks/e2e/canonical-benchmarks.txt")
    }
    into(layout.buildDirectory.dir("generated-resources/canonical-list"))
}

// Package the shared models for runtime discovery.
abstract class GenerateSmithyManifest : DefaultTask() {
    @get:InputDirectory
    abstract val sourceDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun run() {
        val outRoot = outputDir.get().asFile
        val smithyDir = outRoot.resolve("META-INF/smithy")
        smithyDir.deleteRecursively()
        smithyDir.mkdirs()

        val srcRoot = sourceDir.get().asFile
        val entries = mutableListOf<String>()
        srcRoot.walkTopDown().filter { it.isFile && it.extension == "smithy" }.forEach { f ->
            val rel = f.relativeTo(srcRoot).invariantSeparatorsPath
            f.copyTo(smithyDir.resolve(rel), overwrite = true)
            entries += rel
        }
        entries.sort()

        smithyDir.resolve("manifest").writeText(entries.joinToString("\n", postfix = "\n"))
    }
}

val generateSmithyManifest by tasks.registering(GenerateSmithyManifest::class) {
    group = "build"
    description = "Copy the shared benchmark .smithy files to META-INF/smithy/ and generate the model manifest."
    sourceDir.set(sharedModelDir)
    outputDir.set(layout.buildDirectory.dir("generated-resources/smithy-manifest"))
}

// Record build details for benchmark hosts without the repository.
abstract class WriteBuildInfo : DefaultTask() {
    @get:Input
    abstract val commit: Property<String>

    @get:Input
    abstract val branch: Property<String>

    @get:Input
    abstract val dirty: Property<Boolean>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun run() {
        val file = outputDir.get().asFile.resolve("META-INF/smithy-java-e2e-benchmarks/build-info.properties")
        file.parentFile.mkdirs()
        file.writeText("commit=${commit.get()}\nbranch=${branch.get()}\ndirty=${dirty.get()}\n")
    }
}

fun git(vararg args: String): Provider<String> =
    providers
        .exec {
            workingDir = rootDir
            commandLine("git", *args)
            isIgnoreExitValue = true
        }.standardOutput.asText
        .map { it.trim() }

val writeBuildInfo by tasks.registering(WriteBuildInfo::class) {
    group = "build"
    description = "Record the git commit and branch the benchmark jar was built from."
    commit.set(git("rev-parse", "HEAD").map { it.ifEmpty { "unknown" } })
    branch.set(git("rev-parse", "--abbrev-ref", "HEAD").map { it.ifEmpty { "unknown" } })
    dirty.set(git("status", "--porcelain", "--untracked-files=no").map { it.isNotEmpty() })
    outputDir.set(layout.buildDirectory.dir("generated-resources/build-info"))
}

// Merge service descriptors before processResources can overwrite duplicate paths.
abstract class MergeServiceFiles : DefaultTask() {
    @get:InputFiles
    abstract val serviceDirs: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun run() {
        val out = outputDir.get().asFile.resolve("META-INF/services")
        out.deleteRecursively()
        out.mkdirs()
        val merged = sortedMapOf<String, LinkedHashSet<String>>()
        serviceDirs.files.filter { it.isDirectory }.forEach { dir ->
            dir.listFiles()?.filter { it.isFile }?.forEach { file ->
                merged.getOrPut(file.name) { linkedSetOf() } +=
                    file.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
            }
        }
        merged.forEach { (name, providers) ->
            out.resolve(name).writeText(providers.joinToString("\n", postfix = "\n"))
        }
    }
}

// One service carries every protocol, so one projection generates the server and the client.
val codegenProjections = listOf("server-data-plane")

afterEvaluate {
    val projectionPaths =
        codegenProjections.map { name ->
            smithy.getPluginProjectionPath(name, "java-codegen").get()
        }
    val mergeCodegenServiceFiles by tasks.registering(MergeServiceFiles::class) {
        group = "build"
        description = "Merge the META-INF/services descriptors emitted by the codegen projections."
        dependsOn("smithyBuild")
        projectionPaths.forEach { serviceDirs.from("$it/resources/META-INF/services") }
        outputDir.set(layout.buildDirectory.dir("generated-resources/merged-services"))
    }
    sourceSets.named("main") {
        java {
            projectionPaths.forEach { srcDir("$it/java") }
        }
        resources {
            projectionPaths.forEach { srcDir("$it/resources") }
            exclude("META-INF/services/**")
            srcDir(generateSmithyManifest)
            srcDir(writeBuildInfo)
            srcDir(canonicalBenchmarkList)
        }
    }
    tasks.named<Copy>("processResources") {
        from(mergeCodegenServiceFiles)
    }
}

// The imported model directories are not inputs of smithyBuild by default, so a model edit would leave
// stale generated code behind.
tasks.named("smithyBuild") {
    inputs.dir(sharedModelDir)
    inputs.dir(layout.projectDirectory.dir("model"))
}

tasks.named("compileJava") {
    dependsOn("smithyBuild")
}

tasks.named<Copy>("processResources") {
    duplicatesStrategy = DuplicatesStrategy.FAIL
    dependsOn("smithyBuild")
}

tasks.named<com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar>("shadowJar") {
    archiveBaseName.set("smithy-java-server-benchmark")
    archiveClassifier.set("")
    archiveVersion.set("")
    duplicatesStrategy = DuplicatesStrategy.INCLUDE
    filesNotMatching(listOf("META-INF/services/**", "META-INF/smithy/manifest")) {
        duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    }
    mergeServiceFiles()
    // Append all model manifests so runtime discovery finds every model.
    transform(com.github.jengelman.gradle.plugins.shadow.transformers.AppendingTransformer::class.java) {
        resource = "META-INF/smithy/manifest"
    }
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
}

tasks.named("assemble") {
    dependsOn("shadowJar")
}

// Writes the request the generated client sends for every canonical case, for server benchmarks elsewhere.
tasks.register<JavaExec>("exportRequests") {
    group = "benchmark"
    description = "Export each canonical case's HTTP/1.1 request to build/request-export (or -PexportDir=...)."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("software.amazon.smithy.java.benchmarks.server.RequestExport")
    val exportDir =
        providers.gradleProperty("exportDir").orElse(
            layout.buildDirectory
                .dir("request-export")
                .map { it.asFile.path },
        )
    args(exportDir.get())
}
