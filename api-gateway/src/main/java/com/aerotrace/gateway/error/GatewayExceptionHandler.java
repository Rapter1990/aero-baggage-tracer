package com.aerotrace.gateway.error;

import com.aerotrace.common.api.ApiError;
import com.aerotrace.common.correlation.CorrelationId;
import com.aerotrace.common.error.BaseExceptionHandler;
import com.aerotrace.common.error.ErrorCode;
import com.aerotrace.common.logging.LogMasker;
import com.aerotrace.gateway.ratelimit.RateLimitFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * The shared error handling, plus the ways a proxied call can fail. Before there is an answer to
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
 * <p>The service can also fail while its answer is being copied to the client. If nothing has been
 * sent yet, the gateway drops what it had of that answer and replies 504 or 502 as above. If part
 * of it is already on the way, no status can be changed and nothing may be added: the gateway
 * breaks the connection, so that the client cannot take the part for the whole answer.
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

  /** Headers the gateway itself has set by then, which an answer of its own keeps. */
  private static final List<String> GATEWAY_HEADERS =
      List.of(CorrelationId.HEADER, RateLimitFilter.REMAINING_HEADER);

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

  /**
   * A plain {@link IOException} is not the failure of the call itself (that is a {@link
   * ResourceAccessException}) but of reading or passing on the answer that followed it.
   */
  @ExceptionHandler(IOException.class)
  ResponseEntity<ApiError> handleBrokenAnswer(
      IOException ex, HttpServletRequest request, HttpServletResponse response) throws IOException {
    if (response.isCommitted()) {
      // Thrown on, so that the container closes the connection without ending the response
      // properly. Anything written here would be appended to the partial answer.
      LOG.warn(
          "An answer broke off after it had started; closing the connection: {}",
          LogMasker.mask(ex.getMessage()));
      throw ex;
    }
    discardPartialAnswer(response);
    return ex instanceof SocketTimeoutException
        ? downstreamFailure(ErrorCode.GATEWAY_TIMEOUT, TIMED_OUT, ex, request)
        : downstreamFailure(ErrorCode.BAD_GATEWAY, NO_VALID_ANSWER, ex, request);
  }

  /**
   * Removes the status, headers and body copied from the service so far, above all a {@code
   * Content-Length} that the gateway's own body would not match.
   */
  private static void discardPartialAnswer(HttpServletResponse response) {
    Map<String, String> keep = new LinkedHashMap<>();
    for (String name : GATEWAY_HEADERS) {
      String value = response.getHeader(name);
      if (value != null) {
        keep.put(name, value);
      }
    }
    response.reset();
    keep.forEach(response::setHeader);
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
