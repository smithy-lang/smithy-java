/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import software.amazon.smithy.java.benchmarks.MinimalInput;
import software.amazon.smithy.java.benchmarks.WireBodyNormalizer;
import software.amazon.smithy.java.benchmarks.server.loadgen.RawResponse;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.schema.Schema;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.schema.ShapeBuilder;
import software.amazon.smithy.java.core.schema.TraitKey;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.protocoltests.harness.ProtocolTestDocument;
import software.amazon.smithy.model.Model;
import software.amazon.smithy.model.node.Node;
import software.amazon.smithy.model.node.ObjectNode;
import software.amazon.smithy.model.shapes.OperationShape;
import software.amazon.smithy.model.shapes.ShapeType;
import software.amazon.smithy.model.shapes.StructureShape;
import software.amazon.smithy.model.traits.HttpTrait;
import software.amazon.smithy.protocoltests.traits.HttpMessageTestCase;
import software.amazon.smithy.protocoltests.traits.HttpRequestTestCase;
import software.amazon.smithy.protocoltests.traits.HttpRequestTestsTrait;
import software.amazon.smithy.protocoltests.traits.HttpResponseTestCase;
import software.amazon.smithy.protocoltests.traits.HttpResponseTestsTrait;

/**
 * The benchmark cases: the client benchmark's canonical list, restricted to protocols with a server.
 *
 * <p>The list itself is the client benchmark's file, copied into this module's resources at build time.
 */
final class ServerCases {

    static final String TAG = "serde-benchmark";

    private static final String CANONICAL_RESOURCE =
            "/software/amazon/smithy/java/benchmarks/e2e/canonical-benchmarks.txt";

    private static final Model MODEL = Model.assembler(ServerCases.class.getClassLoader())
            .discoverModels(ServerCases.class.getClassLoader())
            .assemble()
            .unwrap();

    private static final Map<String, RequestEntry> REQUESTS = indexRequests();
    private static final Map<String, ResponseEntry> RESPONSES = indexResponses();
    private static final List<String> ALL_CANONICAL = loadCanonical();
    private static final List<String> CANONICAL = ALL_CANONICAL.stream()
            .filter(id -> ServerProtocol.forBenchmarkId(id) != null)
            .toList();

    private ServerCases() {}

    static Model model() {
        return MODEL;
    }

    static List<String> canonicalIds() {
        return CANONICAL;
    }

    static List<String> allCanonicalIds() {
        return ALL_CANONICAL;
    }

    record RequestSide(
            String id,
            String protocolId,
            String operationName,
            ServerCase.Source source,
            SerializableStruct input,
            ObjectNode minimalInput) {}

    /** The request side of a case. For a response case the input holds only labels and required members. */
    static RequestSide requestSide(String id) {
        String protocolId = id.substring(0, id.indexOf('_', id.startsWith("awsJson1_0") ? "awsJson1_0".length() : 0));
        var request = REQUESTS.get(id);
        if (request != null) {
            var operation = resolveOperation(request.operation());
            return new RequestSide(
                    id,
                    protocolId,
                    request.operation().getId().getName(),
                    ServerCase.Source.REQUEST,
                    buildStruct(operation.inputBuilder(), operation.inputSchema(), request.testCase().getParams()),
                    null);
        }
        var response = RESPONSES.get(id);
        if (response == null) {
            throw new IllegalArgumentException("No " + TAG + " case with id '" + id + "'");
        }
        var operation = resolveOperation(response.operation());
        ObjectNode minimal = MinimalInput.forOperation(MODEL, response.operation());
        return new RequestSide(
                id,
                protocolId,
                response.operation().getId().getName(),
                ServerCase.Source.RESPONSE,
                buildStruct(operation.inputBuilder(), operation.inputSchema(), minimal),
                minimal);
    }

    /**
     * Builds a case. A response case needs the client to turn its wire fixture into the typed output the handler
     * will return, because response fixtures carry bytes and no params.
     */
    static ServerCase build(String id, CaseClient client) {
        var protocol = Objects.requireNonNull(ServerProtocol.forBenchmarkId(id), () -> "No server protocol for " + id);
        var request = REQUESTS.get(id);
        if (request != null) {
            var operation = resolveOperation(request.operation());
            var input = buildStruct(operation.inputBuilder(), operation.inputSchema(), request.testCase().getParams());
            var outputShape = MODEL.expectShape(request.operation().getOutputShape(), StructureShape.class);
            var output = buildStruct(
                    operation.outputBuilder(),
                    operation.outputSchema(),
                    MinimalInput.forStructure(MODEL, outputShape));
            return new ServerCase(
                    id,
                    protocol,
                    request.operation().getId().getName(),
                    ServerCase.Source.REQUEST,
                    operation,
                    input,
                    output,
                    ServerCase.NO_FIXTURE,
                    fingerprint(request.operation(),
                            ServerCase.Source.REQUEST,
                            utf8(Node.printJson(request.testCase().getParams())),
                            utf8(Node.printJson(MinimalInput.forStructure(MODEL, outputShape)))));
        }
        var response = RESPONSES.get(id);
        if (response != null) {
            var operation = resolveOperation(response.operation());
            var input = buildStruct(
                    operation.inputBuilder(),
                    operation.inputSchema(),
                    MinimalInput.forOperation(MODEL, response.operation()));
            byte[] body = WireBodyNormalizer.wireBody(
                    response.testCase(),
                    operation.outputSchema(),
                    protocol.contentType(),
                    protocol.emptyResponseBody());
            var fixture = fixtureResponse(response.testCase(), body, protocol.contentType());
            var output = replayable(operation, client.decode(response.operation().getId().getName(), input, fixture));
            requireWorkload(id, operation, output);
            return new ServerCase(
                    id,
                    protocol,
                    response.operation().getId().getName(),
                    ServerCase.Source.RESPONSE,
                    operation,
                    input,
                    output,
                    body.length,
                    fingerprint(response.operation(),
                            ServerCase.Source.RESPONSE,
                            utf8(Integer.toString(fixture.status())),
                            utf8(sortedHeaders(fixture)),
                            body,
                            utf8(Node.printJson(MinimalInput.forOperation(MODEL, response.operation())))));
        }
        throw new IllegalArgumentException(
                "No @httpRequestTests or @httpResponseTests case with id '" + id + "' is tagged " + TAG);
    }

    /**
     * Compares two structures member by member. Streaming members compare by content, since a stream has no
     * equals; a missing top-level map or list equals an empty one; everything else uses the generated equals.
     *
     * @return the first member that differs with both values, or null if the structures are equal
     */
    static String firstDifference(SerializableStruct expected, SerializableStruct actual) {
        if (actual == null) {
            return "(the whole value is missing)";
        }
        for (Schema member : expected.schema().members()) {
            Object a = expected.getMemberValue(member);
            Object b = actual.getMemberValue(member);
            boolean same;
            if (a instanceof DataStream || b instanceof DataStream) {
                same = Arrays.equals(streamBytes(a), streamBytes(b));
            } else {
                same = Objects.equals(emptyAsNull(a), emptyAsNull(b));
            }
            if (!same) {
                return member.memberName() + " (expected " + preview(a) + ", got " + preview(b) + ")";
            }
        }
        return null;
    }

    /** An absent map or list and an empty one are the same value on the wire, such as prefix headers. */
    private static Object emptyAsNull(Object value) {
        if (value instanceof Map<?, ?> map && map.isEmpty()) {
            return null;
        }
        if (value instanceof Collection<?> collection && collection.isEmpty()) {
            return null;
        }
        return value;
    }

    private static String preview(Object value) {
        String text = value instanceof DataStream stream
                ? "a stream of " + CaseClient.bytes(stream).length + " bytes"
                : String.valueOf(value);
        return text.length() > 200 ? text.substring(0, 200) + "..." : text;
    }

    private static byte[] streamBytes(Object value) {
        return value instanceof DataStream stream ? CaseClient.bytes(stream) : new byte[0];
    }

    private static RawResponse fixtureResponse(HttpResponseTestCase testCase, byte[] body, String defaultContentType) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("content-type", defaultContentType);
        headers.put("content-length", Integer.toString(body.length));
        for (var entry : testCase.getHeaders().entrySet()) {
            String name = entry.getKey().toLowerCase(Locale.ROOT);
            if (!name.equals("content-length")) {
                headers.put(name, entry.getValue());
            }
        }
        return new RawResponse(testCase.getCode(), List.copyOf(headers.entrySet()), body);
    }

    /** Replaces decoded streams with in-memory streams that handlers can read repeatedly from any thread. */
    private static SerializableStruct replayable(
            ApiOperation<SerializableStruct, SerializableStruct> operation,
            SerializableStruct output
    ) {
        ShapeBuilder<SerializableStruct> builder = operation.outputBuilder();
        for (Schema member : operation.outputSchema().members()) {
            Object value = output.getMemberValue(member);
            if (value instanceof DataStream stream) {
                value = DataStream.ofBytes(CaseClient.bytes(stream), stream.contentType());
            }
            if (value != null) {
                builder.setMemberValue(member, value);
            }
        }
        return builder.build();
    }

    private static final List<String> WORKLOAD_MEMBERS =
            List.of("Item", "MetricDataResults", "CopyObjectResult", "Body");

    /**
     * Checks workload members independently of the checked call. That call uses the same decoder on both sides,
     * so it can miss content that the decoder drops.
     */
    static void requireWorkload(
            String id,
            ApiOperation<SerializableStruct, SerializableStruct> operation,
            SerializableStruct output
    ) {
        if (id.endsWith("_Baseline") || id.endsWith("_Example")) {
            return;
        }
        for (String name : WORKLOAD_MEMBERS) {
            Schema member = operation.outputSchema().member(name);
            if (member != null && isEmpty(output.getMemberValue(member))) {
                throw new IllegalStateException(id + ": the response fixture decoded but output member '" + name
                        + "' is missing or empty; the fixture does not carry the benchmark's expected workload.");
            }
        }
    }

    private static boolean isEmpty(Object value) {
        if (value == null) {
            return true;
        }
        if (value instanceof Map<?, ?> map) {
            return map.isEmpty();
        }
        if (value instanceof Collection<?> collection) {
            return collection.isEmpty();
        }
        if (value instanceof ByteBuffer buffer) {
            return !buffer.hasRemaining();
        }
        if (value instanceof DataStream stream) {
            return CaseClient.bytes(stream).length == 0;
        }
        return false;
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    /** The fixture's headers as sorted lines, so their order in the model does not change the fingerprint. */
    private static String sortedHeaders(RawResponse fixture) {
        List<String> lines = new ArrayList<>();
        for (var header : fixture.headers()) {
            lines.add(header.getKey().toLowerCase(Locale.ROOT) + ": " + header.getValue());
        }
        Collections.sort(lines);
        return String.join("\n", lines);
    }

    /** Length-prefixes workload parts so moving bytes between parts changes the fingerprint. */
    static String fingerprint(OperationShape operation, ServerCase.Source source, byte[]... parts) {
        try {
            var md = MessageDigest.getInstance("SHA-256");
            List<byte[]> all = new ArrayList<>();
            all.add(utf8(operation.getId().toString()));
            all.add(utf8(source.label()));
            all.add(utf8(operation.getTrait(HttpTrait.class)
                    .map(http -> http.getMethod() + " " + http.getUri() + " " + http.getCode())
                    .orElse("")));
            all.addAll(Arrays.asList(parts));
            for (byte[] part : all) {
                md.update(ByteBuffer.allocate(4).putInt(part.length).array());
                md.update(part);
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static ApiOperation<SerializableStruct, SerializableStruct> resolveOperation(OperationShape operation) {
        String fqcn = ServerProtocol.generatedPackage() + ".model." + operation.getId().getName();
        try {
            Method instance = Class.forName(fqcn).getMethod("instance");
            return (ApiOperation<SerializableStruct, SerializableStruct>) instance.invoke(null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Failed to resolve generated ApiOperation " + fqcn, e);
        }
    }

    private static SerializableStruct buildStruct(
            ShapeBuilder<SerializableStruct> builder,
            Schema schema,
            Node params
    ) {
        Node effective = params == null ? Node.objectNode() : params;
        new ProtocolTestDocument(effective, null).deserializeInto(builder);
        // Decode only @httpPayload blobs from base64. Structured blobs retain protocol-test UTF-8 encoding.
        Schema payload = blobPayloadMember(schema);
        if (payload != null && effective.isObjectNode()) {
            effective.expectObjectNode().getStringMember(payload.memberName()).ifPresent(value -> {
                byte[] decoded = Base64.getMimeDecoder().decode(value.getValue());
                builder.setMemberValue(payload,
                        isStreaming(payload) ? DataStream.ofBytes(decoded) : ByteBuffer.wrap(decoded));
            });
        }
        return builder.build();
    }

    private static Schema blobPayloadMember(Schema struct) {
        for (Schema member : struct.members()) {
            if (member.hasTrait(TraitKey.HTTP_PAYLOAD_TRAIT) && member.type() == ShapeType.BLOB) {
                return member;
            }
        }
        return null;
    }

    private static boolean isStreaming(Schema member) {
        return member.hasTrait(TraitKey.STREAMING_TRAIT) || member.memberTarget().hasTrait(TraitKey.STREAMING_TRAIT);
    }

    private static Map<String, RequestEntry> indexRequests() {
        Map<String, RequestEntry> result = new LinkedHashMap<>();
        for (OperationShape op : MODEL.getOperationShapes()) {
            op.getTrait(HttpRequestTestsTrait.class).ifPresent(trait -> {
                for (HttpRequestTestCase tc : trait.getTestCases()) {
                    if (hasBenchmarkTag(tc)) {
                        result.put(tc.getId(), new RequestEntry(op, tc));
                    }
                }
            });
        }
        return result;
    }

    private static Map<String, ResponseEntry> indexResponses() {
        Map<String, ResponseEntry> result = new LinkedHashMap<>();
        for (OperationShape op : MODEL.getOperationShapes()) {
            op.getTrait(HttpResponseTestsTrait.class).ifPresent(trait -> {
                for (HttpResponseTestCase tc : trait.getTestCases()) {
                    if (hasBenchmarkTag(tc)) {
                        result.put(tc.getId(), new ResponseEntry(op, tc));
                    }
                }
            });
        }
        return result;
    }

    private static boolean hasBenchmarkTag(HttpMessageTestCase tc) {
        return tc.getTags().contains(TAG);
    }

    private static List<String> loadCanonical() {
        List<String> ids = new ArrayList<>();
        try (InputStream in = ServerCases.class.getResourceAsStream(CANONICAL_RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("Missing resource " + CANONICAL_RESOURCE);
            }
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                String id = line.strip();
                if (id.isEmpty() || id.startsWith("#")) {
                    continue;
                }
                if (!REQUESTS.containsKey(id) && !RESPONSES.containsKey(id)) {
                    throw new IllegalStateException("Canonical benchmark '" + id + "' is not a " + TAG
                            + "-tagged test case in the model");
                }
                ids.add(id);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return List.copyOf(ids);
    }

    record RequestEntry(OperationShape operation, HttpRequestTestCase testCase) {}

    record ResponseEntry(OperationShape operation, HttpResponseTestCase testCase) {}
}
