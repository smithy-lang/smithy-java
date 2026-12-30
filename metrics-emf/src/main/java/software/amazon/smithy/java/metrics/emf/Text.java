/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.metrics.emf;

/** The rules that CloudWatch has for names and dimensions. */
final class Text {

    static final int LONGEST_NAME = 255;
    static final int LONGEST_DIMENSION_NAME = 250;
    static final int LONGEST_DIMENSION_VALUE = 1024;
    static final String METADATA = "_aws";

    private Text() {}

    static boolean isPrintableAscii(char c) {
        return c >= ' ' && c <= '~';
    }

    static boolean isMetricName(String name) {
        return isLegal(name, LONGEST_NAME) && !name.equals(METADATA);
    }

    static boolean isDimensionName(String name) {
        return isLegal(name, LONGEST_DIMENSION_NAME) && name.charAt(0) != ':' && !name.equals(METADATA);
    }

    static boolean isDimensionValue(String value) {
        return isLegal(value, LONGEST_DIMENSION_VALUE);
    }

    /** Not empty, not too long, printable ASCII, and not only spaces. */
    private static boolean isLegal(String text, int longest) {
        int length = text.length();
        if (length == 0 || length > longest) {
            return false;
        }
        boolean blank = true;
        for (int i = 0; i < length; i++) {
            char c = text.charAt(i);
            if (!isPrintableAscii(c)) {
                return false;
            }
            blank &= c == ' ';
        }
        return !blank;
    }

    /** How many bytes printable ASCII takes in JSON, without quotes. */
    static int escapedLength(String text) {
        int length = text.length();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"' || c == '\\') {
                length++;
            }
        }
        return length;
    }

    /** Half of a surrogate pair is replaced as it is when the text is written. */
    static String wellFormed(String text) {
        var result = new StringBuilder(text);
        for (int i = 0; i < result.length(); i++) {
            char c = result.charAt(i);
            if (Character.isHighSurrogate(c) && i + 1 < result.length()
                    && Character.isLowSurrogate(result.charAt(i + 1))) {
                i++;
            } else if (Character.isSurrogate(c)) {
                result.setCharAt(i, JsonBuffer.REPLACEMENT);
            }
        }
        return result.toString();
    }

    static boolean isLogGroupName(String name) {
        return name.length() <= 512 && !name.startsWith("aws/") && hasOnly(name, ".-_/#");
    }

    /** The alphabet of a namespace is smaller than that of a name. */
    static boolean isNamespace(String namespace) {
        return isLegal(namespace, LONGEST_NAME) && namespace.charAt(0) != ':' && hasOnly(namespace, ".-_/#: ");
    }

    /** Whether a text is letters, digits and some other characters, and not empty. */
    private static boolean hasOnly(String text, String others) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            boolean letterOrDigit = c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9';
            if (!letterOrDigit && others.indexOf(c) < 0) {
                return false;
            }
        }
        return !text.isEmpty();
    }
}
