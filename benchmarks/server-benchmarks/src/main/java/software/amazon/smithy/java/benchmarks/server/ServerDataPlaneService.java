/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.benchmarks.server;

import software.amazon.smithy.java.benchmarks.server.generated.dataplane.service.CopyObjectOperation;
import software.amazon.smithy.java.benchmarks.server.generated.dataplane.service.GetItemOperation;
import software.amazon.smithy.java.benchmarks.server.generated.dataplane.service.GetMetricDataOperation;
import software.amazon.smithy.java.benchmarks.server.generated.dataplane.service.GetObjectOperation;
import software.amazon.smithy.java.benchmarks.server.generated.dataplane.service.HeadObjectOperation;
import software.amazon.smithy.java.benchmarks.server.generated.dataplane.service.HealthcheckOperation;
import software.amazon.smithy.java.benchmarks.server.generated.dataplane.service.PutItemOperation;
import software.amazon.smithy.java.benchmarks.server.generated.dataplane.service.PutMetricDataOperation;
import software.amazon.smithy.java.benchmarks.server.generated.dataplane.service.PutObjectOperation;
import software.amazon.smithy.java.benchmarks.server.generated.dataplane.service.ServerDataPlane;
import software.amazon.smithy.java.benchmarks.server.generated.dataplane.service.WideTypesOperation;
import software.amazon.smithy.java.server.Service;

/** Installs current-case handlers. The staged builder requires a handler for every model operation. */
final class ServerDataPlaneService {

    private ServerDataPlaneService() {}

    static Service create(CurrentCase current) {
        // The casts pick the synchronous overload; each stage also accepts an async handler.
        return ServerDataPlane.builder()
                .addCopyObjectOperation((CopyObjectOperation) (input, context) -> current.handle(input))
                .addGetItemOperation((GetItemOperation) (input, context) -> current.handle(input))
                .addGetMetricDataOperation((GetMetricDataOperation) (input, context) -> current.handle(input))
                .addGetObjectOperation((GetObjectOperation) (input, context) -> current.handle(input))
                .addHeadObjectOperation((HeadObjectOperation) (input, context) -> current.handle(input))
                .addHealthcheckOperation((HealthcheckOperation) (input, context) -> current.handle(input))
                .addPutItemOperation((PutItemOperation) (input, context) -> current.handle(input))
                .addPutMetricDataOperation((PutMetricDataOperation) (input, context) -> current.handle(input))
                .addPutObjectOperation((PutObjectOperation) (input, context) -> current.handle(input))
                .addWideTypesOperation((WideTypesOperation) (input, context) -> current.handle(input))
                .build();
    }
}
