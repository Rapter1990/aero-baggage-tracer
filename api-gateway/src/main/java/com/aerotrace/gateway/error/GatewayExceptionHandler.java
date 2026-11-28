package com.aerotrace.gateway.error;

import com.aerotrace.common.api.ApiError;
import com.aerotrace.common.error.BaseExceptionHandler;
import com.aerotrace.common.error.ErrorCode;
import com.aerotrace.common.logging.LogMasker;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.client.HttpServerErrorException;

/**
 * The shared error handling, plus: an {@code lb://} route whose service has no instance is {@code
 * 503 SERVICE_UNAVAILABLE}. The load balancer filter reports that as an {@link
 * HttpServerErrorException} with status 503. Proxied answers are passed through and never raised,
 * so a downstream service's own error statuses do not come here.
 *
 * <p>This lives in the gateway, not in {@link BaseExceptionHandler}: in other services the same
 * exception means that one of their own outgoing calls failed, which stays {@code 500
 * INTERNAL_ERROR} instead of repeating the other service's status as their own.
 */
@RestControllerAdvice
class GatewayExceptionHandler extends BaseExceptionHandler {

  private static final Logger LOG = LoggerFactory.getLogger(GatewayExceptionHandler.class);
  private static final String UNAVAILABLE =
      "The service is temporarily unavailable. Try again shortly.";

  @ExceptionHandler(HttpServerErrorException.class)
  ResponseEntity<ApiError> handleServerError(
      HttpServerErrorException ex, HttpServletRequest request) {
    if (!ex.getStatusCode().isSameCodeAs(HttpStatus.SERVICE_UNAVAILABLE)) {
      return handleUnexpected(ex, request);
    }
    // The cause (which service has no instance) is for the operator, not the client.
    LOG.warn("Downstream service unavailable: {}", LogMasker.mask(ex.getMessage()));
    return ResponseEntity.status(ErrorCode.SERVICE_UNAVAILABLE.httpStatus())
        .body(ApiError.of(ErrorCode.SERVICE_UNAVAILABLE, UNAVAILABLE, request.getRequestURI()));
  }
}
