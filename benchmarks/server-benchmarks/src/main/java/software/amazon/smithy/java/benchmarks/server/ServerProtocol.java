/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server;

import java.time.Clock;
import software.amazon.smithy.java.auth.api.identity.IdentityResolver;
import software.amazon.smithy.java.auth.api.identity.IdentityResult;
import software.amazon.smithy.java.aws.auth.api.identity.AwsCredentialsIdentity;
import software.amazon.smithy.java.aws.client.auth.scheme.sigv4.SigV4Settings;
import software.amazon.smithy.java.aws.client.core.settings.RegionSetting;
import software.amazon.smithy.java.aws.client.restjson.RestJsonClientProtocol;
import software.amazon.smithy.java.benchmarks.server.generated.dataplane.client.ServerDataPlaneClient;
import software.amazon.smithy.java.benchmarks.server.generated.dataplane.service.ServerDataPlane;
import software.amazon.smithy.java.client.core.ClientProtocol;
import software.amazon.smithy.java.client.core.ClientTransport;
import software.amazon.smithy.java.client.rpcv2.RpcV2CborProtocol;
import software.amazon.smithy.java.context.Context;

/**
 * The protocols that have a smithy-java server implementation and benchmark cases.
 *
 * <p>All of them are served by one service, {@code ServerDataPlane}, which carries every protocol trait: one
 * server, one handler table, the protocol chosen per request. The generated client is the same class for every
 * protocol and is told which protocol to speak.
 */
enum ServerProtocol {
    RPC_V2_CBOR("rpcv2Cbor", "RpcV2Cbor", "application/cbor", new byte[] {(byte) 0xa0}),
    REST_JSON_1("restJson1", "RestJson1", "application/json", new byte[] {'{', '}'});

    static final String REGION = "us-east-1";
    private static final String GENERATED_PACKAGE = "software.amazon.smithy.java.benchmarks.server.generated.dataplane";

    private static final AwsCredentialsIdentity CREDENTIALS = AwsCredentialsIdentity.create(
            "AKIDEXAMPLE",
            "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY");

    /** Registers AwsCredentialsIdentity so SigV4 can resolve the credentials. */
    private static final IdentityResolver<AwsCredentialsIdentity> STATIC_CREDENTIALS = new IdentityResolver<>() {
        private final IdentityResult<AwsCredentialsIdentity> result = IdentityResult.of(CREDENTIALS);

        @Override
        public IdentityResult<AwsCredentialsIdentity> resolveIdentity(Context requestProperties) {
            return result;
        }

        @Override
        public Class<AwsCredentialsIdentity> identityType() {
            return AwsCredentialsIdentity.class;
        }
    };

    private final String idPrefix;
    private final String summaryName;
    private final String contentType;
    private final byte[] emptyResponseBody;

    ServerProtocol(
            String idPrefix,
            String summaryName,
            String contentType,
            byte[] emptyResponseBody
    ) {
        this.idPrefix = idPrefix;
        this.summaryName = summaryName;
        this.contentType = contentType;
        this.emptyResponseBody = emptyResponseBody;
    }

    /** The protocol's default body media type, used when a response fixture declares none. */
    String contentType() {
        return contentType;
    }

    /** The body a response fixture without one stands for. */
    byte[] emptyResponseBody() {
        return emptyResponseBody.clone();
    }

    String idPrefix() {
        return idPrefix;
    }

    String summaryName() {
        return summaryName;
    }

    static String generatedPackage() {
        return GENERATED_PACKAGE;
    }

    Object newClient(ClientTransport<?, ?> transport, String endpoint) {
        ClientProtocol<?, ?> protocol = switch (this) {
            case RPC_V2_CBOR -> new RpcV2CborProtocol(ServerDataPlane.$ID);
            case REST_JSON_1 -> new RestJsonClientProtocol(ServerDataPlane.$ID);
        };
        return newClient(protocol, transport, endpoint, null);
    }

    /** The generated client speaking any client protocol, signing with the given clock when it is not null. */
    static Object newClient(
            ClientProtocol<?, ?> protocol,
            ClientTransport<?, ?> transport,
            String endpoint,
            Clock signingClock
    ) {
        var builder = ServerDataPlaneClient.builder()
                .protocol(protocol)
                .transport(transport)
                .endpoint(endpoint)
                .putConfig(RegionSetting.REGION, REGION)
                .addIdentityResolver(STATIC_CREDENTIALS);
        if (signingClock != null) {
            builder.putConfig(SigV4Settings.CLOCK, signingClock);
        }
        return builder.build();
    }

    static Class<?> clientInterface() {
        return ServerDataPlaneClient.class;
    }

    /** The protocol a benchmark id belongs to, or null when no server implementation covers it. */
    static ServerProtocol forBenchmarkId(String id) {
        for (var protocol : values()) {
            if (id.startsWith(protocol.idPrefix + "_")) {
                return protocol;
            }
        }
        return null;
    }

    static ServerProtocol parse(String name) {
        for (var protocol : values()) {
            if (protocol.idPrefix.equalsIgnoreCase(name)
                    || protocol.summaryName.equalsIgnoreCase(name)
                    || protocol.name().equalsIgnoreCase(name)) {
                return protocol;
            }
        }
        throw new IllegalArgumentException("Unknown protocol '" + name + "'. Expected one of: " + names());
    }

    static String names() {
        var sb = new StringBuilder();
        for (var protocol : values()) {
            if (!sb.isEmpty()) {
                sb.append(", ");
            }
            sb.append(protocol.idPrefix);
        }
        return sb.toString();
    }
}
