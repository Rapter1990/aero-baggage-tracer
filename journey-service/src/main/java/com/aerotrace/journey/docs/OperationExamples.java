package com.aerotrace.journey.docs;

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
              "POST /api/v1/bags",
              new Examples(
                  """
              {"success":true,"data":{"bagTag":"9900000001","registeredAt":"2026-11-14T10:15:30.123Z","l\
              egs":[{"legNo":1,"flightNumber":"TK1981","origin":"IST","destination":"FRA","departureAt":\
              "2026-11-14T12:00:00Z","arrivalAt":"2026-11-14T15:00:00Z"}]},"timestamp":"2026-11-14T10:15\
              :30.123Z"}\
              """,
                  """
              {"code":"VALIDATION_ERROR","message":"Request validation failed","status":400,"path":"/api\
              /v1/bags","validationErrors":{"bagTag":"must be a 10-digit IATA bag tag"},"timestamp":"202\
              6-11-14T10:15:30.123Z","correlationId":"b6c1d1e0-3a4f-4f0e-9d2a-5d7f0c2f8a11"}\
              """,
                  null)),
          Map.entry(
              "GET /api/v1/bags/{bagTag}/journey",
              new Examples(
                  """
              {"success":true,"data":{"bagTag":"9900000001","latestState":{"scanId":"0b6e1c52-6f4d-4d43-\
              9d2c-1a1f0a7c9e10","airport":"IST","checkpoint":"CHECK_IN","occurredAt":"2026-11-14T10:15:\
              30.123Z"},"itinerary":[{"legNo":1,"flightNumber":"TK1981","origin":"IST","destination":"FR\
              A","departureAt":"2026-11-14T12:00:00Z","arrivalAt":"2026-11-14T15:00:00Z"}],"history":[{"\
              scanId":"0b6e1c52-6f4d-4d43-9d2c-1a1f0a7c9e10","protocol":"BARCODE","airport":"IST","check\
              point":"CHECK_IN","deviceSequence":1,"occurredAt":"2026-11-14T10:15:30.123Z","deviceTimest\
              amp":"2026-11-14T10:15:30.123Z","sourceTimezone":"Europe/Istanbul","ingestedAt":"2026-11-1\
              4T10:15:30.123Z","lateEvent":false,"applied":true}],"historyTruncated":false},"timestamp":\
              "2026-11-14T10:15:30.123Z"}\
              """,
                  """
              {"code":"VALIDATION_ERROR","message":"Request validation failed","status":400,"path":"/api\
              /v1/bags/123/journey","validationErrors":{"bagTag":"must be a 10-digit IATA bag tag"},"tim\
              estamp":"2026-11-14T10:15:30.123Z","correlationId":"b6c1d1e0-3a4f-4f0e-9d2a-5d7f0c2f8a11"}\
              """,
                  null)),
          Map.entry(
              "POST /api/v1/scans",
              new Examples(
                  """
              {"success":true,"data":{"scanId":"0b6e1c52-6f4d-4d43-9d2c-1a1f0a7c9e10","bagTag":"99000000\
              01","status":"QUEUED","lateEvent":false,"duplicate":false},"timestamp":"2026-11-14T10:15:3\
              0.123Z"}\
              """,
                  """
              {"code":"VALIDATION_ERROR","message":"The Idempotency-Key header is required (1-128 visibl\
              e characters)","status":400,"path":"/api/v1/scans","validationErrors":{},"timestamp":"2026\
              -11-14T10:15:30.123Z","correlationId":"b6c1d1e0-3a4f-4f0e-9d2a-5d7f0c2f8a11"}\
              """,
                  """
              {"code":"VERSION_CONFLICT","message":"The Idempotency-Key was already used for a different\
               scan","status":409,"path":"/api/v1/scans","validationErrors":{},"timestamp":"2026-11-14T1\
              0:15:30.123Z","correlationId":"b6c1d1e0-3a4f-4f0e-9d2a-5d7f0c2f8a11"}\
              """)));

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
