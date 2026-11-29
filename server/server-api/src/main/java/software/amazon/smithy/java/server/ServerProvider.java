/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server;

/**
 * A server engine, discovered with {@link java.util.ServiceLoader}.
 */
public interface ServerProvider {

    /** The name used to select this engine with {@link ServerBuilder#engine}. */
    String name();

    /** When no engine is named, the provider with the highest priority is used. */
    int priority();

    Server create(ServerConfig config);
}
