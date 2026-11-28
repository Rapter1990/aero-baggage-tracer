package com.aerotrace.gateway.error;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.client.HttpServerErrorException;

/** Only a 503 means "no instance"; any other server error raised in the gateway is a fault. */
class GatewayExceptionHandlerTest {

  private final GatewayExceptionHandler handler = new GatewayExceptionHandler();

  @ParameterizedTest
  @EnumSource(
      value = HttpStatus.class,
      names = {"INTERNAL_SERVER_ERROR", "BAD_GATEWAY", "GATEWAY_TIMEOUT"})
  void otherServerErrorsStayInternalErrors(HttpStatus status) {
    var response =
        handler.handleServerError(
            new HttpServerErrorException(status, "secret-host refused"),
            new MockHttpServletRequest("GET", "/api/v1/bags"));

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
    assertThat(response.getBody().code()).isEqualTo("INTERNAL_ERROR");
    assertThat(response.getBody().message()).doesNotContain("secret-host");
  }
}
