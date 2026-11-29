/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.server.http;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import software.amazon.smithy.java.http.api.HeaderName;
import software.amazon.smithy.java.http.api.HttpHeaders;

/**
 * Request headers as a view of the connection's input buffer.
 *
 * <p>Names are canonical lowercase strings, constants for well-known headers. A value is turned into a string only
 * when something asks for it, and a value that is byte-for-byte the same as the one at the same position in the
 * previous request on the connection reuses that request's string. A client that sends the same headers on every
 * request therefore costs no header allocation after the first.
 *
 * <p>The view is valid until the exchange ends. One instance is reused for every request on a connection.
 */
final class Http1Headers implements HttpHeaders {

    private byte[] buf;
    private int size;
    private String[] names = new String[16];
    private int[] starts = new int[16];
    private int[] ends = new int[16];
    private String[] values = new String[16];

    // The previous request's names and materialized values.
    private String[] previousNames = new String[16];
    private String[] previousValues = new String[16];
    private int previousSize;

    /** Starts a new request whose head is in {@code buf}. */
    void reset(byte[] buf) {
        var names = this.names;
        var values = this.values;
        this.names = previousNames;
        this.values = previousValues;
        this.previousNames = names;
        this.previousValues = values;
        this.previousSize = size;
        this.size = 0;
        this.buf = buf;
    }

    void add(String name, int start, int end) {
        int i = size;
        if (i == names.length) {
            int capacity = i * 2;
            names = Arrays.copyOf(names, capacity);
            values = Arrays.copyOf(values, capacity);
            starts = Arrays.copyOf(starts, capacity);
            ends = Arrays.copyOf(ends, capacity);
        }
        names[i] = name;
        values[i] = null;
        starts[i] = start;
        ends[i] = end;
        size = i + 1;
    }

    private String value(int i) {
        String value = values[i];
        if (value == null) {
            int start = starts[i];
            int length = ends[i] - start;
            if (i < previousSize && i < previousNames.length && previousNames[i].equals(names[i])) {
                String previous = previousValues[i];
                if (previous != null && matches(previous, start, length)) {
                    values[i] = previous;
                    return previous;
                }
            }
            value = new String(buf, start, length, StandardCharsets.ISO_8859_1);
            values[i] = value;
        }
        return value;
    }

    private boolean matches(String value, int start, int length) {
        if (value.length() != length) {
            return false;
        }
        byte[] b = buf;
        for (int i = 0; i < length; i++) {
            if (value.charAt(i) != (b[start + i] & 0xFF)) {
                return false;
            }
        }
        return true;
    }

    private int indexOf(String canonicalName, int from) {
        String[] n = names;
        for (int i = from, s = size; i < s; i++) {
            // Canonical names of well-known headers are constants, so identity usually decides.
            String name = n[i];
            if (name == canonicalName || name.equals(canonicalName)) {
                return i;
            }
        }
        return -1;
    }

    @Override
    public String firstValue(HeaderName name) {
        int i = indexOf(name.name(), 0);
        return i < 0 ? null : value(i);
    }

    @Override
    public String firstValue(String name) {
        int i = indexOf(HeaderName.canonicalize(name), 0);
        return i < 0 ? null : value(i);
    }

    @Override
    public boolean hasHeader(HeaderName name) {
        return indexOf(name.name(), 0) >= 0;
    }

    @Override
    public boolean hasHeader(String name) {
        return indexOf(HeaderName.canonicalize(name), 0) >= 0;
    }

    @Override
    public List<String> allValues(HeaderName name) {
        return canonicalAllValues(name.name());
    }

    @Override
    public List<String> allValues(String name) {
        return canonicalAllValues(HeaderName.canonicalize(name));
    }

    private List<String> canonicalAllValues(String canonicalName) {
        int first = indexOf(canonicalName, 0);
        if (first < 0) {
            return List.of();
        }
        int second = indexOf(canonicalName, first + 1);
        if (second < 0) {
            return List.of(value(first));
        }
        var result = new ArrayList<String>(4);
        result.add(value(first));
        for (int i = second; i >= 0; i = indexOf(canonicalName, i + 1)) {
            result.add(value(i));
        }
        return result;
    }

    @Override
    public int size() {
        return size;
    }

    @Override
    public Map<String, List<String>> map() {
        Map<String, List<String>> map = new LinkedHashMap<>(Math.max(4, size * 2));
        for (int i = 0; i < size; i++) {
            map.computeIfAbsent(names[i], k -> new ArrayList<>(1)).add(value(i));
        }
        return map;
    }

    @Override
    public void forEachEntry(BiConsumer<String, String> consumer) {
        for (int i = 0; i < size; i++) {
            consumer.accept(names[i], value(i));
        }
    }

    @Override
    public <C> void forEachEntry(C contextValue, HeaderWithValueConsumer<C> consumer) {
        for (int i = 0; i < size; i++) {
            consumer.accept(contextValue, names[i], value(i));
        }
    }

    @Override
    public String toString() {
        return map().toString();
    }
}
