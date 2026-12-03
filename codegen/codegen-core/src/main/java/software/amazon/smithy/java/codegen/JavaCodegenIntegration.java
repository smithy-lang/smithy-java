/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.codegen;

import java.util.List;
import java.util.Map;
import software.amazon.smithy.codegen.core.CodegenContext;
import software.amazon.smithy.codegen.core.SmithyIntegration;
import software.amazon.smithy.java.codegen.writer.JavaWriter;
import software.amazon.smithy.model.shapes.ShapeId;
import software.amazon.smithy.model.traits.Trait;

/**
 * Java SPI for customizing Java code generation, renaming shapes, modifying the model,
 * adding custom code, etc.
 */
public interface JavaCodegenIntegration
        extends SmithyIntegration<JavaCodegenSettings, JavaWriter, CodeGenerationContext> {

    /**
     * List of {@link TraitInitializer}'s to use when writing traits in Schema definitions.
     */
    default List<TraitInitializer<? extends Trait>> traitInitializers() {
        return List.of();
    }

    /**
     * Customizes {@link JavaCodegenSettings} before code generation begins.
     *
     * <p>This is invoked once per integration immediately after the {@link CodeGenerationContext} is
     * created and <em>before</em> any interceptors are registered or shapes are generated. It is the
     * correct place to programmatically register
     * {@linkplain JavaCodegenSettings#addDefaultPlugin(String) default plugins} or
     * {@linkplain JavaCodegenSettings#addDefaultSetting(String) default settings}, because those values
     * are read while the client builder is generated.
     *
     * <p>Mutating settings from {@link #customize(CodegenContext)} is too late: by the time
     * {@code customize} runs the client builder has already been generated and the change has no effect.
     *
     * <p>The full context is provided so implementations can inspect the model (for example, to register
     * a plugin only for services that use a particular auth scheme). Use
     * {@link CodeGenerationContext#settings()} to register defaults.
     *
     * @param context code generation context whose settings may be customized.
     */
    default void customizeSettings(CodeGenerationContext context) {}

    /**
     * Traits that declare server features, by trait id, each with the id of its feature. A generated server
     * service carries a declaration of the feature wherever its model applies one of these traits to the service,
     * to a resource or to an operation. This is how a distribution ships the mappings of its own traits without
     * every service repeating a setting.
     *
     * <p>The same trait mapped to the same feature by several sources is one mapping; one trait mapped to two
     * features fails code generation. Nothing is taken from the order integrations are found in.
     */
    default Map<ShapeId, String> serverFeatureTraits() {
        return Map.of();
    }

    /**
     * The id of the server policy that generated server services state, or null. A server that hosts such a
     * service runs under that policy. This is how a distribution makes every service generated with its build
     * state its policy, without each service writing a setting.
     *
     * <p>Every id stated, by the {@code policy} setting and by integrations, must be the same one: different ids
     * fail code generation. This is not done through {@link #customizeSettings}, where the last one would win.
     */
    default String serverPolicy() {
        return null;
    }
}
