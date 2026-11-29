/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server;

import software.amazon.smithy.java.benchmarks.server.generated.dataplane.service.ServerDataPlane;
import software.amazon.smithy.java.server.Service;

/** Installs current-case handlers. The builder requires a handler for every model operation. */
final class ServerDataPlaneService {

    private ServerDataPlaneService() {}

    static Service create(CurrentCase current) {
        return ServerDataPlane.builder()
                .copyObject((input, context) -> current.handle(input))
                .getItem((input, context) -> current.handle(input))
                .getMetricData((input, context) -> current.handle(input))
                .getObject((input, context) -> current.handle(input))
                .headObject((input, context) -> current.handle(input))
                .healthcheck((input, context) -> current.handle(input))
                .putItem((input, context) -> current.handle(input))
                .putMetricData((input, context) -> current.handle(input))
                .putObject((input, context) -> current.handle(input))
                .wideTypes((input, context) -> current.handle(input))
                .build();
    }
}
