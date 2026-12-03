/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.codegen.server.generators;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import software.amazon.smithy.codegen.core.Symbol;
import software.amazon.smithy.codegen.core.SymbolProvider;
import software.amazon.smithy.codegen.core.directed.GenerateServiceDirective;
import software.amazon.smithy.framework.knowledge.ImplicitErrorIndex;
import software.amazon.smithy.java.codegen.CodeGenerationContext;
import software.amazon.smithy.java.codegen.JavaCodegenSettings;
import software.amazon.smithy.java.codegen.ServerSymbolProperties;
import software.amazon.smithy.java.codegen.generators.IdStringGenerator;
import software.amazon.smithy.java.codegen.generators.SchemaFieldGenerator;
import software.amazon.smithy.java.codegen.generators.TypeRegistryGenerator;
import software.amazon.smithy.java.codegen.sections.ClassSection;
import software.amazon.smithy.java.codegen.writer.JavaWriter;
import software.amazon.smithy.java.core.Version;
import software.amazon.smithy.java.core.VersionCheck;
import software.amazon.smithy.java.core.schema.SchemaIndex;
import software.amazon.smithy.java.server.OperationHandler;
import software.amazon.smithy.java.server.RequestContext;
import software.amazon.smithy.java.server.Service;
import software.amazon.smithy.model.Model;
import software.amazon.smithy.model.knowledge.ServiceIndex;
import software.amazon.smithy.model.knowledge.TopDownIndex;
import software.amazon.smithy.model.shapes.OperationShape;
import software.amazon.smithy.model.shapes.ServiceShape;
import software.amazon.smithy.model.shapes.ShapeId;
import software.amazon.smithy.utils.SmithyInternalApi;

/**
 * Generates the server-side service interface: one method per operation, {@code create} to bind an implementation,
 * and a builder that binds one handler per operation.
 */
@SmithyInternalApi
public final class ServiceGenerator implements
        Consumer<GenerateServiceDirective<CodeGenerationContext, JavaCodegenSettings>> {

    @Override
    public void accept(
            GenerateServiceDirective<CodeGenerationContext, JavaCodegenSettings> directive
    ) {
        ServiceShape shape = directive.shape();
        TopDownIndex index = TopDownIndex.of(directive.model());
        List<OperationInfo> operations = index.getContainedOperations(shape)
                .stream()
                .map(o -> {
                    var inputSymbol =
                            directive.symbolProvider().toSymbol(directive.model().expectShape(o.getInputShape()));
                    var outputSymbol = directive.symbolProvider()
                            .toSymbol(directive.model().expectShape(o.getOutputShape()));
                    return new OperationInfo(directive.symbolProvider().toSymbol(o), o, inputSymbol, outputSymbol);
                })
                .toList();
        // In combined client+server mode, the directive symbol is the client symbol.
        // The server symbol is stored as a property.
        Symbol serverSymbol = directive.symbol()
                .getProperty(ServerSymbolProperties.SERVER_SERVICE_SYMBOL)
                .orElse(directive.symbol());
        var generatedSchemaIndex =
                serverSymbol.expectProperty(ServerSymbolProperties.TYPES_NAMESPACE) + ".GeneratedSchemaIndex";
        var protocols = new ArrayList<>(ServiceIndex.of(directive.model()).getProtocols(shape).keySet());
        protocols.sort(null);
        var modelFeatures =
                ModelFeatures.of(directive.model(), shape, ModelFeatures.mappings(directive.context()));
        var policy = ModelFeatures.policy(directive.context());
        directive.context()
                .writerDelegator()
                .useFileWriter(
                        serverSymbol.getDeclarationFile(),
                        serverSymbol.getNamespace(),
                        writer -> {
                            writer.pushState(new ClassSection(shape));
                            var template =
                                    """
                                            public interface ${service:T} {

                                                ${schema:C}

                                                ${id:C|}

                                                ${methods:C|}

                                                /**
                                                 * Creates a service that calls {@code implementation} for every operation.
                                                 */
                                                static ${serviceType:T} create(${service:T} implementation) {
                                                    ${objects:T}.requireNonNull(implementation, "implementation");
                                                    return builder()
                                                        ${bindAll:C|}
                                                        .build();
                                                }

                                                /**
                                                 * Creates a builder that takes one handler per operation.
                                                 */
                                                static Builder builder() {
                                                    return new Builder();
                                                }

                                                ${builder:C|}
                                            }
                                            """;
                            writer.putContext("serviceType", Service.class);
                            writer.putContext("objects", java.util.Objects.class);
                            writer.putContext("service", serverSymbol);
                            writer.putContext("id", new IdStringGenerator(writer, shape));
                            writer.putContext("schema", new SchemaFieldGenerator(directive, writer, shape));
                            writer.putContext("methods", new MethodsGenerator(writer, operations));
                            writer.putContext("bindAll", writer.consumer(w -> {
                                for (var operation : operations) {
                                    var name = operation.methodName();
                                    w.write(".$1L(implementation::$1L)", name);
                                }
                            }));
                            var errorSymbols = getImplicitErrorSymbols(
                                    directive.symbolProvider(),
                                    directive.model(),
                                    directive.expectService());
                            writer.putContext(
                                    "builder",
                                    new BuilderGenerator(
                                            writer,
                                            operations,
                                            errorSymbols,
                                            generatedSchemaIndex,
                                            protocols,
                                            modelFeatures,
                                            policy));
                            writer.write(template);
                            writer.popState();
                        });
    }

    private record MethodsGenerator(JavaWriter writer, List<OperationInfo> operations) implements Runnable {
        @Override
        public void run() {
            for (var operation : operations) {
                writer.pushState();
                writer.putContext("input", operation.inputSymbol);
                writer.putContext("output", operation.outputSymbol);
                writer.putContext("requestContext", RequestContext.class);
                writer.write("${output:T} $L(${input:T} input, ${requestContext:T} context);\n",
                        operation.methodName());
                writer.popState();
            }
        }
    }

    private record BuilderGenerator(
            JavaWriter writer,
            List<OperationInfo> operations,
            List<Symbol> errorSymbols,
            String generatedSchemaIndex,
            List<ShapeId> protocols,
            List<ModelFeatures.Declaration> modelFeatures,
            String policy) implements Runnable {

        @Override
        public void run() {
            writer.pushState();
            var template =
                    """
                            /**
                             * Binds one handler per operation. {@link #build} fails if an operation has no handler and
                             * was not named in {@link #unimplemented}.
                             */
                            final class Builder {

                                ${typeRegistry:C|}

                                private static final ${schemaIndex:T} SCHEMA_INDEX = new ${generatedSchemaIndex:L}();
                                private static final ${moduleVersion:T} CODEGEN_VERSION = new ${moduleVersion:T}("codegen", ${major:L}, ${minor:L}, ${patch:L});

                                ${fields:C|}
                                private final ${set:T}<String> $$unimplemented = new ${hashSet:T}<>();

                                private Builder() {}

                                ${setters:C|}

                                /**
                                 * Marks operations, by name, as deliberately left without a handler. Calls to them fail
                                 * as an internal failure.
                                 */
                                public Builder unimplemented(String... operationNames) {
                                    $$unimplemented.addAll(${list:T}.of(operationNames));
                                    return this;
                                }

                                public ${serviceType:T} build() {
                                    ${versionCheck:T}.check(CODEGEN_VERSION);
                                    var $$missing = new ${arrayList:T}<String>();
                                    ${resolve:C|}
                                    if (!$$missing.isEmpty()) {
                                        throw new IllegalStateException("No handler for operations " + $$missing
                                                + " of ${service:T}. Add a handler for each, or name them in unimplemented().");
                                    }
                                    return ${serviceType:T}.builder($$SCHEMA, TYPE_REGISTRY, SCHEMA_INDEX)
                                        .protocols(${#protocols}${shapeId:T}.from(${value:S})${^key.last}, ${/key.last}${/protocols})
                                        ${modelFeatures:C|}
                                        ${bind:C|}
                                        .build();
                                }

                                private static <I extends ${serializableStruct:T}, O extends ${serializableStruct:T}> ${handler:T}<I, O> notImplemented(String name) {
                                    return (input, context) -> {
                                        throw new UnsupportedOperationException("Operation " + name + " is not implemented");
                                    };
                                }
                            }
                            """;
            writer.putContext("typeRegistry", new TypeRegistryGenerator(writer, errorSymbols));
            writer.putContext("schemaIndex", SchemaIndex.class);
            writer.putContext("generatedSchemaIndex", generatedSchemaIndex);
            var versionParts = Version.VERSION.split("\\.");
            writer.putContext("moduleVersion", software.amazon.smithy.java.versionspi.ModuleVersion.class);
            writer.putContext("major", Integer.parseInt(versionParts[0]));
            writer.putContext("minor", Integer.parseInt(versionParts[1]));
            writer.putContext("patch", Integer.parseInt(versionParts[2].replaceAll("[^0-9].*", "")));
            writer.putContext("versionCheck", VersionCheck.class);
            writer.putContext("set", java.util.Set.class);
            writer.putContext("hashSet", java.util.HashSet.class);
            writer.putContext("list", List.class);
            writer.putContext("arrayList", ArrayList.class);
            writer.putContext("shapeId", ShapeId.class);
            writer.putContext("handler", OperationHandler.class);
            writer.putContext("serializableStruct",
                    software.amazon.smithy.java.core.schema.SerializableStruct.class);
            writer.putContext("protocols", protocols.stream().map(ShapeId::toString).toList());
            // The features the model declares, with each trait's value: compiled in, so that what the model
            // asks for does not depend on what is on the classpath when the server runs.
            writer.putContext("modelFeatures", writer.consumer(w -> {
                if (policy != null) {
                    // The policy the service was generated for: a server that hosts it runs under that policy.
                    w.write(".policy($S)", policy);
                }
                for (var feature : modelFeatures) {
                    var operations = new StringBuilder();
                    for (var operation : feature.operations()) {
                        operations.append(operations.isEmpty() ? "" : ", ")
                                .append(w.format("$T.from($S)", ShapeId.class, operation.toString()));
                    }
                    w.write(".modelFeature(new $T($S, $T.from($S), $T.from($S), $L, $T.<$T>of($L)))",
                            software.amazon.smithy.java.server.ModelFeature.class,
                            feature.feature(),
                            ShapeId.class,
                            feature.trait().toString(),
                            ShapeId.class,
                            feature.shape().toString(),
                            ModelFeatures.document(feature.value()),
                            List.class,
                            ShapeId.class,
                            operations);
                }
            }));
            writer.putContext("fields", writer.consumer(w -> {
                for (var operation : operations) {
                    w.write("private $T<$T, $T> $L;",
                            OperationHandler.class,
                            operation.inputSymbol,
                            operation.outputSymbol,
                            operation.methodName());
                }
            }));
            writer.putContext("setters", writer.consumer(w -> {
                for (var operation : operations) {
                    w.write("""
                            public Builder $4L($1T<$2T, $3T> handler) {
                                this.$4L = $5T.requireNonNull(handler, "handler");
                                return this;
                            }
                            """,
                            OperationHandler.class,
                            operation.inputSymbol,
                            operation.outputSymbol,
                            operation.methodName(),
                            java.util.Objects.class);
                }
            }));
            // Locals are numbered, and fields are read through "this", so no operation name can collide with them.
            writer.putContext("resolve", writer.consumer(w -> {
                for (int i = 0; i < operations.size(); i++) {
                    var operation = operations.get(i);
                    w.write("""
                            var $$h$3L = this.$1L;
                            if ($$h$3L == null) {
                                if ($$unimplemented.contains($2S)) {
                                    $$h$3L = notImplemented($2S);
                                } else {
                                    $$missing.add($2S);
                                }
                            }""", operation.methodName(), operation.symbol.getName(), i);
                }
            }));
            writer.putContext("bind", writer.consumer(w -> {
                for (int i = 0; i < operations.size(); i++) {
                    var operation = operations.get(i);
                    w.write(".operation($T.instance(), $$h$L)",
                            operation.symbol.expectProperty(ServerSymbolProperties.API_OPERATION),
                            i);
                }
            }));
            writer.write(template);
            writer.popState();
        }
    }

    private record OperationInfo(
            Symbol symbol,
            OperationShape operationShape,
            Symbol inputSymbol,
            Symbol outputSymbol) {
        String methodName() {
            return symbol.expectProperty(ServerSymbolProperties.OPERATION_FIELD_NAME);
        }
    }

    // TODO: Move into common CodegenUtils once ImplicitError index is available from smithy-model
    private static List<Symbol> getImplicitErrorSymbols(
            SymbolProvider symbolProvider,
            Model model,
            ServiceShape service
    ) {
        var implicitIndex = ImplicitErrorIndex.of(model);
        List<Symbol> symbols = new ArrayList<>();
        for (var errorId : implicitIndex.getImplicitErrorsForService(service)) {
            var shape = model.expectShape(errorId);
            symbols.add(symbolProvider.toSymbol(shape));
        }
        return symbols;
    }
}
