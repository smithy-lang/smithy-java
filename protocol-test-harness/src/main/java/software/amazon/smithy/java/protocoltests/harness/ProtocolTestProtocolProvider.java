/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.protocoltests.harness;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import software.amazon.smithy.java.core.error.ModeledException;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.server.core.OperationPlan;
import software.amazon.smithy.java.server.core.ServerCall;
import software.amazon.smithy.java.server.core.ServerProtocol;
import software.amazon.smithy.java.server.core.ServerProtocolProvider;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * A protocol for server response tests. A request names the operation and the protocol under test in headers; the
 * operation is called with an empty input and its result is serialized with the protocol under test.
 */
public class ProtocolTestProtocolProvider implements ServerProtocolProvider {

    public static final ShapeId ID = ShapeId.from("aws.protocols#protocolTestsDelegatingProtocol");

    @Override
    public ServerProtocol create(List<OperationPlan<?, ?>> plans) {
        return new DelegatingServerProtocol(plans);
    }

    @Override
    public ShapeId protocolId() {
        return ID;
    }

    @Override
    public int precedence() {
        return 0;
    }

    private static final class DelegatingServerProtocol implements ServerProtocol {

        private final Map<ShapeId, ServerProtocol> delegateProtocols = new HashMap<>();
        private final Map<String, OperationPlan<?, ?>> plans = new HashMap<>();

        DelegatingServerProtocol(List<OperationPlan<?, ?>> plans) {
            for (var plan : plans) {
                this.plans.put(plan.service().schema().id() + "/" + plan.apiOperation().schema().id(), plan);
            }
            for (var provider : ServiceLoader.load(
                    ServerProtocolProvider.class,
                    ServerProtocolProvider.class.getClassLoader())) {
                if (provider.getClass() != ProtocolTestProtocolProvider.class) {
                    delegateProtocols.put(provider.protocolId(), provider.create(plans));
                }
            }
        }

        @Override
        public ShapeId id() {
            return ID;
        }

        @Override
        public boolean claim(ServerCall call) {
            String protocolId = call.headers().firstValue("x-protocol-test-protocol-id");
            if (protocolId == null) {
                return false;
            }
            call.routeState(delegateProtocols.get(ShapeId.from(protocolId)));
            return true;
        }

        @Override
        public OperationPlan<?, ?> route(ServerCall call) {
            return plans.get(call.headers().firstValue("x-protocol-test-service") + "/"
                    + call.headers().firstValue("x-protocol-test-operation"));
        }

        @Override
        public <I extends SerializableStruct> I deserializeInput(OperationPlan<I, ?> plan, ServerCall call) {
            return plan.apiOperation().inputBuilder().errorCorrection().build();
        }

        @Override
        public <O extends SerializableStruct> void serializeOutput(
                OperationPlan<?, O> plan,
                ServerCall call,
                O output
        ) {
            delegate(call).serializeOutput(plan, call, output);
        }

        @Override
        public void serializeError(OperationPlan<?, ?> plan, ServerCall call, ModeledException error) {
            delegate(call).serializeError(plan, call, error);
        }

        private static ServerProtocol delegate(ServerCall call) {
            ServerProtocol protocol = call.routeState();
            if (protocol == null) {
                throw new IllegalStateException("No implementation of the protocol under test");
            }
            return protocol;
        }
    }
}
