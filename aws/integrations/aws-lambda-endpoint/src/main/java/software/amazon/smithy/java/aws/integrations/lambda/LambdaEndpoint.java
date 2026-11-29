/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.aws.integrations.lambda;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestHandler;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import software.amazon.smithy.java.http.api.HttpHeaders;
import software.amazon.smithy.java.http.api.HttpRequest;
import software.amazon.smithy.java.http.api.HttpResponse;
import software.amazon.smithy.java.http.api.ModifiableHttpHeaders;
import software.amazon.smithy.java.io.ByteBufferUtils;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.io.uri.SmithyUri;
import software.amazon.smithy.java.io.uri.URLEncoding;
import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.Service;
import software.amazon.smithy.java.server.core.InProcessExchange;
import software.amazon.smithy.java.server.core.ServerPipeline;
import software.amazon.smithy.utils.SmithyUnstableApi;

/**
 * Represents a Smithy-based AWS Lambda request handler that is constructed using a service object.
 * <br>
 * The endpoint is responsible for processing a request object into the form which the service expects, and then
 * processing the output from the service into a response object.
 * <br>
 * It should not be constructed directly, except by the Lambda runtime and/or for testing purposes.
 */
@SmithyUnstableApi
public final class LambdaEndpoint implements RequestHandler<ProxyRequest, ProxyResponse> {

    private static final ServerPipeline PIPELINE;

    static {
        List<Service> services = ServiceLoader.load(SmithyServiceProvider.class)
                .stream()
                .map(s -> s.get().get())
                .toList();
        if (services.isEmpty()) {
            throw new IllegalStateException("At least one service must be provided.");
        }
        // TODO: Add some kind of configuration object
        var builder = Server.builder();
        services.forEach(builder::addService);
        // Requests are authenticated in front of the function (for example by API Gateway), not by the endpoint.
        PIPELINE = ServerPipeline.create(builder.disableAuthentication().toConfig());
    }

    public LambdaEndpoint() {}

    @Override
    public ProxyResponse handleRequest(ProxyRequest proxyRequest, Context context) {
        // Failures of the request, including modeled errors, are rendered as responses by the pipeline.
        HttpResponse response = InProcessExchange.call(PIPELINE, getRequest(proxyRequest));
        return getResponse(response, proxyRequest.getIsBase64Encoded());
    }

    private static HttpRequest getRequest(ProxyRequest proxyRequest) {
        String method = proxyRequest.getHttpMethod();
        String encodedPath = URLEncoding.encodeUnreserved(proxyRequest.getPath(), true);
        ModifiableHttpHeaders headers = HttpHeaders.ofModifiable();
        if (proxyRequest.getMultiValueHeaders() != null && !proxyRequest.getMultiValueHeaders().isEmpty()) {
            // TODO: handle single-value headers?
            // -- APIGW puts the actual headers in both, but only the latest header per key
            headers.addHeaders(proxyRequest.getMultiValueHeaders());
        }
        String query = null;
        if (proxyRequest.getMultiValueQueryStringParameters() != null && !proxyRequest
                .getMultiValueQueryStringParameters()
                .isEmpty()) {
            // TODO: handle single-value params?
            // -- APIGW puts the actual params in both, but only the latest param per key
            Map<String, List<String>> params = proxyRequest.getMultiValueQueryStringParameters();
            StringBuilder encodedParams = new StringBuilder();
            for (Map.Entry<String, List<String>> entry : params.entrySet()) {
                for (String value : entry.getValue()) {
                    encodedParams.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8));
                    encodedParams.append('=');
                    encodedParams.append(URLEncoder.encode(value, StandardCharsets.UTF_8));
                    encodedParams.append('&');
                }
            }
            encodedParams.setLength(encodedParams.length() - 1);
            query = encodedParams.toString();
        }
        // TODO: handle stage?
        var request = HttpRequest.create()
                .setMethod(method)
                .setUri(SmithyUri.of(null, null, -1, encodedPath, query))
                .setHeaders(headers);
        if (proxyRequest.getBody() != null) {
            // TODO: handle content-type intelligently?
            String contentType = headers.firstValue("content-type");
            // TODO: handle base64 encoding
            byte[] bytes;
            if (proxyRequest.getIsBase64Encoded()) {
                bytes = Base64.getDecoder().decode(proxyRequest.getBody());
            } else {
                bytes = proxyRequest.getBody().getBytes(StandardCharsets.UTF_8);
            }
            request.setBody(DataStream.ofBytes(bytes, contentType));
        }
        return request;
    }

    private static ProxyResponse getResponse(HttpResponse httpResponse, boolean shouldBase64Encode) {
        ProxyResponse.Builder builder = ProxyResponse.builder()
                .multiValueHeaders(httpResponse.headers().map())
                .statusCode(httpResponse.statusCode());

        DataStream val = httpResponse.body();
        if (val != null) {
            var buf = val.asByteBuffer();
            // TODO: handle base64 encoding better
            if (shouldBase64Encode) {
                builder.isBase64Encoded(true);
                builder.body(ByteBufferUtils.base64Encode(buf));
            } else {
                builder.body(StandardCharsets.UTF_8.decode(buf).toString());
            }
        }

        return builder.build();
    }
}
