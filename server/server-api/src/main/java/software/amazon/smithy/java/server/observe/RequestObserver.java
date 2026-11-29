/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.observe;

/**
 * Receives one {@link RequestRecord} per finished request. Access logs, metrics and tracing are built on this.
 *
 * <p>Phase timings are collected only when at least one observer is registered.
 */
@FunctionalInterface
public interface RequestObserver {
    void onRequest(RequestRecord record);
}
