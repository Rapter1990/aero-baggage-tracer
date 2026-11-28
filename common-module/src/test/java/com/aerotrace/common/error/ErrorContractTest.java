package com.aerotrace.common.error;

import static org.assertj.core.api.Assertions.assertThat;

import com.aerotrace.common.api.ApiError;
import java.lang.reflect.Method;
import java.net.SocketTimeoutException;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.method.annotation.ExceptionHandlerMethodResolver;

class ErrorContractTest {

  private final BaseExceptionHandler handler = new BaseExceptionHandler();
  private final MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/bags");

  @SuppressWarnings("unused")
  private void endpoint(Object body) {}

  @Test
  void duplicateBagTagIsStable409() {
    // Given an ApiException for a duplicate bag tag
    var ex = new ApiException(ErrorCode.BAG_TAG_DUPLICATE, "Bag AB123456 already exists");
    MDC.put("correlationId", "corr-1");
    try {
      // When handled
      ResponseEntity<ApiError> response = handler.handleApiException(ex, request);

      // Then the contract is stable
      assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
      ApiError error = response.getBody();
      assertThat(error).isNotNull();
      assertThat(error.code()).isEqualTo("BAG_TAG_DUPLICATE");
      assertThat(error.message()).isEqualTo("Bag AB123456 already exists");
      assertThat(error.status()).isEqualTo(409);
      assertThat(error.path()).isEqualTo("/api/v1/bags");
      assertThat(error.correlationId()).isEqualTo("corr-1");
      assertThat(error.timestamp()).isNotNull();
    } finally {
      MDC.clear();
    }
  }

  @Test
  void everyErrorCodeHasAnErrorStatus() {
    for (ErrorCode code : ErrorCode.values()) {
      assertThat(code.httpStatus().value()).isBetween(400, 599);
    }
    assertThat(ErrorCode.ILLEGAL_TRANSITION.httpStatus()).isEqualTo(HttpStatus.CONFLICT);
    assertThat(ErrorCode.CAPACITY_EXCEEDED.httpStatus()).isEqualTo(HttpStatus.CONFLICT);
    assertThat(ErrorCode.UNAUTHENTICATED.httpStatus()).isEqualTo(HttpStatus.UNAUTHORIZED);
    assertThat(ErrorCode.ACCESS_DENIED.httpStatus()).isEqualTo(HttpStatus.FORBIDDEN);
    assertThat(ErrorCode.VALIDATION_ERROR.httpStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
  }

  @Test
  void searchCodesHaveTheirOwnStatusesAndAreNeverInferredFromOne() {
    assertThat(ErrorCode.SEARCH_UNAVAILABLE.httpStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    assertThat(ErrorCode.REINDEX_IN_PROGRESS.httpStatus()).isEqualTo(HttpStatus.CONFLICT);
    assertThat(ErrorCode.CURSOR_EXPIRED.httpStatus()).isEqualTo(HttpStatus.GONE);
    assertThat(ErrorCode.IDEMPOTENCY_KEY_REUSED.httpStatus())
        .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
    assertThat(ErrorCode.REPORT_TOO_LARGE.httpStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
    assertThat(ErrorCode.fromStatus(422)).isEqualTo(ErrorCode.REQUEST_REJECTED);
    // A bare status keeps its old mapping: these codes are only ever thrown explicitly.
    assertThat(ErrorCode.fromStatus(409)).isEqualTo(ErrorCode.VERSION_CONFLICT);
    assertThat(ErrorCode.fromStatus(503)).isEqualTo(ErrorCode.INTERNAL_ERROR);
    assertThat(ErrorCode.fromStatus(410)).isEqualTo(ErrorCode.REQUEST_REJECTED);
  }

  @Test
  void rateLimitedIsStable429AndMapsFromStatus() {
    assertThat(ErrorCode.RATE_LIMITED.httpStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    assertThat(ErrorCode.fromStatus(429)).isEqualTo(ErrorCode.RATE_LIMITED);
    assertThat(ErrorCode.fromStatus(400)).isEqualTo(ErrorCode.VALIDATION_ERROR);
    assertThat(ApiError.of(ErrorCode.RATE_LIMITED, "slow down", "/x").status()).isEqualTo(429);
    assertThat(ApiError.of(ErrorCode.RATE_LIMITED, "slow down", "/x").code())
        .isEqualTo("RATE_LIMITED");
  }

  @Test
  void missingCorrelationIdIsSimplyAbsent() {
    ApiError error = ApiError.of(ErrorCode.ILLEGAL_TRANSITION, "RESOLVED -> IN_TRANSIT", "/x");

    assertThat(error.correlationId()).isNull();
    assertThat(error.status()).isEqualTo(409);
  }

  @Test
  void unexpectedExceptionDoesNotLeakDetails() {
    ResponseEntity<ApiError> response =
        handler.handleUnexpected(new IllegalStateException("db password is hunter2"), request);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
    assertThat(response.getBody().message()).doesNotContain("hunter2");
    assertThat(response.getBody().code()).isEqualTo("INTERNAL_ERROR");
  }

  /**
   * In a service, this exception means one of its own outgoing calls failed. The other service's
   * status is not repeated as this service's own; only the gateway answers it as 503.
   */
  @Test
  void aServerErrorFromAServicesOwnOutgoingCallStaysAnInternalError() {
    var ex =
        new HttpServerErrorException(HttpStatus.SERVICE_UNAVAILABLE, "capacity-db-host is down");

    var chosen = new ExceptionHandlerMethodResolver(BaseExceptionHandler.class).resolveMethod(ex);
    ResponseEntity<ApiError> response = handler.handleUnexpected(ex, request);

    assertThat(chosen).isNotNull();
    assertThat(chosen.getName()).isEqualTo("handleUnexpected");
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
    assertThat(response.getBody().code()).isEqualTo("INTERNAL_ERROR");
    assertThat(response.getBody().message()).doesNotContain("capacity-db-host");
  }

  /** Likewise for a failed connection or a timeout: only the gateway answers 502, 503 or 504. */
  @Test
  void anIoFailureOfAServicesOwnOutgoingCallStaysAnInternalError() {
    var ex =
        new ResourceAccessException("capacity-db-host timed out", new SocketTimeoutException());

    var chosen = new ExceptionHandlerMethodResolver(BaseExceptionHandler.class).resolveMethod(ex);

    assertThat(chosen).isNotNull();
    assertThat(chosen.getName()).isEqualTo("handleUnexpected");
  }

  @Test
  void gatewayCodesHaveTheirStatusesAndAreNeverInferredFromOne() {
    assertThat(ErrorCode.SERVICE_UNAVAILABLE.httpStatus())
        .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    assertThat(ErrorCode.BAD_GATEWAY.httpStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
    assertThat(ErrorCode.GATEWAY_TIMEOUT.httpStatus()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
    for (int status : new int[] {502, 503, 504}) {
      assertThat(ErrorCode.fromStatus(status)).isEqualTo(ErrorCode.INTERNAL_ERROR);
    }
  }

  @Test
  void invalidInputListsEachFieldWithItsMessage() throws Exception {
    Method method = ErrorContractTest.class.getDeclaredMethod("endpoint", Object.class);
    var binding = new BeanPropertyBindingResult(new Object(), "body");
    binding.addError(new FieldError("body", "username", "must not be blank"));
    binding.addError(new FieldError("body", "password", "size must be between 12 and 72"));
    var ex = new MethodArgumentNotValidException(new MethodParameter(method, 0), binding);

    var response =
        handler.handleMethodArgumentNotValid(
            ex, new HttpHeaders(), HttpStatus.BAD_REQUEST, new ServletWebRequest(request));

    ApiError error = (ApiError) response.getBody();
    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(error.code()).isEqualTo("VALIDATION_ERROR");
    assertThat(error.validationErrors())
        .containsAllEntriesOf(
            Map.of("username", "must not be blank", "password", "size must be between 12 and 72"));
    assertThat(error.path()).isEqualTo("/api/v1/bags");
  }

  @Test
  void aRejectedValueIsNeverEchoedBack() throws Exception {
    Method method = ErrorContractTest.class.getDeclaredMethod("endpoint", Object.class);
    var binding = new BeanPropertyBindingResult(new Object(), "body");
    binding.addError(
        new FieldError("body", "password", "hunter2-secret", false, null, null, "too short"));
    var ex = new MethodArgumentNotValidException(new MethodParameter(method, 0), binding);

    var response =
        handler.handleMethodArgumentNotValid(
            ex, new HttpHeaders(), HttpStatus.BAD_REQUEST, new ServletWebRequest(request));

    assertThat(String.valueOf(response.getBody())).doesNotContain("hunter2-secret");
  }
}
