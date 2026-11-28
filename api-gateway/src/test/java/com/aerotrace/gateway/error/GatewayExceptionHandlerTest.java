package com.aerotrace.gateway.error;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.stream.Stream;
import org.apache.hc.client5.http.ConnectTimeoutException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

class GatewayExceptionHandlerTest {

  private final GatewayExceptionHandler handler = new GatewayExceptionHandler();

  /** Only a 503 means "no instance"; any other server error raised in the gateway is a fault. */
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

  /** Includes the causes a test cannot provoke reliably over a real network. */
  static Stream<Arguments> ioFailures() {
    return Stream.of(
        Arguments.of(new ConnectException("secret-host"), HttpStatus.SERVICE_UNAVAILABLE),
        // A SocketTimeoutException too, but nothing was sent yet.
        Arguments.of(new ConnectTimeoutException("secret-host"), HttpStatus.SERVICE_UNAVAILABLE),
        Arguments.of(new NoRouteToHostException("secret-host"), HttpStatus.SERVICE_UNAVAILABLE),
        Arguments.of(new UnknownHostException("secret-host"), HttpStatus.SERVICE_UNAVAILABLE),
        Arguments.of(new SocketTimeoutException("secret-host"), HttpStatus.GATEWAY_TIMEOUT),
        Arguments.of(new SocketException("secret-host reset"), HttpStatus.BAD_GATEWAY),
        Arguments.of(new IOException("secret-host"), HttpStatus.BAD_GATEWAY));
  }

  @ParameterizedTest
  @MethodSource("ioFailures")
  void anIoFailureIsClassifiedByWhetherTheRequestCanHaveArrived(
      IOException cause, HttpStatus expected) {
    var response =
        handler.handleIoFailure(
            new ResourceAccessException("I/O error on POST request for \"secret-host\"", cause),
            new MockHttpServletRequest("POST", "/api/v1/scans"));

    assertThat(response.getStatusCode()).isEqualTo(expected);
    assertThat(response.getBody().status()).isEqualTo(expected.value());
    assertThat(response.getBody().code()).isEqualTo(expected.name());
    assertThat(response.getBody().message()).doesNotContain("secret-host");
    // Only an undelivered request may be described as one to try again.
    if (expected != HttpStatus.SERVICE_UNAVAILABLE) {
      assertThat(response.getBody().message())
          .contains("may still have been processed")
          .doesNotContainIgnoringCase("again", "retry");
    }
  }
}
