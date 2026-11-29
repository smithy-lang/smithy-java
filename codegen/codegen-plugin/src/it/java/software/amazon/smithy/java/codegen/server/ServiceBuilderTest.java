/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.codegen.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;
import smithy.java.codegen.server.only.test.model.Beer;
import smithy.java.codegen.server.only.test.model.EchoInput;
import smithy.java.codegen.server.only.test.model.EchoOutput;
import smithy.java.codegen.server.only.test.model.EchoPayload;
import smithy.java.codegen.server.only.test.model.GetBeerInput;
import smithy.java.codegen.server.only.test.model.GetBeerOutput;
import smithy.java.codegen.server.only.test.model.GetErrorInput;
import smithy.java.codegen.server.only.test.model.GetErrorOutput;
import smithy.java.codegen.server.only.test.service.TestService;
import software.amazon.smithy.java.server.Operation;
import software.amazon.smithy.java.server.RequestContext;
import software.amazon.smithy.java.server.Service;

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
        assertThat(service.getAllOperations()).hasSize(3);
        assertThat(service.schema()).isSameAs(TestService.$SCHEMA);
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
                .unimplemented("GetBeer", "GetError")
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
