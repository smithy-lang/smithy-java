/*
 * Example license header.
 * File header line two
 */

package com.example.audubon.server;

import com.example.audubon.server.service.BirdWatcher;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.smithy.java.server.Service;

/**
 * Assembles the generated service from its implementation.
 */
public final class BirdWatcherService {

    private BirdWatcherService() {}

    /**
     * Builds the service, publishing events to the given SNS topic. Serve the result
     * with a smithy-java server ({@code Server.builder()}) or an AWS Lambda endpoint.
     */
    public static Service create(SnsClient sns, String topicArn) {
        return create(new BirdWatcherHandlers(new EventPublisher(sns, topicArn)));
    }

    static Service create(BirdWatcherHandlers handlers) {
        return BirdWatcher.create(handlers);
    }
}
