/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.core;

import java.util.List;
import software.amazon.smithy.model.shapes.ShapeId;

/**
 * Creates a {@link ServerProtocol}. Discovered with {@link java.util.ServiceLoader}; a discovered protocol is used
 * only for services that name it in their protocol traits or when the server enables it explicitly.
 */
public interface ServerProtocolProvider {

    /** Claims on an explicit marker in the request head, such as a header. */
    int PRECEDENCE_MARKED = 100;

    /** Claims on the shape of the request, such as its method and path. Asked after marked protocols. */
    int PRECEDENCE_UNMARKED = 1000;

    /** The protocol trait's id. */
    ShapeId protocolId();

    /**
     * Where this protocol comes in the claim order: lower is asked first. The order is a property of the protocol,
     * not of registration or classpath order. Ties are broken by protocol id.
     */
    int precedence();

    /**
     * @param plans one plan for every operation of every service that enables this protocol
     */
    ServerProtocol create(List<OperationPlan<?, ?>> plans);
}
