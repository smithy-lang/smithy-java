/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.http.client;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.http.api.HttpResponse;
import software.amazon.smithy.java.http.api.ModifiableHttpRequest;
import software.amazon.smithy.java.io.uri.SmithyUri;

class ProxyConfigurationTest {

    @Test
    void toStringRedactsBasicPasswordAndUserInfo() {
        var config = ProxyConfiguration.withBasicAuth(
                SmithyUri.of("http://u:uipass@proxy.example:3128"),
                ProxyConfiguration.ProxyType.HTTP,
                "user",
                "pwsecret");
        var str = config.toString();

        assertFalse(str.contains("pwsecret"), str);
        assertFalse(str.contains("uipass"), str);
        assertTrue(str.contains("proxy.example:3128"), str);
    }

    @Test
    void toStringRedactsBearerToken() {
        var config = new ProxyConfiguration(
                SmithyUri.of("http://proxy.example:3128"),
                ProxyConfiguration.ProxyType.HTTP,
                new HttpCredentials.Bearer("tokensecret", true));
        var str = config.toString();

        assertFalse(str.contains("tokensecret"), str);
        assertTrue(str.contains("credentials=Bearer[REDACTED]"), str);
    }

    @Test
    void toStringDoesNotCallCustomCredentialsToString() {
        var creds = new HttpCredentials() {
            @Override
            public boolean authenticate(ModifiableHttpRequest request, HttpResponse priorResponse) {
                return false;
            }

            @Override
            public String toString() {
                return "LEAK";
            }
        };
        var config = new ProxyConfiguration(
                SmithyUri.of("http://proxy.example"),
                ProxyConfiguration.ProxyType.HTTP,
                creds);
        var str = config.toString();

        assertFalse(str.contains("LEAK"), str);
        assertTrue(str.contains("credentials=HttpCredentials[REDACTED]"), str);
    }

    @Test
    void toStringPrintsNullCredentials() {
        var config = new ProxyConfiguration(SmithyUri.of("http://proxy.example"), ProxyConfiguration.ProxyType.HTTP);

        assertTrue(config.toString().contains("credentials=null"), config.toString());
    }

    @Test
    void toStringBracketsIpv6Host() {
        var config = new ProxyConfiguration(SmithyUri.of("http://[::1]:3128"), ProxyConfiguration.ProxyType.HTTP);

        assertTrue(config.toString().contains("proxyUri=http://[::1]:3128"), config.toString());
    }
}
