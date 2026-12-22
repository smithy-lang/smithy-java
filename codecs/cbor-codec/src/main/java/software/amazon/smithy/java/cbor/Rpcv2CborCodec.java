/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.cbor;

import java.io.OutputStream;
import java.nio.ByteBuffer;
import software.amazon.smithy.java.codecs.commons.OutputBuffers;
import software.amazon.smithy.java.core.schema.SerializableShape;
import software.amazon.smithy.java.core.schema.ShapeBuilder;
import software.amazon.smithy.java.core.serde.Codec;
import software.amazon.smithy.java.core.serde.SerializationException;
import software.amazon.smithy.java.core.serde.ShapeDeserializer;
import software.amazon.smithy.java.core.serde.ShapeSerializer;
import software.amazon.smithy.java.io.datastream.DataStream;

public final class Rpcv2CborCodec implements Codec {
    private final CborSettings settings;

    private Rpcv2CborCodec(Builder builder) {
        this.settings = builder.settings == null ? CborSettings.defaultSettings() : builder.settings.build();
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public ByteBuffer serialize(SerializableShape shape) {
        return settings.provider().serialize(shape, settings);
    }

    @Override
    public DataStream serializeToDataStream(SerializableShape shape, String contentType) {
        return settings.provider().serializeToDataStream(shape, settings, contentType);
    }

    @Override
    public ShapeSerializer createSerializer(OutputStream sink) {
        return settings.provider().newSerializer(sink, settings);
    }

    @Override
    public ShapeDeserializer createDeserializer(byte[] source) {
        return settings.provider().newDeserializer(source, settings);
    }

    @Override
    public ShapeDeserializer createDeserializer(ByteBuffer source) {
        return settings.provider().newDeserializer(source, settings);
    }

    @Override
    public <T extends SerializableShape> T deserializeShape(byte[] source, ShapeBuilder<T> builder) {
        return readAndClose(createDeserializer(source), builder);
    }

    @Override
    public <T extends SerializableShape> T deserializeShape(ByteBuffer source, ShapeBuilder<T> builder) {
        return readAndClose(createDeserializer(source), builder);
    }

    private static <T extends SerializableShape> T readAndClose(
            ShapeDeserializer deserializer,
            ShapeBuilder<T> builder
    ) {
        try {
            T result = builder.deserialize(deserializer).errorCorrection().build();
            // Closing the deserializer rejects any content after the root value.
            deserializer.close();
            return result;
        } catch (RuntimeException e) {
            throw SerializationException.wrap(e);
        }
    }

    public static final class Builder {
        private CborSettings.Builder settings;

        private Builder() {

        }

        private CborSettings.Builder settings() {
            if (settings == null) {
                settings = CborSettings.builder();
            }
            return settings;
        }

        /**
         * Sets the default namespace when attempting to deserialize documents that use a relative shape ID.
         *
         * <p>No default namespace is used unless one is explicitly provided.
         *
         * @param defaultNamespace Default namespace to set.
         * @return the builder.
         */
        public Builder defaultNamespace(String defaultNamespace) {
            settings().defaultNamespace(defaultNamespace);
            return this;
        }

        /**
         * Sets the output buffer pool. The default is {@link OutputBuffers#shared()}.
         *
         * <p>Use {@link OutputBuffers#create()} for a pool owned by this codec.
         *
         * @param outputBuffers pool for serialization output
         * @return the builder
         */
        public Builder outputBuffers(OutputBuffers outputBuffers) {
            settings().outputBuffers(outputBuffers);
            return this;
        }

        /**
         * Uses a custom CBOR serde provider.
         *
         * @param provider the CBOR serde provider to use.
         * @return the builder.
         */
        public Builder overrideSerdeProvider(CborSerdeProvider provider) {
            settings().overrideSerdeProvider(provider);
            return this;
        }

        /**
         * Use the given settings object with this codec.
         *
         * @param settings Settings to use.
         * @return the builder.
         */
        public Builder settings(CborSettings settings) {
            settings().updateBuilder(settings);
            return this;
        }

        public Rpcv2CborCodec build() {
            return new Rpcv2CborCodec(this);
        }
    }
}
