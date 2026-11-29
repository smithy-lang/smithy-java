/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.example;

import java.net.URI;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import software.amazon.smithy.java.server.OperationHandler;
import software.amazon.smithy.java.server.RequestContext;
import software.amazon.smithy.java.server.Server;
import software.amazon.smithy.java.server.example.model.*;
import software.amazon.smithy.java.server.example.service.BeerService;

public class BasicServerExample {

    public static void main(String[] args) throws InterruptedException, ExecutionException {
        Server server = Server.builder()
                .endpoints(URI.create("http://localhost:8080"))
                .addService(
                        BeerService.builder()
                                .addBeer(new AddBeerImpl())
                                .getBeer(new GetBeerImpl())
                                .build())
                .build();
        server.start();
        try {
            Thread.currentThread().join();
        } catch (InterruptedException e) {
            server.shutdown().get();
        }

    }

    private static final Map<Long, Beer> FRIDGE = new HashMap<>();
    private static final AtomicInteger ID_GEN = new AtomicInteger();

    private static final class AddBeerImpl implements OperationHandler<AddBeerInput, AddBeerOutput> {
        @Override
        public AddBeerOutput handle(AddBeerInput input, RequestContext context) {
            long id = ID_GEN.incrementAndGet();
            FRIDGE.put(id, input.getBeer());
            return AddBeerOutput.builder().id(id).build();
        }
    }

    private static final class GetBeerImpl implements OperationHandler<GetBeerInput, GetBeerOutput> {
        @Override
        public GetBeerOutput handle(GetBeerInput input, RequestContext context) {
            return GetBeerOutput.builder().beer(FRIDGE.get(input.getId())).build();
        }
    }
}
