/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.example;

import java.net.URI;
import java.util.concurrent.ExecutionException;
import software.amazon.smithy.java.example.etoe.service.CoffeeShop;
import software.amazon.smithy.java.server.Server;

public class BasicServerExample implements Runnable {
    static final URI endpoint = URI.create("http://localhost:8888");

    public static void main(String[] args) {
        new BasicServerExample().run();
    }

    @Override
    public void run() {
        // One handler per operation, each a class of its own. A service can also be one class that implements
        // the generated CoffeeShop interface: see the basic-server example.
        var resolved = Server.builder()
                .endpoints(endpoint)
                .addService(
                        CoffeeShop.builder()
                                .createOrder(new CreateOrder())
                                .getMenu(new GetMenu())
                                .getOrder(new GetOrder())
                                .build())
                .addPlugin(new RequestLogPlugin())
                .resolve();
        // What was bound, at which points, in what order, and why.
        System.out.println(resolved.report());
        Server server = resolved.build();
        System.out.println("Starting server...");
        server.start();
        try {
            Thread.currentThread().join();
        } catch (InterruptedException e) {
            System.out.println("Stopping server...");
            try {
                server.shutdown().get();
            } catch (InterruptedException | ExecutionException ex) {
                throw new RuntimeException(ex);
            }
        }
    }
}
