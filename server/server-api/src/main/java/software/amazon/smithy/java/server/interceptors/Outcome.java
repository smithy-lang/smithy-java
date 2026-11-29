/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.interceptors;

import java.util.Objects;
import software.amazon.smithy.java.core.schema.SerializableStruct;

/**
 * The result of handling a request: an output or an error.
 *
 * <p>{@code modifyBeforeSerialization} returns an outcome. Returning {@link Success} from a failed request
 * recovers it; returning {@link Failure} replaces the output or the error.
 */
public sealed interface Outcome<O extends SerializableStruct> {

    record Success<O extends SerializableStruct>(O output) implements Outcome<O> {
        public Success {
            Objects.requireNonNull(output, "output");
        }
    }

    record Failure<O extends SerializableStruct>(Throwable error) implements Outcome<O> {
        public Failure {
            Objects.requireNonNull(error, "error");
        }
    }

    static <O extends SerializableStruct> Outcome<O> success(O output) {
        return new Success<>(output);
    }

    static <O extends SerializableStruct> Outcome<O> failure(Throwable error) {
        return new Failure<>(error);
    }

    default boolean isSuccess() {
        return this instanceof Success<O>;
    }

    /** @return the output, or null for a failure. */
    default O output() {
        return this instanceof Success<O> s ? s.output : null;
    }

    /** @return the error, or null for a success. */
    default Throwable error() {
        return this instanceof Failure<O> f ? f.error : null;
    }
}
