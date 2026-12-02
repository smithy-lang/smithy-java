/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import software.amazon.smithy.java.core.error.ModeledException;
import software.amazon.smithy.java.core.schema.Schema;
import software.amazon.smithy.java.core.schema.SchemaIndex;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.serde.TypeRegistry;
import software.amazon.smithy.java.server.Operation;
import software.amazon.smithy.java.server.Service;
import software.amazon.smithy.java.server.interceptors.CompletionHook;
import software.amazon.smithy.java.server.interceptors.InputHook;
import software.amazon.smithy.java.server.interceptors.NextCall;
import software.amazon.smithy.java.server.interceptors.OperationRequestHook;
import software.amazon.smithy.java.server.interceptors.Outcome;
import software.amazon.smithy.java.server.interceptors.OutputHook;
import software.amazon.smithy.java.server.interceptors.RequestHook;
import software.amazon.smithy.java.server.interceptors.ResponseHook;
import software.amazon.smithy.java.server.interceptors.ServerInterceptor;
import software.amazon.smithy.model.shapes.ShapeId;

/** Services, protocols and interceptors for tests of how a pipeline is put together; nothing here serves. */
final class PipelineFixtures {

    static final ShapeId PROTOCOL_A = ShapeId.from("test.protocols#a");
    static final ShapeId PROTOCOL_B = ShapeId.from("test.protocols#b");

    private PipelineFixtures() {}

    /** A service with the named operations that enables both test protocols. */
    static final class MockService implements Service {
        private final List<Operation<?, ?>> operations = new ArrayList<>();
        private final Schema schema;

        MockService(String name, String... operationNames) {
            this.schema = Schema.createService(ShapeId.from("test.mock#" + name));
            for (var operation : operationNames) {
                operations.add(TestStructs.createMockOperation(operation, this));
            }
        }

        static MockService withOperations(String name, int count) {
            var names = new String[count];
            for (int i = 0; i < count; i++) {
                names[i] = "Operation" + i;
            }
            return new MockService(name, names);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <I extends SerializableStruct, O extends SerializableStruct> Operation<I, O> getOperation(String name) {
            for (var operation : operations) {
                if (operation.name().equals(name)) {
                    return (Operation<I, O>) operation;
                }
            }
            throw new IllegalArgumentException(name);
        }

        @Override
        public List<Operation<? extends SerializableStruct, ? extends SerializableStruct>> getAllOperations() {
            return operations;
        }

        @Override
        public Schema schema() {
            return schema;
        }

        @Override
        public TypeRegistry typeRegistry() {
            return TypeRegistry.EMPTY;
        }

        @Override
        public SchemaIndex schemaIndex() {
            return null;
        }

        @Override
        public Set<ShapeId> protocols() {
            return Set.of(PROTOCOL_A, PROTOCOL_B);
        }
    }

    /** A protocol that takes its plans and never serves a request. */
    record Provider(ShapeId protocolId) implements ServerProtocolProvider {
        @Override
        public int precedence() {
            return PRECEDENCE_MARKED;
        }

        @Override
        public ServerProtocol create(List<OperationPlan<?, ?>> plans) {
            var id = protocolId;
            return new ServerProtocol() {
                @Override
                public ShapeId id() {
                    return id;
                }

                @Override
                public boolean claim(ServerCall call) {
                    return false;
                }

                @Override
                public OperationPlan<?, ?> route(ServerCall call) {
                    return null;
                }

                @Override
                public <I extends SerializableStruct> I deserializeInput(OperationPlan<I, ?> plan, ServerCall call) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public <O extends SerializableStruct> void serializeOutput(
                        OperationPlan<?, O> plan,
                        ServerCall call,
                        O output
                ) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public void serializeError(OperationPlan<?, ?> plan, ServerCall call, ModeledException error) {
                    throw new UnsupportedOperationException();
                }
            };
        }
    }

    static List<ServerProtocolProvider> twoProtocols() {
        return List.of(new Provider(PROTOCOL_A), new Provider(PROTOCOL_B));
    }

    /** Overrides only the two hooks before routing. */
    static final class EarlyOnly implements ServerInterceptor {
        @Override
        public void readBeforeExecution(RequestHook<?> hook) {}

        @Override
        public <RequestT> RequestT modifyBeforeRouting(RequestHook<RequestT> hook) {
            return hook.request();
        }
    }

    /** Overrides only hooks that take the input. */
    static final class InputOnly implements ServerInterceptor {
        @Override
        public void readAfterDeserialization(InputHook<?, ?, ?> hook) {}

        @Override
        public void readBeforeAuthorization(InputHook<?, ?, ?> hook) {}
    }

    /** Only wraps the handler. */
    static final class WrapperOnly implements ServerInterceptor {
        @Override
        public boolean interceptCalls() {
            return true;
        }
    }

    /** Overrides only the response and completion hooks, which an unrouted request reaches too. */
    static final class ResponseOnly implements ServerInterceptor {
        @Override
        public void readAfterSerialization(ResponseHook<?, ?, ?, ?> hook) {}

        @Override
        public void readAfterTransmit(ResponseHook<?, ?, ?, ?> hook) {}

        @Override
        public void readAfterExecution(CompletionHook hook) {}
    }

    /** Overrides the hooks from routing on, and wraps the handler: what a scoped interceptor may without more. */
    static class Routed implements ServerInterceptor {
        @Override
        public void readAfterRouting(OperationRequestHook<?, ?, ?> hook) {}

        @Override
        public void readBeforeAuthentication(OperationRequestHook<?, ?, ?> hook) {}

        @Override
        public void readAfterAuthentication(OperationRequestHook<?, ?, ?> hook) {}

        @Override
        public void readBeforeDeserialization(OperationRequestHook<?, ?, ?> hook) {}

        @Override
        public void readAfterDeserialization(InputHook<?, ?, ?> hook) {}

        @Override
        public <I extends SerializableStruct> I modifyBeforeValidation(InputHook<I, ?, ?> hook) {
            return hook.input();
        }

        @Override
        public void readAfterValidation(InputHook<?, ?, ?> hook) {}

        @Override
        public void readBeforeAuthorization(InputHook<?, ?, ?> hook) {}

        @Override
        public void readAfterAuthorization(InputHook<?, ?, ?> hook) {}

        @Override
        public boolean interceptCalls() {
            return true;
        }

        @Override
        public <I extends SerializableStruct, O extends SerializableStruct> O interceptCall(
                InputHook<I, O, ?> hook,
                NextCall<I, O> next
        ) {
            return next.proceed(hook.input());
        }

        @Override
        public void readAfterInvocation(OutputHook<?, ?, ?> hook) {}

        @Override
        public <O extends SerializableStruct> Outcome<O> modifyBeforeSerialization(OutputHook<?, O, ?> hook) {
            return hook.outcome();
        }

        @Override
        public void readBeforeSerialization(OutputHook<?, ?, ?> hook) {}

        @Override
        public void readAfterSerialization(ResponseHook<?, ?, ?, ?> hook) {}

        @Override
        public <ResponseT> ResponseT modifyBeforeTransmit(ResponseHook<?, ?, ?, ResponseT> hook) {
            return hook.response();
        }

        @Override
        public void readBeforeTransmit(ResponseHook<?, ?, ?, ?> hook) {}

        @Override
        public void readAfterTransmit(ResponseHook<?, ?, ?, ?> hook) {}

        @Override
        public void readAfterExecution(CompletionHook hook) {}
    }

    /** Overrides all nineteen hooks and wraps the handler. */
    static final class Everything extends Routed {
        @Override
        public void readBeforeExecution(RequestHook<?> hook) {}

        @Override
        public <RequestT> RequestT modifyBeforeRouting(RequestHook<RequestT> hook) {
            return hook.request();
        }
    }
}
