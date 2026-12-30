//This ensures composite builds also have the repositories configured.
pluginManagement {
    repositories {
        mavenLocal()
        mavenCentral()
        gradlePluginPortal()
    }
}

rootProject.name = "smithy-java"

// BOM (Bill of Materials)
include(":bom")

// AI
include(":smithy-ai-traits")

// Common modules
include(":context")
include(":core")
include(":dynamic-schemas")
include(":io")
include(":logging")
include(":metrics")
include(":metrics-emf")
include(":version-spi")

// CLI
include(":cli")

// Common components
include(":auth-api")
include(":endpoints")
include(":framework-errors")
include(":http:http-api")
include(":http:http-binding")
include(":http:http-client")
include(":http:http-epoll")
include(":http:http-hpack")
include(":retries-api")
include(":retries")

// Codecs
include(":codecs:codec-commons")
include(":codecs:cbor-codec")
include(":codecs:json-codec")
include(":codecs:xml-codec")

// Client
include(":client:client-core")
include(":client:client-auth-api")
include(":client:client-http")
include(":client:client-http-binding")
include(":client:client-rpcv2")
include(":client:client-http-smithy")
include(":client:client-http-boringssl")
include(":client:client-rpcv2-cbor")
include(":client:client-rpcv2-json")
include(":client:dynamic-client")
include(":client:client-mock-plugin")
include(":client:client-waiters")
include(":client:client-rulesengine")
include(":client:client-metrics-otel")

// Server
include(":server:server-api")
include(":server:server-core")
include(":server:server-http")
include(":server:server-netty")
include(":server:server-rpcv2")
include(":server:server-rpcv2-cbor")
include(":server:server-rpcv2-json")
include(":server:server-proxy")

// Codegen
include(":codegen:codegen-core")
include(":codegen:codegen-plugin")

// Utilities
include(":jmespath")
include(":rulesengine")
include(":protocol-test-harness")
include(":fuzz-test-harness")

// AWS specific
include(":aws:aws-event-streams")
include(":aws:aws-sigv4")
include(":aws:aws-sigv4-s3express")
include(":aws:client:aws-client-awsjson")
include(":aws:client:aws-client-core")
include(":aws:client:aws-client-http")
include(":aws:client:aws-client-restjson")
include(":aws:client:aws-client-restxml")
include(":aws:client:aws-client-s3")
include(":aws:client:aws-client-awsquery")
include(":aws:client:aws-client-rulesengine")
include(":aws:integrations:aws-lambda-endpoint")
include(":aws:server:aws-server-restjson")
include(":aws:aws-auth-api")
include(":aws:aws-credential-chain")
include(":aws:aws-config")
include(":aws:aws-credentials-imds")
include(":aws:aws-credentials-sts")

// AWS service bundling code
include(":aws:aws-service-bundle")
include(":aws:aws-service-bundler")
include(":aws:aws-mcp-types")

// AWS SDK V2 shims
include(":aws:sdkv2:aws-sdkv2-retries")
include(":aws:sdkv2:aws-sdkv2-shapes")
include(":aws:sdkv2:aws-sdkv2-auth")

// Examples
include(":examples")
include(":examples:basic-server")
include(":examples:transcribestreaming-client")
include(":examples:end-to-end")
include(":examples:event-streaming-client")
include(":examples:lambda")
include(":examples:restjson-client")
include(":examples:standalone-types")
include(":examples:closure-types")
include(":examples:closure-types:types")
include(":examples:closure-types:server")
include(":examples:closure-types:client")
include(":examples:closure-types:consumer")
include(":examples:mcp-server")
include(":examples:mcp-traits-example")

//MCP
include(":mcp")
include(":mcp:mcp-schemas")
include(":mcp:mcp-server")

include(":model-bundle")
include(":model-bundle:model-bundle-api")

// Benchmarks (not published)
include(":benchmarks")
include(":benchmarks:benchmark-commons")
include(":benchmarks:serde-benchmarks")
include(":benchmarks:e2e-benchmarks")
include(":benchmarks:server-benchmarks")
include(":benchmarks:live-benchmarks")
