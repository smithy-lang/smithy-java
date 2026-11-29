/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import software.amazon.smithy.java.aws.client.awsjson.AwsJson1Protocol;
import software.amazon.smithy.java.aws.client.awsquery.AwsQueryClientProtocol;
import software.amazon.smithy.java.aws.client.restjson.RestJsonClientProtocol;
import software.amazon.smithy.java.client.core.ClientProtocol;
import software.amazon.smithy.java.client.core.ClientTransport;
import software.amazon.smithy.java.client.core.MessageExchange;
import software.amazon.smithy.java.client.http.HttpMessageExchange;
import software.amazon.smithy.java.client.rpcv2.RpcV2CborProtocol;
import software.amazon.smithy.java.context.Context;
import software.amazon.smithy.java.core.Version;
import software.amazon.smithy.java.core.schema.Schema;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.http.api.HttpResponse;
import software.amazon.smithy.model.node.ArrayNode;
import software.amazon.smithy.model.node.Node;
import software.amazon.smithy.model.node.ObjectNode;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * Writes an HTTP/1.1 request for every canonical benchmark case of the protocols the multi-protocol service
 * carries, so a server benchmark outside this repository can replay the same requests. Method, target, header
 * names and values, and body are what the generated client produced. Header order, header-name case and the Host
 * line are {@link software.amazon.smithy.java.benchmarks.Http1RequestBytes}'s, which is not the wire form of
 * smithy-java's HTTP client. The client is the one generated for the multi-protocol {@code ServerDataPlane} service, told which
 * protocol to speak; no request leaves the process.
 *
 * <p>Output directory:
 * <ul>
 *   <li>{@code <case id>.http}: the complete request, head and body, to be replayed as it is.</li>
 *   <li>{@code manifest.json}: per case, the protocol, operation, source, method, target, headers, body size and
 *       digests, and for response cases the minimal input that was sent.</li>
 * </ul>
 *
 * <p>The output is the same on every run: fixed credentials, signing time and endpoint host. The only bytes that
 * are not what the client produced are the operating-system and Java versions in {@code user-agent}, which are
 * replaced by fixed values. That header is not signed.
 */
public final class RequestExport {

    static final String FORMAT = "smithy-java/benchmark-requests/1";
    static final String ENDPOINT = "http://benchmark.test";
    static final Instant SIGNING_TIME = Instant.parse("2025-01-01T00:00:00Z");
    static final String MANIFEST = "manifest.json";

    private static final String SERVICE_VERSION = "1999-12-31";

    /** Canonical protocols the multi-protocol service does not carry, with the reason. Their cases are not exported. */
    static final Map<String, String> EXCLUDED_PROTOCOLS = Map.of(
            "restXml",
            "dropped from ServerDataPlane: the restXml requests of these cases have no XML body and are "
                    + "byte-identical to the restJson1 requests for the same operations, so a server cannot tell the "
                    + "two protocols apart on one service");
    private static final Pattern USER_AGENT_HOST_DETAILS = Pattern.compile(" os/\\S+ lang/java#\\S+");
    private static final String FIXED_HOST_DETAILS = " os/other#0 lang/java#0";

    private RequestExport() {}

    public static void main(String[] args) throws IOException {
        if (args.length != 1) {
            System.err.println("Usage: RequestExport <output directory>");
            System.exit(2);
            return;
        }
        Path directory = Path.of(args[0]);
        int count = export(directory);
        System.out.println("Wrote " + count + " requests and " + MANIFEST + " to " + directory.toAbsolutePath());
    }

    static int export(Path directory) throws IOException {
        Files.createDirectories(directory);
        var transport = new CapturingTransport();
        Clock clock = Clock.fixed(SIGNING_TIME, ZoneOffset.UTC);
        Schema service = ServerDataPlaneService.create(new CurrentCase()).schema();
        Map<String, Object> clients = new LinkedHashMap<>();
        List<Node> cases = new ArrayList<>();
        int excluded = 0;
        try {
            for (String id : ServerCases.allCanonicalIds()) {
                ServerCases.RequestSide side = ServerCases.requestSide(id);
                if (EXCLUDED_PROTOCOLS.containsKey(side.protocolId())) {
                    excluded++;
                    continue;
                }
                Object client = clients.computeIfAbsent(
                        side.protocolId(),
                        protocolId -> ServerProtocol
                                .newClient(clientProtocol(protocolId, service), transport, ENDPOINT, clock));
                transport.captured = null;
                try {
                    CaseClient.invoke(client, side.operationName(), side.input());
                } catch (RuntimeException e) {
                    // Expected: the transport stops the call after capturing. Anything else is checked by take().
                    if (transport.captured == null) {
                        throw new IllegalStateException("Could not capture the request of " + id, e);
                    }
                }
                Captured captured = normalize(transport.take());
                Files.write(directory.resolve(id + ".http"), captured.wire());
                cases.add(describe(side, captured));
            }
        } finally {
            for (Object client : clients.values()) {
                CaseClient.closeClient(client);
            }
        }
        var manifest = Node.objectNodeBuilder()
                .withMember("format", FORMAT)
                .withMember("sdk", "smithy-java")
                .withMember("sdk_version", Version.VERSION)
                .withMember("service", service.id().toString())
                .withMember("endpoint", ENDPOINT)
                .withMember("signing_time_utc", SIGNING_TIME.toString())
                .withMember("region", ServerProtocol.REGION)
                .withMember("access_key_id", "AKIDEXAMPLE")
                .withMember("normalized",
                        "method, target, header names and values, and body are what the generated client "
                                + "produced, except that the user-agent os and lang versions are replaced by '"
                                + FIXED_HOST_DETAILS.strip() + "'. Header order, header-name case and the Host "
                                + "line are the benchmark's serializer's, not the wire form of smithy-java's HTTP "
                                + "client: the client writes Content-Length first and capitalised, then Host, then "
                                + "the other headers alphabetically, and sends Content-Length: 0 on a request "
                                + "without a body")
                .withMember("case_count", cases.size())
                .withMember("excluded_protocols", ObjectNode.fromStringMap(EXCLUDED_PROTOCOLS))
                .withMember("excluded_case_count", excluded)
                .withMember("cases", ArrayNode.fromNodes(cases))
                .build();
        Files.writeString(directory.resolve(MANIFEST), Node.prettyPrintJson(manifest) + "\n", StandardCharsets.UTF_8);
        return cases.size();
    }

    static ClientProtocol<?, ?> clientProtocol(String protocolId, Schema service) {
        ShapeId id = service.id();
        return switch (protocolId) {
            case "rpcv2Cbor" -> new RpcV2CborProtocol(id);
            case "restJson1" -> new RestJsonClientProtocol(id);
            case "awsJson1_0" -> new AwsJson1Protocol(id);
            case "awsQuery" -> new AwsQueryClientProtocol(id, SERVICE_VERSION);
            default -> throw new IllegalArgumentException("No client protocol for '" + protocolId + "'");
        };
    }

    private static ObjectNode describe(ServerCases.RequestSide side, Captured captured) {
        List<Node> headers = new ArrayList<>();
        String head = new String(captured.wire(), 0, captured.headLength(), StandardCharsets.ISO_8859_1);
        String[] lines = head.split("\r\n");
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            headers.add(ArrayNode.fromStrings(lines[i].substring(0, colon), lines[i].substring(colon + 1).strip()));
        }
        int bodyLength = captured.wire().length - captured.headLength();
        var builder = Node.objectNodeBuilder()
                .withMember("id", side.id())
                .withMember("protocol", side.protocolId())
                .withMember("operation", side.operationName())
                .withMember("source", side.source().label())
                .withMember("file", side.id() + ".http")
                .withMember("method", captured.method())
                .withMember("target", captured.target())
                .withMember("headers", ArrayNode.fromNodes(headers))
                .withMember("request_bytes", captured.wire().length)
                .withMember("request_sha256", sha256(captured.wire(), 0, captured.wire().length))
                .withMember("body_bytes", bodyLength)
                .withMember("body_sha256", sha256(captured.wire(), captured.headLength(), bodyLength));
        if (side.minimalInput() != null) {
            builder.withMember("minimal_input", side.minimalInput());
        }
        return builder.build();
    }

    static Captured normalize(Captured captured) {
        String head = new String(captured.wire(), 0, captured.headLength(), StandardCharsets.ISO_8859_1);
        String fixed = USER_AGENT_HOST_DETAILS.matcher(head).replaceAll(FIXED_HOST_DETAILS);
        byte[] headBytes = fixed.getBytes(StandardCharsets.ISO_8859_1);
        int bodyLength = captured.wire().length - captured.headLength();
        byte[] wire = Arrays.copyOf(headBytes, headBytes.length + bodyLength);
        System.arraycopy(captured.wire(), captured.headLength(), wire, headBytes.length, bodyLength);
        return new Captured(captured.method(), captured.target(), wire, headBytes.length);
    }

    private static String sha256(byte[] bytes, int offset, int length) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update(bytes, offset, length);
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** One captured request: the wire bytes and where the head ends (just past the blank line). */
    record Captured(String method, String target, byte[] wire, int headLength) {}

    /** Captures request bytes without network I/O. The error response ends the client call. */
    private static final class CapturingTransport implements ClientTransport<HttpRequest, HttpResponse> {
        private Captured captured;

        Captured take() {
            if (captured == null) {
                throw new IllegalStateException("The client did not send a request");
            }
            return captured;
        }

        @Override
        public MessageExchange<HttpRequest, HttpResponse> messageExchange() {
            return HttpMessageExchange.INSTANCE;
        }

        @Override
        public HttpResponse send(Context context, HttpRequest request) {
            byte[] body = Http1RequestBytes.bytes(request.body());
            byte[] wire = Http1RequestBytes.of(request);
            captured = new Captured(
                    request.method(),
                    Http1RequestBytes.target(request.uri()),
                    wire,
                    wire.length - body.length);
            throw new RequestCaptured();
        }
    }

    private static final class RequestCaptured extends RuntimeException {
        RequestCaptured() {
            super("request captured", null, false, false);
        }
    }
}
