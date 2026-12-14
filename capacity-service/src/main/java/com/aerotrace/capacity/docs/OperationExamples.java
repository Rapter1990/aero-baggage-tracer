package com.aerotrace.capacity.docs;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.examples.Example;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import java.util.Map;

/**
 * The success, validation and conflict examples of the operations, added to the generated
 * definition. A 400 or 409 listed here replaces the one of the controller method. Values are
 * illustrative.
 */
final class OperationExamples {

  private static final String ERROR_REF = "#/components/schemas/ApiError";

  /** {@code null} where the operation has no such answer, or documents it on the method. */
  private record Examples(String success, String invalid, String conflict) {}

  private static final Map<String, Examples> BY_OPERATION =
      Map.ofEntries(
          Map.entry(
              "POST /api/v1/capacity/reservations",
              new Examples(
                  """
              {"success":true,"data":{"reservationId":"0b6e1c52-6f4d-4d43-9d2c-1a1f0a7c9e10","status":"H\
              ELD"},"timestamp":"2026-11-14T10:15:30.123Z"}\
              """,
                  null,
                  null)),
          Map.entry(
              "DELETE /api/v1/capacity/reservations/{id}",
              new Examples(
                  null,
                  """
              {"code":"VALIDATION_ERROR","message":"Request validation failed","status":400,"path":"/api\
              /v1/capacity/reservations/abc","validationErrors":{"id":"has an invalid format"},"timestam\
              p":"2026-11-14T10:15:30.123Z","correlationId":"b6c1d1e0-3a4f-4f0e-9d2a-5d7f0c2f8a11"}\
              """,
                  null)),
          Map.entry(
              "PUT /api/v1/capacity/reservations/{id}/confirmation",
              new Examples(
                  """
              {"success":true,"data":{"reservationId":"0b6e1c52-6f4d-4d43-9d2c-1a1f0a7c9e10","status":"C\
              ONFIRMED"},"timestamp":"2026-11-14T10:15:30.123Z"}\
              """,
                  """
              {"code":"VALIDATION_ERROR","message":"Request validation failed","status":400,"path":"/api\
              /v1/capacity/reservations/abc/confirmation","validationErrors":{"id":"has an invalid forma\
              t"},"timestamp":"2026-11-14T10:15:30.123Z","correlationId":"b6c1d1e0-3a4f-4f0e-9d2a-5d7f0c\
              2f8a11"}\
              """,
                  """
              {"code":"ILLEGAL_TRANSITION","message":"The reservation is already released","status":409,\
              "path":"/api/v1/capacity/reservations/0b6e1c52-6f4d-4d43-9d2c-1a1f0a7c9e10/confirmation","\
              validationErrors":{},"timestamp":"2026-11-14T10:15:30.123Z","correlationId":"b6c1d1e0-3a4f\
              -4f0e-9d2a-5d7f0c2f8a11"}\
              """)),
          Map.entry(
              "PUT /api/v1/capacity/resources/{id}",
              new Examples(
                  """
              {"success":true,"data":{"resourceId":"LEG-1","totalSlots":10,"remainingSlots":9,"createdBy\
              ":"00000000-0000-4000-8000-000000000001","createdAt":"2026-11-14T10:15:30.123Z","updatedBy\
              ":"00000000-0000-4000-8000-000000000002","updatedAt":"2026-11-14T10:15:30.123Z"},"timestam\
              p":"2026-11-14T10:15:30.123Z"}\
              """,
                  """
              {"code":"VALIDATION_ERROR","message":"Request validation failed","status":400,"path":"/api\
              /v1/capacity/resources/LEG-1","validationErrors":{"totalSlots":"must be greater than or eq\
              ual to 0"},"timestamp":"2026-11-14T10:15:30.123Z","correlationId":"b6c1d1e0-3a4f-4f0e-9d2a\
              -5d7f0c2f8a11"}\
              """,
                  null)),
          Map.entry(
              "GET /api/v1/capacity/resources/{id}",
              new Examples(
                  """
              {"success":true,"data":{"resourceId":"LEG-1","totalSlots":10,"remainingSlots":9,"createdBy\
              ":"00000000-0000-4000-8000-000000000001","createdAt":"2026-11-14T10:15:30.123Z","updatedBy\
              ":"00000000-0000-4000-8000-000000000002","updatedAt":"2026-11-14T10:15:30.123Z"},"timestam\
              p":"2026-11-14T10:15:30.123Z"}\
              """,
                  """
              {"code":"VALIDATION_ERROR","message":"The resource id must be 1 to 64 of letters, digits, \
              . _ -","status":400,"path":"/api/v1/capacity/resources/bad!id","validationErrors":{},"time\
              stamp":"2026-11-14T10:15:30.123Z","correlationId":"b6c1d1e0-3a4f-4f0e-9d2a-5d7f0c2f8a11"}\
              """,
                  null)),
          Map.entry(
              "GET /api/v1/capacity/resources",
              new Examples(
                  """
              {"success":true,"data":[{"resourceId":"LEG-1","totalSlots":10,"remainingSlots":9,"createdB\
              y":"00000000-0000-4000-8000-000000000001","createdAt":"2026-11-14T10:15:30.123Z","updatedB\
              y":"00000000-0000-4000-8000-000000000002","updatedAt":"2026-11-14T10:15:30.123Z"}],"timest\
              amp":"2026-11-14T10:15:30.123Z"}\
              """,
                  """
              {"code":"VALIDATION_ERROR","message":"Request validation failed","status":400,"path":"/api\
              /v1/capacity/resources","validationErrors":{"page":"has an invalid format"},"timestamp":"2\
              026-11-14T10:15:30.123Z","correlationId":"b6c1d1e0-3a4f-4f0e-9d2a-5d7f0c2f8a11"}\
              """,
                  null)));

  private OperationExamples() {}

  static void apply(OpenAPI openApi) {
    openApi
        .getPaths()
        .forEach(
            (path, item) ->
                item.readOperationsMap()
                    .forEach(
                        (method, operation) -> {
                          Examples examples = BY_OPERATION.get(method + " " + path);
                          if (examples != null) {
                            add(operation, examples);
                          }
                        }));
  }

  private static void add(Operation operation, Examples examples) {
    if (examples.success() != null) {
      operation.getResponses().entrySet().stream()
          .filter(response -> response.getKey().startsWith("2"))
          .forEach(response -> addExample(response.getValue(), examples.success()));
    }
    addError(operation, "400", "A value breaks a rule", examples.invalid());
    addError(operation, "409", "The request conflicts with the current state", examples.conflict());
  }

  private static void addError(
      Operation operation, String status, String description, String json) {
    if (json == null) {
      return;
    }
    ApiResponse response = operation.getResponses().get(status);
    if (response == null) {
      response = new ApiResponse().description(description);
      operation.getResponses().addApiResponse(status, response);
    }
    // springdoc fills an undeclared body with the success type; an error is always an ApiError.
    response.setContent(
        new Content()
            .addMediaType(
                org.springframework.http.MediaType.APPLICATION_JSON_VALUE,
                new MediaType().schema(new Schema<>().$ref(ERROR_REF))));
    addExample(response, json);
  }

  private static void addExample(ApiResponse response, String json) {
    if (response.getContent() == null) {
      return;
    }
    try {
      Object value = new ObjectMapper().readTree(json);
      response
          .getContent()
          .values()
          .forEach(media -> media.addExamples("default", new Example().value(value)));
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("Invalid OpenAPI example", e);
    }
  }
}
