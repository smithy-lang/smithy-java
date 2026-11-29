/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.interceptors;

import software.amazon.smithy.java.core.schema.SerializableStruct;

/**
 * The rest of the call inside {@code interceptCall}: the remaining interceptors and then the handler.
 *
 * <p>It may be called at most once.
 */
@FunctionalInterface
public interface NextCall<I extends SerializableStruct, O extends SerializableStruct> {
    /**
     * @param input the input to pass on
     * @return the output
     * @throws IllegalStateException if called a second time
     */
    O proceed(I input);
}
