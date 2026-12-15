/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.aws.client.rulesengine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.smithy.rulesengine.aws.language.functions.AwsArn;

/**
 * Pins {@link ParsedArn} to {@code AwsArn.parse}, the library parser it replaces.
 */
class ArnEquivalenceTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "arn",
            "arn:",
            "arn:aws",
            "arn:aws:s3",
            "arn:aws:s3:",
            "arn:aws:s3::",
            "arn:aws:s3:::",
            "arn:aws:s3:::b",
            "arn:aws:s3:::bucket",
            "arn::s3:::bucket",
            "arn:aws::::bucket",
            "arn:aws:s3:us-west-2:123456789012:accesspoint:myendpoint",
            "arn:aws:s3:us-west-2:123456789012:accesspoint/myendpoint",
            "arn:aws:s3-outposts:us-west-2:123456789012:outpost/op-01234567890123456/accesspoint/reports",
            "arn:aws:s3-object-lambda:us-east-1:123456789012:accesspoint/mybanner",
            "arn:aws:sqs:us-west-2:123456789012:myQueue",
            "arn:aws:iam::123456789012:user/a/b//c",
            "arn:aws:s3:us-west-2:123456789012:accesspoint:",
            "arn:aws:s3:us-west-2:123456789012:/",
            "arn:aws:s3:us-west-2:123456789012::",
            "arn:aws:s3:us-west-2:123456789012:a:b/c:d/",
            "ARN:aws:s3:::bucket",
            "notarn:aws:s3:::bucket",
            "arn:aws:s3:us-west-2:123456789012",
            "arn:aws:kinesis:us-east-1:123:stream/s/consumer/c:1525898737",
            "arn:aws:s3:us-west-2:123456789012:accesspoint:myéndpoint",
            "arn:aws:s3:us-west-2:123456789012:accesspoint:中文"
    })
    void agreesWithTheLibrary(String value) {
        assertAgrees(value);
    }

    @Test
    void rejectsNull() {
        assertNull(ParsedArn.parse(null));
    }

    @Test
    void agreesOnRandomArns() {
        char[] alphabet = {'a', 'z', '0', '-', ':', '/', '.', '_'};
        Random random = new Random(7);
        for (int n = 0; n < 20_000; n++) {
            StringBuilder builder = new StringBuilder(random.nextBoolean() ? "arn:" : "");
            int length = random.nextInt(24);
            for (int i = 0; i < length; i++) {
                builder.append(alphabet[random.nextInt(alphabet.length)]);
            }
            assertAgrees(builder.toString());
        }
    }

    private static void assertAgrees(String value) {
        AwsArn expected = AwsArn.parse(value).orElse(null);
        ParsedArn actual = ParsedArn.parse(value);
        if (expected == null) {
            assertNull(actual, value);
            return;
        }
        assertEquals(expected.getPartition(), actual.getProperty("partition"), value);
        assertEquals(expected.getService(), actual.getProperty("service"), value);
        assertEquals(expected.getRegion(), actual.getProperty("region"), value);
        assertEquals(expected.getAccountId(), actual.getProperty("accountId"), value);
        assertEquals(expected.getResource(), (List<?>) actual.getProperty("resourceId"), value);
    }
}
