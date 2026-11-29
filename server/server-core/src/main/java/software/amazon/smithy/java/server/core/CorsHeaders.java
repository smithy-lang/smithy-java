/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import static software.amazon.smithy.java.core.schema.TraitKey.CORS_TRAIT;

import software.amazon.smithy.java.http.api.HeaderName;

/**
 * Adds CORS response headers for services that carry the {@code @cors} trait.
 */
final class CorsHeaders {

    private static final HeaderName ACCESS_CONTROL_ALLOW_METHODS = HeaderName.of("access-control-allow-methods");
    private static final HeaderName ACCESS_CONTROL_ALLOW_HEADERS = HeaderName.of("access-control-allow-headers");
    private static final HeaderName ACCESS_CONTROL_MAX_AGE = HeaderName.of("access-control-max-age");
    private static final String ALLOWED_HEADERS =
            "*,Access-Control-Allow-Headers,Access-Control-Allow-Methods,Access-Control-Allow-Origin,"
                    + "Amz-Sdk-Invocation-Id,Amz-Sdk-Request,Authorization,Content-Length,Content-Type,"
                    + "X-Amz-User-Agent,X-Amzn-Trace-Id";

    private CorsHeaders() {}

    /** Called only for plans whose service has the trait. */
    static void apply(ServerCall call) {
        String requestOrigin = call.headers().firstValue(HeaderName.ORIGIN);
        if (requestOrigin == null) {
            return;
        }
        var trait = call.plan.service().schema().getTrait(CORS_TRAIT);
        if (trait == null || !isOriginAllowed(trait.getOrigin(), requestOrigin)) {
            return;
        }
        ServerPipeline.addResponseHeader(call, ACCESS_CONTROL_ALLOW_METHODS, "GET, POST, PUT, DELETE, OPTIONS");
        ServerPipeline.addResponseHeader(call, ACCESS_CONTROL_ALLOW_HEADERS, ALLOWED_HEADERS);
        ServerPipeline.addResponseHeader(call, ACCESS_CONTROL_MAX_AGE, "600");
        ServerPipeline.addResponseHeader(call, HeaderName.ACCESS_CONTROL_ALLOW_ORIGIN, requestOrigin);
    }

    static boolean isOriginAllowed(String configuredOrigin, String requestOrigin) {
        if (configuredOrigin == null || requestOrigin == null) {
            return false;
        }
        if (configuredOrigin.equals("*")) {
            return true;
        }
        for (var origin : configuredOrigin.split(",")) {
            if (origin.trim().equalsIgnoreCase(requestOrigin)) {
                return true;
            }
        }
        return false;
    }
}
