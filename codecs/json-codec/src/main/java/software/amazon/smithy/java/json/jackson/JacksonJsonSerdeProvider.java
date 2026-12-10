/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.json.jackson;

import java.io.OutputStream;
import java.nio.ByteBuffer;
import software.amazon.smithy.java.core.serde.BigNumbers;
import software.amazon.smithy.java.core.serde.SerializationException;
import software.amazon.smithy.java.core.serde.ShapeDeserializer;
import software.amazon.smithy.java.core.serde.ShapeSerializer;
import software.amazon.smithy.java.json.JsonSerdeProvider;
import software.amazon.smithy.java.json.JsonSettings;
import software.amazon.smithy.utils.SmithyInternalApi;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.ObjectReadContext;
import tools.jackson.core.ObjectWriteContext;
import tools.jackson.core.PrettyPrinter;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.core.util.DefaultPrettyPrinter;
import tools.jackson.core.util.JsonRecyclerPools;

@SmithyInternalApi
public class JacksonJsonSerdeProvider implements JsonSerdeProvider {

    private static final JsonFactory FACTORY;
    private static final ObjectWriteContext PRETTY_PRINT_CONTEXT;

    static {
        FACTORY = JsonFactory.builder()
                .recyclerPool(JsonRecyclerPools.sharedBoundedPool())
                .streamReadConstraints(StreamReadConstraints.builder()
                        .maxNumberLength(BigNumbers.MAX_TEXT_DIGITS)
                        .build())
                .enable(StreamReadFeature.USE_FAST_DOUBLE_PARSER)
                .enable(StreamReadFeature.USE_FAST_BIG_NUMBER_PARSER)
                .build();
        PRETTY_PRINT_CONTEXT = new ObjectWriteContext.Base() {
            @Override
            public PrettyPrinter getPrettyPrinter() {
                return new DefaultPrettyPrinter();
            }
        };
    }

    @Override
    public int getPriority() {
        return 5;
    }

    @Override
    public String getName() {
        return "jackson";
    }

    @Override
    public ShapeDeserializer newDeserializer(
            byte[] source,
            JsonSettings settings
    ) {
        try {
            var utf8 = JsonInputEncoding.toUtf8(source, 0, source.length);
            if (utf8 != null) {
                source = utf8;
            }
            return new JacksonJsonDeserializer(
                    FACTORY.createParser(readCtx(settings), source),
                    settings,
                    source,
                    0,
                    source.length);
        } catch (JacksonException e) {
            throw new SerializationException(e);
        }
    }

    @Override
    public ShapeDeserializer newDeserializer(ByteBuffer source, JsonSettings settings) {
        var ctx = readCtx(settings);
        try {
            byte[] array;
            int offset;
            int length = source.remaining();
            if (source.hasArray()) {
                array = source.array();
                offset = source.arrayOffset() + source.position();
            } else {
                // Direct or read-only buffer: copy via duplicate() so we don't disturb the caller's position.
                var dup = source.duplicate();
                array = new byte[length];
                dup.get(array);
                offset = 0;
            }
            var utf8 = JsonInputEncoding.toUtf8(array, offset, length);
            if (utf8 != null) {
                array = utf8;
                offset = 0;
                length = utf8.length;
            }
            return new JacksonJsonDeserializer(
                    FACTORY.createParser(ctx, array, offset, length),
                    settings,
                    array,
                    offset,
                    length);
        } catch (JacksonException e) {
            throw new SerializationException(e);
        }
    }

    @Override
    public ShapeSerializer newSerializer(
            OutputStream sink,
            JsonSettings settings
    ) {
        var ctx = writeCtx(settings);
        return new JacksonJsonSerializer(FACTORY.createGenerator(ctx, sink), settings);
    }

    /**
     * Creates a parser over bytes that the codec already holds, such as the fields in front of a discriminator.
     */
    static JsonParser newParser(byte[] source, int offset, int length) {
        return FACTORY.createParser(ObjectReadContext.empty(), source, offset, length);
    }

    private static ObjectWriteContext writeCtx(JsonSettings settings) {
        return settings.prettyPrint() ? PRETTY_PRINT_CONTEXT : ObjectWriteContext.empty();
    }

    private static ObjectReadContext readCtx(JsonSettings settings) {
        return ObjectReadContext.empty();
    }
}
