/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.aws.client.auth.scheme.s3express;

import java.util.ServiceLoader;
import software.amazon.smithy.java.client.core.AutoClientPlugin;
import software.amazon.smithy.java.client.core.ClientConfig;
import software.amazon.smithy.java.client.core.auth.scheme.AuthScheme;
import software.amazon.smithy.java.rulesengine.RulesEngineSettings;
import software.amazon.smithy.java.rulesengine.RulesEngineTraits;
import software.amazon.smithy.rulesengine.language.syntax.Identifier;
import software.amazon.smithy.rulesengine.language.syntax.parameters.Parameters;

/**
 * Wires up everything an S3 client needs to use the {@code aws.auth#sigv4S3express} auth scheme.
 *
 * <p>Registers, in {@link Phase#DEFAULTS}:
 *
 * <ul>
 *     <li>{@link S3ExpressAuthScheme} — but only when a {@link CreateSessionCallback} has been
 *         registered on the client config under
 *         {@link S3ExpressContext#CREATE_SESSION_CALLBACK}. The plugin does not own the
 *         callback construction because the callback typically closes over the generated
 *         S3 client itself (chicken-and-egg).</li>
 *     <li>{@link S3ExpressBucketInterceptor} — schema-driven, schema-shape-agnostic; reads
 *         the {@code Bucket} member off any operation input.</li>
 *     <li>{@link S3ExpressChecksumInterceptor} — defaults to CRC32 for any S3 Express request
 *         whose operation declares the flexible-checksum trait and whose body is replayable.</li>
 *     <li>{@link S3VirtualHostStyleInterceptor} — strips the redundant bucket segment from
 *         the request path when the resolved endpoint already places it in the host.</li>
 *     <li>{@link S3DisableExpressSessionAuthResolver} — env / profile precedence for the
 *         {@code DisableS3ExpressSessionAuth} setting.</li>
 * </ul>
 *
 * <p>Only applies to clients whose endpoint rules declare the {@code DisableS3ExpressSessionAuth} parameter (S3).
 * The parameters come from the compiled rules bytecode on the client config (generated clients) or the
 * {@code smithy.rules#endpointBdd} or {@code smithy.rules#endpointRuleSet} trait on the service schema (dynamic
 * clients). Other clients on the same classpath, including S3 Control, get none of these interceptors or the
 * auth scheme.
 *
 * <p>Idempotent — if {@link S3ExpressAuthScheme} is already registered, doesn't add it again.
 *
 * <p>Discovered via {@link ServiceLoader} as an {@link AutoClientPlugin}. Setting the
 * {@link S3ExpressContext#CREATE_SESSION_CALLBACK} on the client config is the opt-in signal:
 *
 * <pre>{@code
 * MyClient.builder()
 *     .putConfig(S3ExpressContext.CREATE_SESSION_CALLBACK, (bucket, baseCreds) -> ...)
 *     .build();
 * }</pre>
 */
public final class S3ExpressPlugin implements AutoClientPlugin {

    // S3's endpoint rules declare this parameter so users can turn off S3 Express session auth, and of the published
    // models only S3's rules declare it (S3 Control and the other S3 satellite services don't). Checking the declared
    // parameters is cheap, unlike scanning every rule, condition, and constant for the sigv4-s3express scheme name.
    private static final String S3_EXPRESS_PARAMETER = "DisableS3ExpressSessionAuth";
    private static final Identifier S3_EXPRESS_PARAMETER_ID = Identifier.of(S3_EXPRESS_PARAMETER);

    private static final int BUCKET_INTERCEPTOR = 1;
    private static final int CHECKSUM_INTERCEPTOR = 1 << 1;
    private static final int VIRTUAL_HOST_INTERCEPTOR = 1 << 2;

    @Override
    public Phase getPluginPhase() {
        return Phase.DEFAULTS;
    }

    @Override
    public void configureClient(ClientConfig.Builder config) {
        if (!declaresS3ExpressParameter(config)) {
            return;
        }

        int registered = registeredInterceptors(config);
        if ((registered & BUCKET_INTERCEPTOR) == 0) {
            config.addInterceptor(S3ExpressBucketInterceptor.INSTANCE);
        }
        if ((registered & CHECKSUM_INTERCEPTOR) == 0) {
            config.addInterceptor(S3ExpressChecksumInterceptor.INSTANCE);
        }
        if ((registered & VIRTUAL_HOST_INTERCEPTOR) == 0) {
            config.addInterceptor(S3VirtualHostStyleInterceptor.INSTANCE);
        }
        S3DisableExpressSessionAuthResolver.INSTANCE.configureClient(config);

        var callback = config.context().get(S3ExpressContext.CREATE_SESSION_CALLBACK);
        if (callback != null && !alreadyHasS3ExpressScheme(config)) {
            config.putSupportedAuthSchemes(new S3ExpressAuthScheme(callback));
        }
    }

    private static boolean declaresS3ExpressParameter(ClientConfig.Builder config) {
        // Generated clients load compiled rules into the context (their service schema doesn't carry the rules
        // traits). Every rules parameter is a non-temp register in the bytecode.
        var bytecode = config.context().get(RulesEngineSettings.BYTECODE);
        if (bytecode != null) {
            for (var register : bytecode.getRegisterDefinitions()) {
                if (!register.temp() && S3_EXPRESS_PARAMETER.equals(register.name())) {
                    return true;
                }
            }
            return false;
        }

        // Dynamic clients keep the rules traits on the service schema.
        var service = config.service();
        if (service == null) {
            return false;
        }
        var schema = service.schema();
        var bdd = schema.getTrait(RulesEngineTraits.BDD_TRAIT);
        if (bdd != null) {
            return hasS3ExpressParameter(bdd.getParameters());
        }
        // The rule set is parsed lazily and memoized on the trait, and the endpoint rules plugin parses it anyway.
        var ruleSet = schema.getTrait(RulesEngineTraits.ENDPOINT_RULESET_TRAIT);
        return ruleSet != null && hasS3ExpressParameter(ruleSet.getEndpointRuleSet().getParameters());
    }

    private static boolean hasS3ExpressParameter(Parameters parameters) {
        return parameters.get(S3_EXPRESS_PARAMETER_ID).isPresent();
    }

    private static int registeredInterceptors(ClientConfig.Builder config) {
        int result = 0;
        for (var i : config.interceptors()) {
            if (i == S3ExpressBucketInterceptor.INSTANCE) {
                result |= BUCKET_INTERCEPTOR;
            } else if (i == S3ExpressChecksumInterceptor.INSTANCE) {
                result |= CHECKSUM_INTERCEPTOR;
            } else if (i == S3VirtualHostStyleInterceptor.INSTANCE) {
                result |= VIRTUAL_HOST_INTERCEPTOR;
            }
        }
        return result;
    }

    private static boolean alreadyHasS3ExpressScheme(ClientConfig.Builder config) {
        for (AuthScheme<?, ?> scheme : config.supportedAuthSchemes()) {
            if (scheme.schemeId().equals(S3ExpressAuthScheme.SCHEME_ID)) {
                return true;
            }
        }
        return false;
    }
}
