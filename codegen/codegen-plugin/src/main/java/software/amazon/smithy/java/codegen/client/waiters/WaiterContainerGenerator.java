/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.codegen.client.waiters;

import java.util.Comparator;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import software.amazon.smithy.codegen.core.SymbolProvider;
import software.amazon.smithy.java.client.waiters.Waiter;
import software.amazon.smithy.java.codegen.ClientSymbolProperties;
import software.amazon.smithy.java.codegen.CodeGenerationContext;
import software.amazon.smithy.java.codegen.CodegenUtils;
import software.amazon.smithy.java.codegen.writer.JavaWriter;
import software.amazon.smithy.model.Model;
import software.amazon.smithy.model.knowledge.OperationIndex;
import software.amazon.smithy.model.knowledge.TopDownIndex;
import software.amazon.smithy.model.node.Node;
import software.amazon.smithy.model.node.ObjectNode;
import software.amazon.smithy.model.shapes.ServiceShape;
import software.amazon.smithy.model.shapes.Shape;
import software.amazon.smithy.utils.SmithyGenerated;
import software.amazon.smithy.utils.StringUtils;
import software.amazon.smithy.waiters.WaitableTrait;

/**
 * Generates the waiter container class for a client
 */
public final class WaiterContainerGenerator implements Consumer<CodeGenerationContext> {

    // Must match the resource name the waiter runtime loads for a container class.
    private static final String WAITERS_RESOURCE_SUFFIX = ".waiters.json";

    @Override
    public void accept(CodeGenerationContext context) {
        var serviceShape = context.model().expectShape(context.settings().service(), ServiceShape.class);
        var serviceSymbol = context.symbolProvider().toSymbol(serviceShape);
        // Only run generator if service is client
        if (serviceSymbol.getProperty(ClientSymbolProperties.CLIENT_IMPL).isEmpty()) {
            return;
        }

        var symbol = WaiterCodegenUtils.getWaiterSymbol(serviceSymbol, context.settings());
        context.settings().addSymbol(symbol);
        var definitions = ObjectNode.builder();
        context.writerDelegator().useSymbolWriter(symbol, writer -> {
            var template = """
                    /**
                     * Waiters for the {@link ${clientType:T}} client.
                     */
                    @${smithyGenerated:T}
                    public record ${type:T}(${clientType:T} client) {
                        public ${type:T} {
                            ${objects:T}.requireNonNull(client, "client cannot be null");
                        }

                        ${waiters:C|}
                    }
                    """;
            writer.putContext("smithyGenerated", SmithyGenerated.class);
            writer.putContext("type", symbol);
            writer.putContext("objects", Objects.class);
            var clientSymbol = context.symbolProvider().toSymbol(serviceShape);
            writer.putContext("clientType", clientSymbol);
            var waitableOperations = new TreeSet<>(Comparator.comparing(Shape::getId));
            // Only operations in this service's closure belong to its client.
            for (var operation : TopDownIndex.of(context.model()).getContainedOperations(serviceShape)) {
                if (operation.hasTrait(WaitableTrait.class)) {
                    waitableOperations.add(operation);
                }
            }
            writer.putContext("waiters",
                    new WaiterGenerator(writer,
                            context.symbolProvider(),
                            context.model(),
                            waitableOperations,
                            serviceShape,
                            definitions));
            writer.write(template);
        });

        // Waiters are data: their modeled definitions are bundled next to the container and interpreted at runtime.
        var definitionsNode = definitions.build();
        if (!definitionsNode.isEmpty()) {
            var resource = String.format("./resources/%s/%s%s",
                    symbol.getNamespace().replace('.', '/'),
                    symbol.getName(),
                    WAITERS_RESOURCE_SUFFIX);
            context.fileManifest().writeFile(resource, Node.printJson(definitionsNode));
        }
    }

    private record WaiterGenerator(
            JavaWriter writer,
            SymbolProvider symbolProvider,
            Model model,
            Set<Shape> waitableOperations,
            ServiceShape service,
            ObjectNode.Builder definitions) implements Runnable {

        @Override
        public void run() {
            writer.pushState();
            OperationIndex index = OperationIndex.of(model);

            writer.putContext("waiterClass", Waiter.class);

            for (var operation : waitableOperations) {
                var trait = operation.expectTrait(WaitableTrait.class);

                writer.pushState();
                writer.putContext("input", symbolProvider.toSymbol(index.expectInputShape(operation)));
                writer.putContext("output", symbolProvider.toSymbol(index.expectOutputShape(operation)));
                writer.putContext("opName", StringUtils.uncapitalize(CodegenUtils.getDefaultName(operation, service)));
                for (var waiterEntry : trait.getWaiters().entrySet()) {
                    writer.pushState();
                    writer.putContext("waiterName", StringUtils.uncapitalize(waiterEntry.getKey()));
                    writer.putContext("modeledName", waiterEntry.getKey());
                    var waiter = waiterEntry.getValue();

                    waiter.getDocumentation().ifPresent(doc -> {
                        writer.writeWithNoFormatting("/**");
                        writer.writeWithNoFormatting(" * " + doc);
                        writer.writeWithNoFormatting(" */");
                    });

                    // Documentation, tags, and deprecation aren't needed at runtime.
                    definitions.withMember(waiterEntry.getKey(),
                            waiter.toNode()
                                    .expectObjectNode()
                                    .withoutMember("documentation")
                                    .withoutMember("tags")
                                    .withoutMember("deprecated"));
                    writer.write(
                            """
                                    public ${waiterClass:T}<${input:T}, ${output:T}> ${waiterName:L}() {
                                        return ${waiterClass:T}.<${input:T}, ${output:T}>fromResource(
                                                client::${opName:L},
                                                ${type:T}.class,
                                                ${modeledName:S});
                                    }
                                    """);
                    writer.popState();
                }
                writer.popState();
            }
            writer.popState();
        }
    }
}
