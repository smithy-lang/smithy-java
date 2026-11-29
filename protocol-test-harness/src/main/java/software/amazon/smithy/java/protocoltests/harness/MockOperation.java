/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.protocoltests.harness;

import java.util.concurrent.atomic.AtomicReference;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.server.OperationHandler;
import software.amazon.smithy.java.server.RequestContext;

final class MockOperation implements OperationHandler<SerializableStruct, SerializableStruct> {

    private final AtomicReference<Object> request = new AtomicReference<>();
    private final AtomicReference<Object> response = new AtomicReference<>();
    private final AtomicReference<RuntimeException> error = new AtomicReference<>();

    @Override
    public SerializableStruct handle(SerializableStruct input, RequestContext context) {
        request.set(input);
        RuntimeException exception = this.error.get();
        if (exception != null) {
            throw exception;
        }
        return (SerializableStruct) response.get();
    }

    public void setResponse(Object response) {
        this.response.set(response);
    }

    public void setError(Throwable error) {
        this.error.set(error instanceof RuntimeException e ? e : new RuntimeException(error));
    }

    @SuppressWarnings("unchecked")
    public <T> T getRequest() {
        return (T) request.get();
    }

    public void reset() {
        request.set(null);
        response.set(null);
        error.set(null);
    }
}
