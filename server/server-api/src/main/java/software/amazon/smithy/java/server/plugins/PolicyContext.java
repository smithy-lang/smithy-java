/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.plugins;

import java.util.List;
import software.amazon.smithy.java.server.Service;

/** What a policy provider can see of the server it makes its policy for. */
public interface PolicyContext {

    /** The services the server hosts. */
    List<Service> services();
}
