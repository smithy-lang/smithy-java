/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.codegen;

import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import software.amazon.smithy.codegen.core.CodegenException;
import software.amazon.smithy.codegen.core.Symbol;
import software.amazon.smithy.java.logging.InternalLogger;
import software.amazon.smithy.model.node.ObjectNode;
import software.amazon.smithy.model.node.StringNode;
import software.amazon.smithy.model.selector.Selector;
import software.amazon.smithy.model.shapes.ShapeId;
import software.amazon.smithy.utils.IoUtils;
import software.amazon.smithy.utils.SmithyInternalApi;
import software.amazon.smithy.utils.SmithyUnstableApi;
import software.amazon.smithy.utils.StringUtils;

/**
 * Settings for {@code JavaCodegenPlugin}.
 */
@SmithyUnstableApi
public final class JavaCodegenSettings {
    private static final InternalLogger LOGGER = InternalLogger.getLogger(JavaCodegenSettings.class);

    private static final String SERVICE = "service";
    private static final String NAME = "name";
    private static final String NAMESPACE = "namespace";
    private static final String HEADER_FILE = "headerFile";
    private static final String ADD_NULLNESS_ANNOTATIONS = "addNullnessAnnotations";
    private static final String DEFAULT_PROTOCOL = "protocol";
    private static final String TRANSPORT = "transport";
    private static final String DEFAULT_PLUGINS = "defaultPlugins";
    private static final String DEFAULT_SETTINGS = "defaultSettings";
    private static final String HTTP_CONFIG = "httpConfig";
    private static final String RELATIVE_DATE = "relativeDate";
    private static final String RELATIVE_VERSION = "relativeVersion";
    private static final String EDITION = "edition";
    private static final String RUNTIME_TRAITS = "runtimeTraits";
    private static final String RUNTIME_TRAITS_SELECTOR = "runtimeTraitsSelector";
    private static final String MODES = "modes";
    private static final String CLOSURE = "closure";
    private static final String INPUT_SUFFIX = "inputSuffix";
    private static final String OUTPUT_SUFFIX = "outputSuffix";
    private static final String FEATURE_TRAITS = "featureTraits";
    private static final String POLICY = "policy";

    // Legacy default name for types-only generation. Before types generation was driven by a shape
    // closure, it relied on a synthetic service named "TypesGenService", so the generated name
    // defaulted to that when none was configured. The name is unused by types-only output, but this
    // value is preserved so existing configs without a 'name' keep behaving as they did.
    private static final String LEGACY_TYPES_NAME = "TypesGenService";
    private static final List<String> PROPERTIES = List.of(
            SERVICE,
            NAME,
            NAMESPACE,
            HEADER_FILE,
            ADD_NULLNESS_ANNOTATIONS,
            DEFAULT_PROTOCOL,
            TRANSPORT,
            DEFAULT_PLUGINS,
            DEFAULT_SETTINGS,
            HTTP_CONFIG,
            RELATIVE_DATE,
            RELATIVE_VERSION,
            EDITION,
            RUNTIME_TRAITS,
            RUNTIME_TRAITS_SELECTOR,
            MODES,
            CLOSURE,
            INPUT_SUFFIX,
            OUTPUT_SUFFIX,
            FEATURE_TRAITS,
            POLICY);

    private final ShapeId service;
    private final String closure;
    private final String name;
    private final String packageNamespace;
    private final String header;
    private final boolean addNullnessAnnotations;
    private final ShapeId defaultProtocol;
    private final String transportName;
    private final ObjectNode transportSettings;
    private final List<String> defaultPlugins;
    private final List<String> defaultSettings;
    private final String relativeDate;
    private final String relativeVersion;
    private final SmithyJavaCodegenEdition edition;
    private final List<ShapeId> runtimeTraits;
    private final Selector runtimeTraitsSelector;
    private final ObjectNode httpConfig;
    private final Map<String, Set<Symbol>> generatedSymbols = new HashMap<>();
    private final String inputSuffix;
    private final String outputSuffix;
    private final Map<ShapeId, String> featureTraits;
    private final String policy;

    private JavaCodegenSettings(Builder builder) {
        this.service = builder.service;
        this.closure = builder.closure;
        this.name = StringUtils.capitalize(resolveName(builder.name, service));
        this.packageNamespace = Objects.requireNonNull(builder.packageNamespace);
        this.header = getHeader(builder.headerFilePath, builder.sourceLocation);
        this.addNullnessAnnotations = builder.addNullnessAnnotations;
        this.defaultProtocol = builder.defaultProtocol;
        this.transportName = builder.transportName;
        this.transportSettings = builder.transportSettings;
        this.defaultPlugins = new ArrayList<>(builder.defaultPlugins);
        this.defaultSettings = new ArrayList<>(builder.defaultSettings);
        this.relativeDate = builder.relativeDate;
        this.relativeVersion = builder.relativeVersion;
        this.edition = Objects.requireNonNullElse(builder.edition, SmithyJavaCodegenEdition.LATEST);
        this.runtimeTraits = Collections.unmodifiableList(builder.runtimeTraits);
        this.runtimeTraitsSelector = builder.runtimeTraitsSelector;
        this.httpConfig = builder.httpConfig;
        this.inputSuffix = builder.inputSuffix;
        this.outputSuffix = builder.outputSuffix;
        this.featureTraits = Collections.unmodifiableMap(new TreeMap<>(builder.featureTraits));
        this.policy = builder.policy;
    }

    // Resolves the generated name: an explicit name wins, otherwise the service name when a service
    // is set, otherwise the legacy types-only default (with a warning nudging callers to set one).
    private static String resolveName(String configuredName, ShapeId service) {
        if (configuredName != null) {
            return configuredName;
        }
        if (service != null) {
            return service.getName();
        }
        LOGGER.warn("No 'name' configured for types-only generation; defaulting to '{}'. Set the "
                + "'name' setting explicitly to silence this warning.", LEGACY_TYPES_NAME);
        return LEGACY_TYPES_NAME;
    }

    /**
     * Creates a settings object from a plugin settings node
     *
     * @param settingsNode Settings node to load
     * @return Parsed settings
     */
    public static JavaCodegenSettings fromNode(ObjectNode settingsNode) {
        var builder = new Builder();
        settingsNode.warnIfAdditionalProperties(PROPERTIES)
                .getStringMember(SERVICE, builder::service)
                .getStringMember(CLOSURE, builder::closure)
                .getStringMember(NAME, builder::name)
                .expectStringMember(NAMESPACE, builder::packageNamespace)
                .getStringMember(HEADER_FILE, builder::headerFilePath)
                .getBooleanMember(ADD_NULLNESS_ANNOTATIONS, builder::addNullnessAnnotations)
                .getStringMember(DEFAULT_PROTOCOL, builder::defaultProtocol)
                .getObjectMember(TRANSPORT, builder::transportNode)
                .getArrayMember(DEFAULT_PLUGINS, n -> n.expectStringNode().getValue(), builder::defaultPlugins)
                .getArrayMember(DEFAULT_SETTINGS, n -> n.expectStringNode().getValue(), builder::defaultSettings)
                .getStringMember(RELATIVE_DATE, builder::relativeDate)
                .getStringMember(RELATIVE_VERSION, builder::relativeVersion)
                .getStringMember(EDITION, builder::edition)
                .getArrayMember(RUNTIME_TRAITS, n -> n.expectStringNode().expectShapeId(), builder::runtimeTraits)
                .getStringMember(RUNTIME_TRAITS_SELECTOR, builder::runtimeTraitsSelector)
                .getObjectMember(HTTP_CONFIG, builder::httpConfig)
                .getStringMember(INPUT_SUFFIX, builder::inputSuffix)
                .getStringMember(OUTPUT_SUFFIX, builder::outputSuffix)
                .getObjectMember(FEATURE_TRAITS, builder::featureTraits)
                .getStringMember(POLICY, builder::policy);

        builder.sourceLocation(settingsNode.getSourceLocation().getFilename());
        return builder.build();
    }

    /**
     * Gets the primary service to generate.
     *
     * @return the configured service id.
     * @see #getService() for a non-throwing variant.
     */
    public ShapeId service() {
        if (service == null) {
            throw new CodegenException(
                    "No service is configured for this code generation because types-only generation "
                            + "has no primary service.");
        }
        return service;
    }

    /**
     * Gets the primary service to generate, if one is configured.
     *
     * <p>Types-only generation is driven by a shape closure and has no primary service, so this
     * returns an empty optional in that case.
     *
     * @return the configured service id, or empty if none is set.
     */
    public Optional<ShapeId> getService() {
        return Optional.ofNullable(service);
    }

    /**
     * Gets the id of a pre-authored shape closure to generate, if one was configured.
     *
     * <p>When set, generation is driven by the {@code shapeClosures} metadata entry with this id in
     * the model, rather than by an inline {@code selector}/{@code shapes} configuration.
     *
     * @return the configured shape closure id, or empty if none is set.
     */
    public Optional<String> getClosure() {
        return Optional.ofNullable(closure);
    }

    public String name() {
        return name;
    }

    public String packageNamespace() {
        return packageNamespace;
    }

    public String header() {
        return header;
    }

    public boolean addNullnessAnnotations() {
        return addNullnessAnnotations;
    }

    public ShapeId defaultProtocol() {
        return defaultProtocol;
    }

    public String transport() {
        return transportName;
    }

    public ObjectNode transportSettings() {
        return transportSettings;
    }

    /**
     * Fully-qualified class names of {@code ClientPlugin}s applied by default to generated clients.
     *
     * @return an unmodifiable view of the configured default plugins.
     */
    public List<String> defaultPlugins() {
        return Collections.unmodifiableList(defaultPlugins);
    }

    /**
     * Registers a {@code ClientPlugin} to apply by default to generated clients.
     *
     * <p>The plugin must have a public, zero-arg constructor. Integrations should call this from
     * {@link JavaCodegenIntegration#customizeSettings(CodeGenerationContext)}, which runs before the
     * client builder is generated; calling it later (for example from
     * {@link JavaCodegenIntegration#customizeSettings(CodeGenerationContext)}) has no effect because the default
     * plugins have already been read.
     *
     * @param pluginClass fully-qualified class name of the plugin to add.
     */
    public void addDefaultPlugin(String pluginClass) {
        defaultPlugins.add(pluginClass);
    }

    /**
     * Fully-qualified class names of {@code ClientSetting}s applied by default to generated client builders.
     *
     * @return an unmodifiable view of the configured default settings.
     */
    public List<String> defaultSettings() {
        return Collections.unmodifiableList(defaultSettings);
    }

    /**
     * Registers a {@code ClientSetting} to apply by default to generated client builders.
     *
     * <p>Integrations should call this from
     * {@link JavaCodegenIntegration#customizeSettings(CodeGenerationContext)}, which runs before the
     * client builder is generated; calling it later (for example from
     * {@link JavaCodegenIntegration#customizeSettings(CodeGenerationContext)}) has no effect because the default
     * settings have already been read.
     *
     * @param settingClass fully-qualified class name of the setting to add.
     */
    public void addDefaultSetting(String settingClass) {
        defaultSettings.add(settingClass);
    }

    /**
     * Registers {@code ClientSetting}s to apply by default to generated client builders.
     *
     * @param settingClasses fully-qualified class names of the settings to add.
     * @see #addDefaultSetting(String)
     */
    public void addDefaultSettings(Collection<String> settingClasses) {
        defaultSettings.addAll(settingClasses);
    }

    public String relativeDate() {
        return relativeDate;
    }

    public String relativeVersion() {
        return relativeVersion;
    }

    public SmithyJavaCodegenEdition edition() {
        return edition;
    }

    public List<ShapeId> runtimeTraits() {
        return runtimeTraits;
    }

    public Selector runtimeTraitsSelector() {
        return runtimeTraitsSelector;
    }

    public ObjectNode httpConfig() {
        return httpConfig;
    }

    public String inputSuffix() {
        return inputSuffix;
    }

    /**
     * The traits the {@code featureTraits} setting maps to server features: for each trait id, the feature's id.
     */
    public Map<ShapeId, String> featureTraits() {
        return featureTraits;
    }

    /** The id of the server policy the {@code policy} setting states for the generated service, or null. */
    public String policy() {
        return policy;
    }

    public String outputSuffix() {
        return outputSuffix;
    }

    @SmithyInternalApi
    public void addSymbol(Symbol symbol) {
        var symbols = generatedSymbols.computeIfAbsent(symbol.getNamespace(), k -> new HashSet<>());
        symbols.add(symbol);
    }

    @SmithyInternalApi
    public Set<Symbol> getGeneratedSymbolsPackage(String packageNamespace) {
        return generatedSymbols.getOrDefault(packageNamespace, Collections.emptySet());
    }

    private static String getHeader(String headerFile, String sourceLocation) {
        if (headerFile == null) {
            return null;
        }
        var file = new File(new File(sourceLocation).getParent(), headerFile);
        if (!file.exists()) {
            throw new CodegenException("Header file " + file.getAbsolutePath() + " does not exist.");
        }
        LOGGER.trace("Reading header file: {}", file.getAbsolutePath());
        return IoUtils.readUtf8File(file.getAbsolutePath());
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private ShapeId service;
        private String closure;
        private String name;
        private String packageNamespace;
        private String headerFilePath;
        private String sourceLocation;
        private boolean addNullnessAnnotations;
        private ShapeId defaultProtocol;
        private String transportName;
        private ObjectNode transportSettings;
        private final List<String> defaultPlugins = new ArrayList<>();
        private final List<String> defaultSettings = new ArrayList<>();
        private String relativeDate;
        private String relativeVersion;
        private SmithyJavaCodegenEdition edition;
        private final List<ShapeId> runtimeTraits = new ArrayList<>();
        private Selector runtimeTraitsSelector;
        private ObjectNode httpConfig;
        private String inputSuffix = "Input";
        private String outputSuffix = "Output";
        private final Map<ShapeId, String> featureTraits = new HashMap<>();
        private String policy;

        public Builder service(String string) {
            this.service = ShapeId.from(string);
            return this;
        }

        public Builder closure(String closure) {
            this.closure = closure;
            return this;
        }

        public Builder name(String name) {
            this.name = name;
            return this;
        }

        public Builder packageNamespace(String packageNamespace) {
            this.packageNamespace = packageNamespace;
            return this;
        }

        public Builder defaultProtocol(String protocol) {
            this.defaultProtocol = ShapeId.from(protocol);
            return this;
        }

        public Builder transportNode(ObjectNode transportNode) {
            if (transportNode.getMembers().size() > 1) {
                throw new CodegenException(
                        "Only a single transport can be configured at a time. Found "
                                + transportNode.getMembers().keySet());
            }
            transportName = transportNode.getMembers()
                    .keySet()
                    .stream()
                    .findFirst()
                    .map(StringNode::getValue)
                    .orElse(null);
            transportSettings = transportNode.expectObjectMember(transportName);
            return this;
        }

        public Builder headerFilePath(String headerFilePath) {
            this.headerFilePath = headerFilePath;
            return this;
        }

        public Builder sourceLocation(String sourceLocation) {
            this.sourceLocation = sourceLocation;
            return this;
        }

        public Builder addNullnessAnnotations(boolean addNullnessAnnotations) {
            this.addNullnessAnnotations = addNullnessAnnotations;
            return this;
        }

        public Builder defaultPlugins(List<String> strings) {
            this.defaultPlugins.addAll(strings);
            return this;
        }

        public Builder defaultSettings(List<String> nodes) {
            this.defaultSettings.addAll(nodes);
            return this;
        }

        public Builder relativeDate(String relativeDate) {
            if (!CodegenUtils.isISO8601Date(relativeDate)) {
                throw new IllegalArgumentException(
                        "Provided relativeDate: `"
                                + relativeDate
                                + "` does not match semver format.");
            }
            this.relativeDate = relativeDate;
            return this;
        }

        public Builder relativeVersion(String relativeVersion) {
            if (!CodegenUtils.isSemVer(relativeVersion)) {
                throw new IllegalArgumentException(
                        "Provided relativeVersion: `"
                                + relativeVersion
                                + "` does not match semver format.");
            }
            this.relativeVersion = relativeVersion;
            return this;
        }

        public Builder edition(String string) {
            this.edition = SmithyJavaCodegenEdition.valueOf(string.toUpperCase(Locale.ENGLISH));
            return this;
        }

        public Builder runtimeTraits(List<ShapeId> runtimeTraits) {
            this.runtimeTraits.addAll(runtimeTraits);
            return this;
        }

        public Builder runtimeTraitsSelector(String selector) {
            this.runtimeTraitsSelector = Selector.parse(selector);
            return this;
        }

        public Builder httpConfig(ObjectNode httpConfig) {
            this.httpConfig = httpConfig;
            return this;
        }

        public Builder inputSuffix(String inputSuffix) {
            this.inputSuffix = Objects.requireNonNull(inputSuffix, "inputSuffix");
            return this;
        }

        public Builder outputSuffix(String outputSuffix) {
            this.outputSuffix = Objects.requireNonNull(outputSuffix, "outputSuffix");
            return this;
        }

        /**
         * Traits that declare server features, by trait id, each with the id of its feature: for a trait whose
         * definition is somebody else's and cannot carry {@code smithy.java.server#feature}.
         */
        public Builder featureTraits(ObjectNode featureTraits) {
            for (var entry : featureTraits.getStringMap().entrySet()) {
                this.featureTraits.put(ShapeId.from(entry.getKey()), entry.getValue().expectStringNode().getValue());
            }
            return this;
        }

        /**
         * The id of the server policy the generated service states: a server that hosts the service runs under
         * that policy, which must then be present.
         */
        public Builder policy(String policy) {
            this.policy = Objects.requireNonNull(policy, "policy");
            return this;
        }

        public JavaCodegenSettings build() {
            return new JavaCodegenSettings(this);
        }
    }
}
