/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

/**
 * What was registered with a server cannot be assembled into one. The message names the contributions and the
 * builder calls involved, and says what would resolve it. Thrown when the server is built, before anything is
 * acquired or any socket is opened.
 */
public final class ServerAssemblyException extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    public ServerAssemblyException(String message) {
        super(message);
    }
}
