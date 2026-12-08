/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.api;

import java.util.Objects;
import software.amazon.smithy.java.io.datastream.DataStream;
import software.amazon.smithy.java.io.uri.SmithyUri;

final class ModifiableHttpRequestImpl implements ModifiableHttpRequest {

    private SmithyUri uri;
    private String method;
    private HttpVersion httpVersion = HttpVersion.HTTP_1_1;
    private ModifiableHttpHeaders headers = new ArrayHttpHeaders();
    private DataStream body = DataStream.ofEmpty();
    // True once a body was explicitly set, so setHeaders only adds body-derived headers when there is a body.
    private boolean bodySet;

    ModifiableHttpRequestImpl() {}

    ModifiableHttpRequestImpl(ModifiableHttpRequestImpl copy) {
        this.httpVersion = copy.httpVersion;
        this.method = copy.method;
        this.uri = copy.uri;
        this.headers = copy.headers.copy();
        this.body = copy.body;
        this.bodySet = copy.bodySet;
    }

    @Override
    public String method() {
        return method;
    }

    @Override
    public ModifiableHttpRequest setMethod(String method) {
        this.method = Objects.requireNonNull(method);
        return this;
    }

    @Override
    public SmithyUri uri() {
        return uri;
    }

    @Override
    public ModifiableHttpRequest setUri(SmithyUri uri) {
        this.uri = Objects.requireNonNull(uri);
        return this;
    }

    @Override
    public HttpVersion httpVersion() {
        return httpVersion;
    }

    @Override
    public ModifiableHttpRequest setHttpVersion(HttpVersion httpVersion) {
        this.httpVersion = Objects.requireNonNull(httpVersion);
        return this;
    }

    @Override
    public ModifiableHttpHeaders headers() {
        return headers;
    }

    @Override
    public ModifiableHttpRequest setHeaders(ModifiableHttpHeaders headers) {
        this.headers = Objects.requireNonNull(headers);
        // Keep body-derived headers regardless of whether setBody was called before or after setHeaders.
        if (bodySet) {
            ModifiableHttpResponseImpl.addBodyHeaders(body, headers);
        }
        return this;
    }

    @Override
    public DataStream body() {
        return body;
    }

    @Override
    public ModifiableHttpRequest setBody(DataStream body) {
        if (body == null) {
            this.body = DataStream.ofEmpty();
            this.bodySet = false;
        } else {
            this.body = body;
            this.bodySet = true;
            ModifiableHttpResponseImpl.addBodyHeaders(body, headers);
        }
        return this;
    }

    @Override
    public HttpRequest toUnmodifiable() {
        return new HttpRequestImpl(this);
    }

    @Override
    public ModifiableHttpRequest toModifiableCopy() {
        return new ModifiableHttpRequestImpl(this);
    }

    @Override
    public String toString() {
        return "SmithyModifiableHttpRequestImpl{"
                + "uri=" + uri
                + ", method='" + method + '\''
                + ", httpVersion=" + httpVersion
                + ", headers=" + headers
                + ", body=" + body + '}';
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (o == null || getClass() != o.getClass()) {
            return false;
        }
        ModifiableHttpRequestImpl that = (ModifiableHttpRequestImpl) o;
        return uri.equals(that.uri)
                && method.equals(that.method)
                && httpVersion == that.httpVersion
                && headers.equals(that.headers)
                && body.equals(that.body);
    }

    @Override
    public int hashCode() {
        return Objects.hash(uri, method, httpVersion, headers, body);
    }
}
