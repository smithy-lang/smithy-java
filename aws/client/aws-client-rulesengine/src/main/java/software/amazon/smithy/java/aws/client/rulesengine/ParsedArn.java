/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.aws.client.rulesengine;

import java.util.AbstractList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.RandomAccess;
import software.amazon.smithy.java.rulesengine.PropertyGetter;

/**
 * The result of {@code aws.parseArn}: the ARN's fields, read by name from rules.
 *
 * <p>Parses the same way as {@code AwsArn.parse}, which this replaces because the library version cuts the
 * resource out and then splits it again, and goes through a builder that copies the resource list. This one
 * cuts each field straight out of the ARN once. {@code ArnEquivalenceTest} pins the two together.
 */
final class ParsedArn implements PropertyGetter {

    final String key;
    private final String partition;
    private final String service;
    private final String region;
    private final String accountId;
    private final List<String> resourceId;

    private ParsedArn(
            String key,
            String partition,
            String service,
            String region,
            String accountId,
            List<String> resourceId
    ) {
        this.key = key;
        this.partition = partition;
        this.service = service;
        this.region = region;
        this.accountId = accountId;
        this.resourceId = resourceId;
    }

    /**
     * Parses an ARN.
     *
     * @param arn the value to parse.
     * @return the parsed ARN, or null when {@code arn} is not an ARN.
     */
    static ParsedArn parse(String arn) {
        return parse(arn, null);
    }

    /**
     * Parses an ARN, reusing the strings of {@code previous} for fields that are unchanged.
     *
     * <p>ARNs resolved one after another usually differ in one field, such as the account or resource. Reusing
     * the other fields' strings saves allocating them, and hands later rules the same instances as before,
     * which checks that remember their last value by identity skip.
     *
     * @param arn the value to parse.
     * @param previous a previously parsed ARN, or null.
     * @return the parsed ARN, or null when {@code arn} is not an ARN.
     */
    static ParsedArn parse(String arn, ParsedArn previous) {
        if (arn == null || arn.length() < 8 || !arn.startsWith("arn:")) {
            return null;
        }
        int p1 = arn.indexOf(':', 4);
        if (p1 < 0) {
            return null;
        }
        int p2 = arn.indexOf(':', p1 + 1);
        if (p2 < 0) {
            return null;
        }
        int p3 = arn.indexOf(':', p2 + 1);
        if (p3 < 0) {
            return null;
        }
        int p4 = arn.indexOf(':', p3 + 1);
        int length = arn.length();
        // The partition, service, and resource must not be empty.
        if (p4 < 0 || p1 == 4 || p2 == p1 + 1 || p4 + 1 == length) {
            return null;
        }
        if (previous == null) {
            return new ParsedArn(arn,
                    arn.substring(4, p1),
                    arn.substring(p1 + 1, p2),
                    arn.substring(p2 + 1, p3),
                    arn.substring(p3 + 1, p4),
                    splitResource(arn, p4 + 1, length, null));
        }
        return new ParsedArn(arn,
                cut(arn, 4, p1, previous.partition),
                cut(arn, p1 + 1, p2, previous.service),
                cut(arn, p2 + 1, p3, previous.region),
                cut(arn, p3 + 1, p4, previous.accountId),
                splitResource(arn, p4 + 1, length, previous.resourceId));
    }

    // Returns arn[from, to), as the instance prior when it holds the same characters.
    private static String cut(String arn, int from, int to, String prior) {
        if (prior != null && prior.length() == to - from && arn.regionMatches(from, prior, 0, to - from)) {
            return prior;
        }
        return arn.substring(from, to);
    }

    // The resource splits on every ':' and '/', keeping empty segments. Each separator is found with
    // String.indexOf, which scans many characters at a time.
    private static List<String> splitResource(String arn, int from, int to, List<String> prior) {
        Segments priorSegments = prior instanceof Segments seg ? seg : null;
        boolean reused = priorSegments != null;
        String[] parts = new String[4];
        int count = 0;
        int start = from;
        int colon = arn.indexOf(':', from);
        int slash = arn.indexOf('/', from);
        while (colon >= 0 || slash >= 0) {
            int cut = colon < 0 ? slash : slash < 0 ? colon : Math.min(colon, slash);
            if (count == parts.length) {
                parts = Arrays.copyOf(parts, count * 2);
            }
            String part = priorPart(priorSegments, count, arn, start, cut);
            reused &= part != null;
            parts[count++] = part != null ? part : arn.substring(start, cut);
            start = cut + 1;
            if (cut == colon) {
                colon = arn.indexOf(':', start);
            } else {
                slash = arn.indexOf('/', start);
            }
        }
        if (count == parts.length) {
            parts = Arrays.copyOf(parts, count + 1);
        }
        String last = priorPart(priorSegments, count, arn, start, to);
        reused &= last != null;
        parts[count++] = last != null ? last : arn.substring(start, to);
        // When every segment matches, the prior list is equal to this one and can stand in for it.
        if (reused && count == priorSegments.size) {
            return priorSegments;
        }
        return new Segments(parts, count);
    }

    private static String priorPart(Segments prior, int index, String arn, int from, int to) {
        if (prior == null || index >= prior.size) {
            return null;
        }
        String part = prior.parts[index];
        return part.length() == to - from && arn.regionMatches(from, part, 0, to - from) ? part : null;
    }

    @Override
    public Object getProperty(String name) {
        return switch (name) {
            case "partition" -> partition;
            case "service" -> service;
            case "region" -> region;
            case "accountId" -> accountId;
            case "resourceId" -> resourceId;
            default -> null;
        };
    }

    @Override
    public String toString() {
        return key;
    }

    // An unmodifiable list over the resource segments, which the parser owns, so nothing copies them.
    private static final class Segments extends AbstractList<String> implements RandomAccess {
        private final String[] parts;
        private final int size;

        Segments(String[] parts, int size) {
            this.parts = parts;
            this.size = size;
        }

        @Override
        public String get(int index) {
            Objects.checkIndex(index, size);
            return parts[index];
        }

        @Override
        public int size() {
            return size;
        }
    }
}
