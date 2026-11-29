/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.rpcv2json;

import java.util.List;
import software.amazon.smithy.java.server.core.OperationPlan;
import software.amazon.smithy.java.server.core.ServerProtocol;
import software.amazon.smithy.java.server.core.ServerProtocolProvider;
import software.amazon.smithy.model.shapes.ShapeId;
import software.amazon.smithy.protocol.traits.Rpcv2JsonTrait;
import software.amazon.smithy.utils.SmithyUnstableApi;

@SmithyUnstableApi
public final class RpcV2JsonProtocolProvider implements ServerProtocolProvider {
    @Override
    public ServerProtocol create(List<OperationPlan<?, ?>> plans) {
        return new RpcV2JsonProtocol(plans);
    }

    @Override
    public ShapeId protocolId() {
        return Rpcv2JsonTrait.ID;
    }

    @Override
    public int precedence() {
        return PRECEDENCE_MARKED;
    }
}
