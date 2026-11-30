package com.aerotrace.gateway.error;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import jakarta.servlet.ServletException;
import java.io.EOFException;
import java.io.IOException;
import java.util.stream.Stream;
import org.apache.catalina.connector.ClientAbortException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.util.DisconnectedClientHelper;

class UnfinishedAnswerResolverTest {

  private final UnfinishedAnswerResolver resolver = new UnfinishedAnswerResolver();

  private static MockHttpServletResponse committed() {
    var response = new MockHttpServletResponse();
    response.setCommitted(true);
    return response;
  }

  private ModelAndView resolve(MockHttpServletResponse response, Exception ex) {
    return resolver.resolveException(
        new MockHttpServletRequest("GET", "/api/v1/bags"), response, null, ex);
  }

  static Stream<Exception> downstreamFailures() {
    return Stream.of(
        // Spring would read these two as a client that went away.
        new EOFException("Unexpected end of ZLIB input stream"),
        new IOException("Connection reset by peer"),
        // And these would reach the catch-all, which writes an error body.
        new IllegalStateException("conversion failed"),
        new ServletException(new AssertionError("an Error, as the dispatcher wraps it")));
  }

  @ParameterizedTest
  @MethodSource("downstreamFailures")
  void anyOtherFailureAfterSendingIsThrownOnInAFormSpringCannotDrop(Exception failure) {
    Throwable thrown = catchThrowable(() -> resolve(committed(), failure));

    assertThat(thrown)
        .isInstanceOf(UnfinishedAnswerResolver.AnswerLeftUnfinishedException.class)
        .hasNoCause();
    assertThat(DisconnectedClientHelper.isClientDisconnectedException(thrown)).isFalse();
  }

  @Test
  void aClientThatReallyLeftIsSimplyDone() {
    var abort = new ClientAbortException(new IOException("Broken pipe"));

    assertThat(resolve(committed(), abort)).isNotNull();
    assertThat(resolve(committed(), new ServletException(abort))).isNotNull();
  }

  @Test
  void beforeAnythingIsSentTheFailureIsLeftToTheExceptionHandlers() {
    assertThat(resolve(new MockHttpServletResponse(), new EOFException("early"))).isNull();
  }
}
