package com.aerotrace.gateway.error;

import com.aerotrace.common.api.ApiError;
import com.aerotrace.common.error.BaseExceptionHandler;
import com.aerotrace.common.error.ErrorCode;
import com.aerotrace.common.logging.LogMasker;
import jakarta.servlet.http.HttpServletRequest;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import org.apache.hc.client5.http.ConnectTimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

/**
 * The shared error handling, plus the ways a proxied call can fail before there is an answer to
 * pass on:
 *
 * <ul>
 *   <li>{@code 503 SERVICE_UNAVAILABLE}: the request was not delivered, either because an {@code
 *       lb://} route has no instance (the load balancer filter reports that as an {@link
 *       HttpServerErrorException} with status 503) or because no connection to the instance could
 *       be opened.
 *   <li>{@code 504 GATEWAY_TIMEOUT}: connected, but no answer within the read timeout.
 *   <li>{@code 502 BAD_GATEWAY}: any other I/O failure, such as a connection that was closed or
 *       reset without an answer.
 * </ul>
 *
 * <p>After a 502 or 504 the service may have processed the request, so their messages must not
 * invite a retry. Proxied answers are passed through and never raised, so a downstream service's
 * own error statuses do not come here.
 *
 * <p>This lives in the gateway, not in {@link BaseExceptionHandler}: in other services the same
 * exceptions mean that one of their own outgoing calls failed, which stays {@code 500
 * INTERNAL_ERROR}.
 */
@RestControllerAdvice
class GatewayExceptionHandler extends BaseExceptionHandler {

  private static final Logger LOG = LoggerFactory.getLogger(GatewayExceptionHandler.class);
  private static final String UNAVAILABLE =
      "The service is temporarily unavailable. Try again shortly.";
  private static final String TIMED_OUT =
      "The service did not answer in time. The request may still have been processed.";
  private static final String NO_VALID_ANSWER =
      "The service did not give a valid answer. The request may still have been processed.";

  @ExceptionHandler(HttpServerErrorException.class)
  ResponseEntity<ApiError> handleServerError(
      HttpServerErrorException ex, HttpServletRequest request) {
    if (!ex.getStatusCode().isSameCodeAs(HttpStatus.SERVICE_UNAVAILABLE)) {
      return handleUnexpected(ex, request);
    }
    return downstreamFailure(ErrorCode.SERVICE_UNAVAILABLE, UNAVAILABLE, ex, request);
  }

  @ExceptionHandler(ResourceAccessException.class)
  ResponseEntity<ApiError> handleIoFailure(ResourceAccessException ex, HttpServletRequest request) {
    Throwable cause = ex.getCause();
    // First: the HTTP client's connect timeout is also a SocketTimeoutException.
    if (neverConnected(cause)) {
      return downstreamFailure(ErrorCode.SERVICE_UNAVAILABLE, UNAVAILABLE, ex, request);
    }
    if (cause instanceof SocketTimeoutException) {
      return downstreamFailure(ErrorCode.GATEWAY_TIMEOUT, TIMED_OUT, ex, request);
    }
    return downstreamFailure(ErrorCode.BAD_GATEWAY, NO_VALID_ANSWER, ex, request);
  }

  private static boolean neverConnected(Throwable cause) {
    return cause instanceof ConnectException
        || cause instanceof ConnectTimeoutException
        || cause instanceof NoRouteToHostException
        || cause instanceof UnknownHostException;
  }

  private static ResponseEntity<ApiError> downstreamFailure(
      ErrorCode code, String message, Exception ex, HttpServletRequest request) {
    // The cause (which service, at what address) is for the operator, not the client.
    LOG.warn("Downstream call failed ({}): {}", code, LogMasker.mask(ex.getMessage()));
    LOG.debug("Downstream call failure trace", ex);
    return ResponseEntity.status(code.httpStatus())
        .body(ApiError.of(code, message, request.getRequestURI()));
  }
}
