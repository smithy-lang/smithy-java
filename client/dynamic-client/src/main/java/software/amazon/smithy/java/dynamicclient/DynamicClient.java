/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.dynamicclient;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import software.amazon.smithy.java.client.core.Client;
import software.amazon.smithy.java.client.core.RequestOverrideConfig;
import software.amazon.smithy.java.client.core.pagination.Paginator;
import software.amazon.smithy.java.client.waiters.Waiter;
import software.amazon.smithy.java.core.error.CallException;
import software.amazon.smithy.java.core.error.ModeledException;
import software.amazon.smithy.java.core.schema.ApiOperation;
import software.amazon.smithy.java.core.schema.ApiService;
import software.amazon.smithy.java.core.schema.Schema;
import software.amazon.smithy.java.core.schema.SerializableStruct;
import software.amazon.smithy.java.core.schema.TraitKey;
import software.amazon.smithy.java.core.serde.TypeRegistry;
import software.amazon.smithy.java.core.serde.document.Document;
import software.amazon.smithy.java.dynamicclient.plugins.DetectProtocolPlugin;
import software.amazon.smithy.java.dynamicclient.settings.ModelSetting;
import software.amazon.smithy.java.dynamicclient.settings.ProtocolPrioritySetting;
import software.amazon.smithy.java.dynamicclient.settings.ServiceIdSetting;
import software.amazon.smithy.java.dynamicschemas.SchemaConverter;
import software.amazon.smithy.java.dynamicschemas.StructDocument;
import software.amazon.smithy.model.Model;
import software.amazon.smithy.model.knowledge.TopDownIndex;
import software.amazon.smithy.model.shapes.OperationShape;
import software.amazon.smithy.model.shapes.ServiceShape;
import software.amazon.smithy.model.shapes.ShapeId;
import software.amazon.smithy.model.shapes.ToShapeId;
import software.amazon.smithy.waiters.WaitableTrait;

/**
 * A client that can call a service using a Smithy model directly without any codegen.
 *
 * <p>Input and output is provided as a {@link Document}. The contents of these documents are the captured, in-memory
 * Smithy data model. The format of the document must match the Smithy model and not any particular protocol
 * serialization. For example, use structure and member names defined in Smithy models rather than any particular
 * protocol representation like jsonName.
 *
 * <p>If an explicit protocol and transport are not provided to the builder, the builder will attempt to find
 * protocol and transport implementations on the classpath that match the protocol traits attached to the service.
 *
 * <p>This client has the following limitations:
 *
 * <ul>
 *     <li>No code generated types. You have to construct input and use output manually using document APIs.</li>
 *     <li>All errors are created as an {@link DocumentException} if the error is modeled, allowing document access
 *     to the modeled error contents. Other errors are deserialized as {@link CallException}.
 * </ul>
 *
 * <p>Streaming blob members and event streams are supported. A streaming member is carried on the input or output
 * document as a {@code DataStream} or {@code EventStream} value (see {@link Document#of(software.amazon.smithy.java
 * .core.schema.Schema, software.amazon.smithy.java.io.datastream.DataStream)} and the {@code EventStream} overload),
 * rather than being buffered into a finite document.
 *
 * <p>Modeled waiters are available by name using {@link #waiter(String)}, and paginated operations can be paginated
 * using {@link #paginate(String, Document)}.
 */
public final class DynamicClient extends Client {

    private final ServiceShape service;
    private final Model model;
    private final ConcurrentMap<ShapeId, ApiOperation<StructDocument, StructDocument>> operations =
            new ConcurrentHashMap<>();
    private final SchemaConverter schemaConverter;
    private final Map<String, OperationShape> operationNames = new HashMap<>();
    private final Map<ShapeId, OperationShape> operationIds = new HashMap<>();
    private final TypeRegistry serviceErrorRegistry;
    private final ApiService apiService;
    // Waiter names are unique within a service closure, so they map to the single operation that defines them.
    private final Map<String, OperationShape> waiterOperations = new TreeMap<>();
    private final ConcurrentMap<String, DynamicWaiter> waiters = new ConcurrentHashMap<>();

    private DynamicClient(
            Builder builder,
            SchemaConverter converter,
            ServiceShape shape,
            Model model,
            DynamicApiService apiService
    ) {
        super(builder);
        this.model = model;
        this.service = shape;
        this.schemaConverter = converter;
        this.apiService = apiService;

        // Create a lookup table of operation names to the operation shape IDs.
        for (var operation : TopDownIndex.of(model).getContainedOperations(service)) {
            operationNames.put(operation.getId().getName(), operation);
            operationIds.put(operation.getId(), operation);
            var waitable = operation.getTrait(WaitableTrait.class).orElse(null);
            if (waitable != null) {
                for (var waiterName : waitable.getWaiters().keySet()) {
                    waiterOperations.put(waiterName, operation);
                }
            }
        }

        // Build and register service-wide errors.
        var registryBuilder = TypeRegistry.builder();
        for (var e : service.getErrorsSet()) {
            registerError(e, registryBuilder);
        }
        this.serviceErrorRegistry = registryBuilder.build();

    }

    private void registerError(ShapeId e, TypeRegistry.Builder registryBuilder) {
        var error = model.expectShape(e);
        var errorSchema = schemaConverter.getSchema(error);
        registryBuilder.putType(e, ModeledException.class, () -> {
            return new DocumentException.SchemaGuidedExceptionBuilder(service.getId(), errorSchema);
        });
    }

    /**
     * Returns a builder used to create a DynamicClient.
     *
     * @return the builder.
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Call an operation, passing no input.
     *
     * @param operation Operation name to call.
     * @return the output of the operation.
     */
    public Document call(String operation) {
        return call(operation, Document.of(Map.of()));
    }

    /**
     * Call an operation with a map input, using {@link Document#ofObject(Object)} to create a document.
     *
     * @param operation Operation name to call.
     * @param input Operation input as a document.
     * @return the output of the operation.
     */
    public Document call(String operation, Map<String, Object> input) {
        return call(operation, Document.ofObject(input));
    }

    /**
     * Call an operation with a document input.
     *
     * @param operation Operation name to call.
     * @param input Operation input as a document.
     * @return the output of the operation.
     */
    public Document call(String operation, Document input) {
        return call(operation, input, null);
    }

    /**
     * Call an operation with input and custom request override configuration.
     *
     * @param operation Operation name to call.
     * @param input Operation input as a document.
     * @param overrideConfig Override configuration for the request.
     * @return the output of the operation.
     */
    public Document call(String operation, Document input, RequestOverrideConfig overrideConfig) {
        var apiOperation = getApiOperation(operation);
        var inputStruct = StructDocument.of(apiOperation.inputSchema(), input, service.getId());
        return call(inputStruct, apiOperation, overrideConfig);
    }

    /**
     * Get an ApiOperation by name.
     *
     * @param name Name of the operation to get.
     * @return the operation.
     */
    public ApiOperation<StructDocument, StructDocument> getOperation(String name) {
        return getApiOperation(name);
    }

    /**
     * Get an ApiOperation by shape ID.
     */
    public ApiOperation<StructDocument, StructDocument> getOperation(ShapeId id) {
        return getApiOperation(id);
    }

    /**
     * Get a waiter modeled with the {@code smithy.waiters#waitable} trait on an operation of the service.
     *
     * <p>Waiters are created once and reused.
     *
     * @param name Name of the waiter, as modeled in the {@code waitable} trait.
     * @return the waiter.
     * @throws IllegalArgumentException if no operation of the service defines a waiter with the given name.
     */
    public DynamicWaiter waiter(String name) {
        var waiter = waiters.get(name);
        if (waiter != null) {
            return waiter;
        }
        var shape = waiterOperations.get(name);
        if (shape == null) {
            throw new IllegalArgumentException(String.format(
                    "Waiter '%s' not found in service '%s'. Available waiters: %s",
                    name,
                    service.getId(),
                    waiterOperations.keySet()));
        }
        return waiters.computeIfAbsent(name, n -> createWaiter(n, shape));
    }

    private DynamicWaiter createWaiter(String name, OperationShape shape) {
        var operation = getApiOperation(shape.getId());
        Waiter<StructDocument, StructDocument> waiter = Waiter.fromModel(
                operation,
                name,
                (input, override) -> call(input, operation, override));
        return new DynamicWaiter(waiter, operation, service.getId());
    }

    /**
     * Get the names of the waiters modeled on operations of the service.
     *
     * @return the sorted waiter names.
     */
    public Set<String> waiterNames() {
        return Collections.unmodifiableSet(waiterOperations.keySet());
    }

    /**
     * Paginate a paginated operation, using {@link Document#ofObject(Object)} to create the input.
     *
     * @param operation Name of the paginated operation.
     * @param input Input to use as the basis of each paginated request.
     * @return the paginator.
     * @throws IllegalArgumentException if the operation is not found or is not paginated.
     * @see #paginate(String, Document)
     */
    public Paginator<StructDocument> paginate(String operation, Map<String, Object> input) {
        return paginate(operation, Document.ofObject(input));
    }

    /**
     * Paginate a paginated operation.
     *
     * <p>The operation's {@code paginated} trait is merged with the service's {@code paginated} trait, so operations
     * that rely on service-level pagination settings can be paginated. No requests are sent until the paginator is
     * iterated.
     *
     * @param operation Name of the paginated operation.
     * @param input Input to use as the basis of each paginated request.
     * @return the paginator.
     * @throws IllegalArgumentException if the operation is not found or is not paginated.
     */
    public Paginator<StructDocument> paginate(String operation, Document input) {
        var apiOperation = getApiOperation(operation);
        var trait = apiOperation.schema().getTrait(TraitKey.PAGINATED_TRAIT);
        if (trait == null || trait.getInputToken().isEmpty() || trait.getOutputToken().isEmpty()) {
            throw new IllegalArgumentException(String.format(
                    "Operation '%s' in service '%s' is not paginated",
                    operation,
                    service.getId()));
        }
        var inputStruct = StructDocument.of(apiOperation.inputSchema(), input, service.getId());
        return Paginator.paginate(inputStruct, apiOperation, (i, override) -> call(i, apiOperation, override));
    }

    /**
     * Create a {@link SerializableStruct} from a schema and document.
     *
     * @param shape Shape to mimic by the struct. The shape ID must be found in the model.
     * @param value Value to use as the struct. Must be a map or structure.
     * @return the serializable struct.
     */
    public SerializableStruct createStruct(ToShapeId shape, Document value) {
        var schema = schemaConverter.getSchema(model.expectShape(shape.toShapeId()));
        return StructDocument.of(schema, value, service.getId());
    }

    private ApiOperation<StructDocument, StructDocument> getApiOperation(String name) {
        var shape = operationNames.get(name);
        if (shape == null) {
            throw operationNotFound(name);
        }
        return getApiOperation(shape.getId());
    }

    private ApiOperation<StructDocument, StructDocument> getApiOperation(ShapeId id) {
        return operations.computeIfAbsent(id, operation -> {
            var shape = operationIds.get(id);
            if (shape == null) {
                throw operationNotFound(id);
            }

            return DynamicOperation.create(
                    apiService,
                    shape,
                    schemaConverter,
                    model,
                    service,
                    serviceErrorRegistry,
                    this::registerError);
        });
    }

    private IllegalArgumentException operationNotFound(Object operation) {
        return new IllegalArgumentException(
                String.format(
                        "Operation '%s' not found in service '%s'",
                        operation,
                        service.getId()));
    }

    /**
     * Builder used to create a DynamicClient.
     */
    public static final class Builder extends Client.Builder<DynamicClient, Builder>
            implements ModelSetting<Builder>, ServiceIdSetting<Builder>, ProtocolPrioritySetting<Builder> {

        private Builder() {}

        /**
         * Create the client.
         *
         * @return the created client.
         * @throws IllegalStateException if no model is set, or if no service is set and the model doesn't contain
         *     exactly one service.
         */
        @Override
        public DynamicClient build() {
            var model = configBuilder().context().get(MODEL);
            if (model == null) {
                throw new IllegalStateException("Missing required context property: " + MODEL);
            }

            // This stuff really can't be a plugin.
            var service = serviceId();
            ServiceShape shape;
            if (service != null) {
                shape = model.expectShape(service, ServiceShape.class);
            } else {
                // Attempt to auto-detect the service IFF a single service is in the model.
                Set<ServiceShape> serviceShapes = model.getServiceShapes();
                if (serviceShapes.size() == 1) {
                    shape = serviceShapes.iterator().next();
                    putConfig(SERVICE_ID, shape.getId());
                } else if (serviceShapes.size() > 1) {
                    throw new IllegalStateException(
                            "No `service` set, and the model contains multiple services: " + serviceShapes);
                } else {
                    throw new IllegalStateException("`service` is not set, and the model contains no services");
                }
            }

            var converter = new SchemaConverter(model);

            // Create the schema for the service and put it in the config.
            var serviceSchema = converter.getSchema(shape);
            var apiService = new DynamicApiService(serviceSchema);
            configBuilder().service(apiService);

            // Detect the protocol in the FIRST phase, after the plugins added before it (including auto plugins), so
            // they can supply a protocol priority list. The plugin also discovers a transport for the protocol.
            configBuilder().addPlugin(DetectProtocolPlugin.INSTANCE);

            var client = new DynamicClient(this, converter, shape, model, apiService);
            apiService.bind(client);
            return client;
        }

        /**
         * Returns the model that this client will use, or {@code null} if
         * {@link #model(Model)} has not yet been invoked.
         *
         * @return the client's model, or {@code null} if none is configured yet
         */
        public Model model() {
            return configBuilder().context().get(MODEL);
        }

        /**
         * Returns the ID of the service that will be called by the client.
         *
         * @return the service shape ID, or {@code null} if none is configured yet
         */
        public ShapeId serviceId() {
            return configBuilder().context().get(SERVICE_ID);
        }

        @Deprecated
        public ShapeId service() {
            return serviceId();
        }
    }

    private static final class DynamicApiService implements ApiService {
        private final Schema schema;
        private DynamicClient client;

        private DynamicApiService(Schema schema) {
            this.schema = schema;
        }

        private void bind(DynamicClient client) {
            this.client = client;
        }

        @Override
        public Schema schema() {
            return schema;
        }

        @Override
        public ApiOperation<StructDocument, StructDocument> getOperation(ShapeId id) {
            return client.getApiOperation(id);
        }
    }
}
