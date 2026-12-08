/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.api;

import java.util.Objects;
import software.amazon.smithy.java.io.datastream.DataStream;

final class ModifiableHttpResponseImpl implements ModifiableHttpResponse {

    private int statusCode = 200;
    private HttpVersion httpVersion = HttpVersion.HTTP_1_1;
    private ModifiableHttpHeaders headers = new ArrayHttpHeaders();
    private DataStream body = DataStream.ofEmpty();
    // True once a body was explicitly set, so setHeaders only adds body-derived headers when there is a body.
    private boolean bodySet;

    ModifiableHttpResponseImpl() {}

    ModifiableHttpResponseImpl(ModifiableHttpResponseImpl copy) {
        this.httpVersion = copy.httpVersion;
        this.statusCode = copy.statusCode;
        this.headers = copy.headers.copy();
        this.body = copy.body;
        this.bodySet = copy.bodySet;
    }

    @Override
    public ModifiableHttpResponse setStatusCode(int statusCode) {
        this.statusCode = statusCode;
        return this;
    }

    @Override
    public int statusCode() {
        return statusCode;
    }

    @Override
    public HttpVersion httpVersion() {
        return httpVersion;
    }

    @Override
    public ModifiableHttpResponse setHttpVersion(HttpVersion httpVersion) {
        this.httpVersion = Objects.requireNonNull(httpVersion);
        return this;
    }

    @Override
    public ModifiableHttpHeaders headers() {
        return headers;
    }

    @Override
    public ModifiableHttpResponse setHeaders(ModifiableHttpHeaders headers) {
        this.headers = Objects.requireNonNull(headers);
        // Keep body-derived headers regardless of whether setBody was called before or after setHeaders.
        if (bodySet) {
            addBodyHeaders(body, headers);
        }
        return this;
    }

    @Override
    public DataStream body() {
        return body;
    }

    @Override
    public ModifiableHttpResponse setBody(DataStream body) {
        if (body == null) {
            this.body = DataStream.ofEmpty();
            this.bodySet = false;
        } else {
            this.body = body;
            this.bodySet = true;
            addBodyHeaders(body, headers);
        }
        return this;
    }

    static void addBodyHeaders(DataStream body, ModifiableHttpHeaders headers) {
        var ct = body.contentType();
        if (ct != null && !headers.hasHeader(HeaderName.CONTENT_TYPE)) {
            headers.addHeaderTrusted(HeaderName.CONTENT_TYPE, ct);
        }
        if (body.hasKnownLength() && !headers.hasHeader(HeaderName.CONTENT_LENGTH)) {
            headers.addHeaderTrusted(HeaderName.CONTENT_LENGTH, Long.toString(body.contentLength()));
        }
    }

    @Override
    public HttpResponse toUnmodifiable() {
        return new HttpResponseImpl(this);
    }

    @Override
    public ModifiableHttpResponse toModifiableCopy() {
        return new ModifiableHttpResponseImpl(this);
    }

    @Override
    public String toString() {
        return "SmithyModifiableHttpResponseImpl{"
                + "body=" + body
                + ", statusCode=" + statusCode
                + ", httpVersion=" + httpVersion
                + ", headers=" + headers + '}';
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (o == null || getClass() != o.getClass()) {
            return false;
        }
        ModifiableHttpResponseImpl that = (ModifiableHttpResponseImpl) o;
        return statusCode == that.statusCode
                && httpVersion == that.httpVersion
                && headers.equals(that.headers)
                && body.equals(that.body);
    }

    @Override
    public int hashCode() {
        return Objects.hash(httpVersion, statusCode, headers, body);
    }
}
