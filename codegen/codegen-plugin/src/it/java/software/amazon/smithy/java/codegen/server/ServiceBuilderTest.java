/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.codegen.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;
import smithy.java.codegen.server.only.test.model.Beer;
import smithy.java.codegen.server.only.test.model.EchoHandlerInput;
import smithy.java.codegen.server.only.test.model.EchoHandlerOutput;
import smithy.java.codegen.server.only.test.model.EchoInput;
import smithy.java.codegen.server.only.test.model.EchoOutput;
import smithy.java.codegen.server.only.test.model.EchoPayload;
import smithy.java.codegen.server.only.test.model.GetBeerInput;
import smithy.java.codegen.server.only.test.model.GetBeerOutput;
import smithy.java.codegen.server.only.test.model.GetErrorInput;
import smithy.java.codegen.server.only.test.model.GetErrorOutput;
import smithy.java.codegen.server.only.test.model.MissingInput;
import smithy.java.codegen.server.only.test.model.MissingOutput;
import smithy.java.codegen.server.only.test.model.UnimplementedInput;
import smithy.java.codegen.server.only.test.model.UnimplementedOutput;
import smithy.java.codegen.server.only.test.service.TestService;
import software.amazon.smithy.java.server.Operation;
import software.amazon.smithy.java.server.RequestContext;
import software.amazon.smithy.java.server.Service;
import software.amazon.smithy.model.shapes.ShapeId;

public class ServiceBuilderTest {

    /** One class implements the whole generated service interface. */
    private static final class TestServiceImpl implements TestService {
        @Override
        public EchoOutput echo(EchoInput input, RequestContext context) {
            var output = input.getValue().toBuilder().echoCount(input.getValue().getEchoCount() + 1).build();
            return EchoOutput.builder().value(output).build();
        }

        @Override
        public GetBeerOutput getBeer(GetBeerInput input, RequestContext context) {
            return GetBeerOutput.builder()
                    .value(List.of(Beer.builder().id(input.getId()).name("TestBeer").build()))
                    .build();
        }

        @Override
        public GetErrorOutput getError(GetErrorInput input, RequestContext context) {
            throw new IllegalStateException(input.getMessage());
        }

        @Override
        public EchoHandlerOutput echoHandler(EchoHandlerInput input, RequestContext context) {
            return EchoHandlerOutput.builder().value(tagged("echoHandler")).build();
        }

        @Override
        public MissingOutput missing(MissingInput input, RequestContext context) {
            return MissingOutput.builder().value(tagged("missing")).build();
        }

        @Override
        public UnimplementedOutput unimplemented(UnimplementedInput input, RequestContext context) {
            return UnimplementedOutput.builder().value(tagged("unimplemented")).build();
        }
    }

    private static EchoPayload tagged(String tag) {
        return EchoPayload.builder().string(tag).build();
    }

    private static void assertRoutes(Service service) {
        Operation<GetBeerInput, GetBeerOutput> getBeer = service.getOperation("GetBeer");
        assertThat(getBeer.name()).isEqualTo("GetBeer");
        var output = getBeer.handler().handle(GetBeerInput.builder().id(1).build(), null);
        assertThat(output.getValue())
                .hasSize(1)
                .containsExactly(Beer.builder().id(1L).name("TestBeer").build());

        Operation<EchoInput, EchoOutput> echo = service.getOperation("Echo");
        assertThat(echo.name()).isEqualTo("Echo");
        var echoOutput = echo.handler()
                .handle(EchoInput.builder().value(EchoPayload.builder().string("A").build()).build(), null);
        assertThat(echoOutput.getValue().getEchoCount()).isEqualTo(1);
        assertThat(echoOutput.getValue().getString()).isEqualTo("A");
        assertThat(service.getAllOperations()).hasSize(6);
        assertThat(service.schema()).isSameAs(TestService.$SCHEMA);

        // Operations whose names collide with the builder's own identifiers still get their own handlers.
        Operation<EchoHandlerInput, EchoHandlerOutput> echoHandler = service.getOperation("EchoHandler");
        assertThat(echoHandler.handler().handle(EchoHandlerInput.builder().build(), null).getValue().getString())
                .isEqualTo("echoHandler");
        Operation<MissingInput, MissingOutput> missing = service.getOperation("Missing");
        assertThat(missing.handler().handle(MissingInput.builder().build(), null).getValue().getString())
                .isEqualTo("missing");
        Operation<UnimplementedInput, UnimplementedOutput> unimplemented = service.getOperation("Unimplemented");
        assertThat(unimplemented.handler().handle(UnimplementedInput.builder().build(), null).getValue().getString())
                .isEqualTo("unimplemented");
    }

    @Test
    void theGeneratedServiceCarriesTheFeaturesItsModelDeclares() {
        var service = TestService.create(new TestServiceImpl());
        String namespace = "smithy.java.codegen.server.only.test#";
        // The policy the code generator was told the service is for.
        assertThat(service.policyId()).isEqualTo("example.standard");
        var features = service.modelFeatures();
        // Sorted by feature and then by the shape that carries the trait.
        assertThat(features).extracting(f -> f.feature() + " " + f.shape().getName())
                .containsExactly(
                        "smithy.java.codegen.test#audit TestService",
                        "smithy.java.codegen.test#rateLimit Echo",
                        "smithy.java.codegen.test#rateLimit TestService");

        // Mapped by the featureTraits setting; an annotation trait's value is an empty document.
        var audit = features.get(0);
        assertThat(audit.trait()).isEqualTo(ShapeId.from(namespace + "audited"));
        assertThat(audit.operations()).hasSize(6);
        assertThat(audit.value().asStringMap()).isEmpty();

        // Mapped by the meta-trait on the trait's definition. The closest declaration wins: Echo carries its own.
        var onEcho = features.get(1);
        assertThat(onEcho.operations()).extracting(ShapeId::getName)
                .containsExactly("Echo");
        assertThat(onEcho.value().getMember("requestsPerSecond").asInteger()).isEqualTo(20);
        assertThat(onEcho.value().getMember("burst").asInteger()).isEqualTo(5);
        assertThat(onEcho.value().getMember("tags").asList()).extracting(d -> d.asString())
                .containsExactly("a\"b", "c");
        // The value arrives as it was written: a number beyond a long, a decimal beyond a double, and nulls.
        assertThat(onEcho.value().getMember("big").asBigInteger())
                .isEqualTo(new BigInteger("9223372036854775808"));
        assertThat(onEcho.value().getMember("precise").asBigDecimal())
                .isEqualTo(new BigDecimal("0.1234567890123456789012345"));
        var extra = onEcho.value().getMember("extra");
        assertThat(extra.asStringMap()).containsKey("mode");
        assertThat(extra.getMember("mode")).isNull();
        assertThat(extra.getMember("items").asList()).hasSize(2);
        assertThat(extra.getMember("items").asList().get(0)).isNull();
        assertThat(extra.getMember("items").asList().get(1).asInteger()).isEqualTo(1);
        var onService = features.get(2);
        assertThat(onService.operations()).extracting(ShapeId::getName)
                .containsExactly("EchoHandler", "GetBeer", "GetError", "Missing", "Unimplemented");
        assertThat(onService.value().getMember("requestsPerSecond").asInteger()).isEqualTo(200);
        assertThat(onService.value().getMember("burst")).isNull();
    }

    @Test
    void createBindsAnImplementationOfTheInterface() {
        assertRoutes(TestService.create(new TestServiceImpl()));
    }

    @Test
    void builderBindsOneHandlerPerOperation() {
        var impl = new TestServiceImpl();
        assertRoutes(TestService.builder()
                .echo(impl::echo)
                .getBeer((input, context) -> impl.getBeer(input, context))
                .getError(impl::getError)
                .echoHandler(impl::echoHandler)
                .missing(impl::missing)
                .unimplemented(impl::unimplemented)
                .build());
    }

    @Test
    void buildListsOperationsWithoutAHandler() {
        assertThatThrownBy(() -> TestService.builder().echo((input, context) -> null).build())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("GetBeer")
                .hasMessageContaining("GetError")
                .hasMessageContaining("unimplemented");
    }

    @Test
    void unimplementedOperationsFailWhenCalled() {
        var service = TestService.builder()
                .echo((input, context) -> null)
                .unimplemented("GetBeer", "GetError", "EchoHandler", "Missing", "Unimplemented")
                .build();
        Operation<GetBeerInput, GetBeerOutput> getBeer = service.getOperation("GetBeer");
        assertThatThrownBy(() -> getBeer.handler().handle(GetBeerInput.builder().id(1).build(), null))
                .isInstanceOf(UnsupportedOperationException.class)
                .hasMessageContaining("GetBeer");
    }

    @Test
    void unknownOperation() {
        assertThatThrownBy(() -> TestService.create(new TestServiceImpl()).getOperation("UnknownOperation"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
