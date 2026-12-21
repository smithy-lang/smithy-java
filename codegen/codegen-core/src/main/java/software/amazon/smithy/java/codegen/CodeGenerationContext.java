/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.codegen;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import software.amazon.smithy.build.FileManifest;
import software.amazon.smithy.codegen.core.CodegenContext;
import software.amazon.smithy.codegen.core.SymbolProvider;
import software.amazon.smithy.codegen.core.WriterDelegator;
import software.amazon.smithy.codegen.core.directed.CreateContextDirective;
import software.amazon.smithy.java.codegen.generators.SchemaFieldOrder;
import software.amazon.smithy.java.codegen.writer.JavaWriter;
import software.amazon.smithy.java.logging.InternalLogger;
import software.amazon.smithy.model.Model;
import software.amazon.smithy.model.shapes.ServiceShape;
import software.amazon.smithy.model.shapes.Shape;
import software.amazon.smithy.model.shapes.ShapeId;
import software.amazon.smithy.model.traits.AuthDefinitionTrait;
import software.amazon.smithy.model.traits.DefaultTrait;
import software.amazon.smithy.model.traits.DiscriminatedTrait;
import software.amazon.smithy.model.traits.EndpointTrait;
import software.amazon.smithy.model.traits.ErrorTrait;
import software.amazon.smithy.model.traits.EventHeaderTrait;
import software.amazon.smithy.model.traits.EventPayloadTrait;
import software.amazon.smithy.model.traits.HostLabelTrait;
import software.amazon.smithy.model.traits.IdempotencyTokenTrait;
import software.amazon.smithy.model.traits.JsonNameTrait;
import software.amazon.smithy.model.traits.LengthTrait;
import software.amazon.smithy.model.traits.MediaTypeTrait;
import software.amazon.smithy.model.traits.PaginatedTrait;
import software.amazon.smithy.model.traits.PatternTrait;
import software.amazon.smithy.model.traits.ProtocolDefinitionTrait;
import software.amazon.smithy.model.traits.RangeTrait;
import software.amazon.smithy.model.traits.RequestCompressionTrait;
import software.amazon.smithy.model.traits.RequiredTrait;
import software.amazon.smithy.model.traits.RequiresLengthTrait;
import software.amazon.smithy.model.traits.RetryableTrait;
import software.amazon.smithy.model.traits.SensitiveTrait;
import software.amazon.smithy.model.traits.SparseTrait;
import software.amazon.smithy.model.traits.StreamingTrait;
import software.amazon.smithy.model.traits.TimestampFormatTrait;
import software.amazon.smithy.model.traits.Trait;
import software.amazon.smithy.model.traits.UniqueItemsTrait;
import software.amazon.smithy.model.traits.XmlAttributeTrait;
import software.amazon.smithy.model.traits.XmlFlattenedTrait;
import software.amazon.smithy.model.traits.XmlNameTrait;
import software.amazon.smithy.model.traits.XmlNamespaceTrait;
import software.amazon.smithy.utils.SmithyUnstableApi;

/**
 * Contextual information that is made available during most parts of Java code generation.
 */
@SmithyUnstableApi
public class CodeGenerationContext
        implements CodegenContext<JavaCodegenSettings, JavaWriter, JavaCodegenIntegration> {

    private static final InternalLogger LOGGER = InternalLogger.getLogger(CodeGenerationContext.class);

    // visible for testing
    //
    // RequiredTrait and DefaultTrait are load-bearing for correctness, not only validation. Generated code
    // addresses members by index ($SCHEMA.member(n)), and that index comes from CodegenUtils.getSortedMembers,
    // which orders required-without-default members first. The runtime applies the same order in
    // SchemaBuilder.sortMembers based on the traits present on the emitted schema, so dropping either trait
    // from the emitted schemas would silently shift member indices. Runtime traits are only ever added to this
    // list (see collectRuntimeTraits), never removed. CodegenUtilsTest.sortedMemberIndexMatchesRuntimeMemberIndex
    // checks the two orderings agree.
    static final List<ShapeId> PRELUDE_RUNTIME_TRAITS = List.of(
            // Validation Traits
            LengthTrait.ID,
            PatternTrait.ID,
            RangeTrait.ID,
            RequiredTrait.ID,
            SensitiveTrait.ID,
            SparseTrait.ID,
            UniqueItemsTrait.ID,
            RequiresLengthTrait.ID,
            ErrorTrait.ID,
            DefaultTrait.ID,
            // Base Prelude Protocol traits
            JsonNameTrait.ID,
            DiscriminatedTrait.ID,
            TimestampFormatTrait.ID,
            MediaTypeTrait.ID,
            XmlNameTrait.ID,
            XmlFlattenedTrait.ID,
            XmlAttributeTrait.ID,
            XmlNamespaceTrait.ID,
            EventHeaderTrait.ID,
            EventPayloadTrait.ID,
            HostLabelTrait.ID,
            EndpointTrait.ID,
            // Prelude behavior traits
            PaginatedTrait.ID,
            IdempotencyTokenTrait.ID,
            RetryableTrait.ID,
            RequestCompressionTrait.ID,
            StreamingTrait.ID,
            // AI traits (experimental)
            ShapeId.from("smithy.ai#prompts"));

    private final Model model;
    private final JavaCodegenSettings settings;
    private final SymbolProvider symbolProvider;
    private final FileManifest fileManifest;
    private final List<JavaCodegenIntegration> integrations;
    private final WriterDelegator<JavaWriter> writerDelegator;
    private final Set<ShapeId> runtimeTraits;
    private final List<TraitInitializer<?>> traitInitializers;
    private final String plugin;
    private final SchemaFieldOrder schemaFieldOrder;

    public CodeGenerationContext(
            CreateContextDirective<JavaCodegenSettings, JavaCodegenIntegration> directive,
            String plugin
    ) {
        this.model = directive.model();
        this.settings = directive.settings();
        this.fileManifest = directive.fileManifest();
        this.integrations = directive.integrations();
        this.symbolProvider = directive.symbolProvider();
        this.writerDelegator = new WriterDelegator<>(
                fileManifest,
                this.symbolProvider,
                new JavaWriter.Factory(settings));
        this.runtimeTraits = collectRuntimeTraits(directive.getService().orElse(null));
        this.traitInitializers = collectTraitInitializers();
        this.plugin = plugin;
        this.schemaFieldOrder = new SchemaFieldOrder(directive, this);
    }

    @Override
    public Model model() {
        return model;
    }

    @Override
    public JavaCodegenSettings settings() {
        return settings;
    }

    @Override
    public SymbolProvider symbolProvider() {
        return symbolProvider;
    }

    @Override
    public FileManifest fileManifest() {
        return fileManifest;
    }

    @Override
    public WriterDelegator<JavaWriter> writerDelegator() {
        return writerDelegator;
    }

    @Override
    public List<JavaCodegenIntegration> integrations() {
        return integrations;
    }

    public Set<ShapeId> runtimeTraits() {
        return runtimeTraits;
    }

    public String plugin() {
        return plugin;
    }

    public SchemaFieldOrder schemaFieldOrder() {
        return schemaFieldOrder;
    }

    /**
     * Determines the "runtime traits" for a service, i.e. traits that should be included in Shape schemas.
     *
     * <p>Runtime traits are added from the following sources:
     * <dl>
     *     <dt>Protocol-generic prelude traits</dt>
     *     <dd>Static list of prelude traits that should be included regardless of protocol.</dd>
     *     <dt>Protocol traits</dt>
     *     <dd>Traits supported explicitly by protocols the service uses should be included in Schemas.</dd>
     *     <dt>AuthScheme traits</dt>
     *     <dd>Traits supported explicitly by auth schemes used by the service should be included in Schemas.</dd>
     *     <dt>Endpoint rules traits</dt>
     *     <dd>When the service has endpoint rules, the context parameter traits the rules engine reads.</dd>
     * </dl>
     *
     * @return Set of trait ShapeId's to include in generated Schemas.
     */
    // The rules engine reads these traits from operation and member schemas at runtime to build endpoint
    // parameters, so a generated client whose service has endpoint rules must retain them. Without them, the
    // generated client and a dynamic client loaded from the same model resolve different endpoints.
    static final List<ShapeId> ENDPOINT_RULES_RUNTIME_TRAITS = List.of(
            ShapeId.from("smithy.rules#contextParam"),
            ShapeId.from("smithy.rules#staticContextParams"),
            ShapeId.from("smithy.rules#operationContextParams"));
    private static final ShapeId ENDPOINT_BDD_TRAIT = ShapeId.from("smithy.rules#endpointBdd");
    private static final ShapeId ENDPOINT_RULESET_TRAIT = ShapeId.from("smithy.rules#endpointRuleSet");

    private Set<ShapeId> collectRuntimeTraits(ServiceShape service) {
        // Add all default runtime traits from the prelude
        Set<ShapeId> traits = new HashSet<>(PRELUDE_RUNTIME_TRAITS);

        // Protocol- and auth-scheme-supported traits are rooted in the primary service. Pure types
        // mode has no service, so only the prelude and customer-configured traits apply.
        if (service != null) {
            if (service.hasTrait(ENDPOINT_BDD_TRAIT) || service.hasTrait(ENDPOINT_RULESET_TRAIT)) {
                traits.addAll(ENDPOINT_RULES_RUNTIME_TRAITS);
            }
            for (var entry : service.getAllTraits().entrySet()) {
                Optional<Shape> traitShapeOptional = model.getShape(entry.getKey());
                if (traitShapeOptional.isEmpty()) {
                    LOGGER.debug("Skipping unknown trait: {}", entry.getKey());
                    continue;
                }
                var traitShape = traitShapeOptional.get();
                // Add all traits supported by a protocol the service supports
                if (traitShape.hasTrait(ProtocolDefinitionTrait.class)) {
                    var protocolDef = traitShape.expectTrait(ProtocolDefinitionTrait.class);
                    traits.addAll(protocolDef.getTraits());
                }
                // Add all traits supported by auth schemes the service supports
                if (traitShape.hasTrait(AuthDefinitionTrait.class)) {
                    var authDef = traitShape.expectTrait(AuthDefinitionTrait.class);
                    traits.addAll(authDef.getTraits());
                }
            }
        }

        // Add traits from customer settings
        if (settings.runtimeTraitsSelector() != null) {
            Set<ShapeId> selectedTraits = settings.runtimeTraitsSelector()
                    .select(model)
                    .stream()
                    .map(Shape::toShapeId)
                    .collect(Collectors.toSet());
            traits.addAll(selectedTraits);
        }
        traits.addAll(settings.runtimeTraits());

        return Collections.unmodifiableSet(traits);
    }

    private List<TraitInitializer<?>> collectTraitInitializers() {
        List<TraitInitializer<?>> initializers = new ArrayList<>();
        for (var integration : integrations) {
            initializers.addAll(integration.traitInitializers());
        }
        return initializers;
    }

    /**
     * Gets the {@link TraitInitializer} for a given trait.
     *
     * @param trait trait to get initializer for.
     * @return Trait initializer for trait class.
     * @throws IllegalArgumentException if no initializer can be found for a trait.
     */
    @SuppressWarnings("unchecked")
    public <T extends Trait> TraitInitializer<T> getInitializer(T trait) {
        for (var initializer : traitInitializers) {
            if (initializer.traitClass().isInstance(trait)) {
                return (TraitInitializer<T>) initializer;
            }
        }
        throw new IllegalArgumentException("Could not find initializer for " + trait);
    }
}
