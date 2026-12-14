package com.aerotrace.search.docs;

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
              "POST /api/v1/admin/search/reindex",
              new Examples(
                  """
              {"success":true,"data":{"jobId":"0b6e1c52-6f4d-4d43-9d2c-1a1f0a7c9e10","status":"RUNNING",\
              "scope":"ALL","requestedBy":"00000000-0000-4000-8000-000000000001","startedAt":"2026-11-14\
              T10:15:30.123Z","finishedAt":null,"error":null,"results":{}},"timestamp":"2026-11-14T10:15\
              :30.123Z"}\
              """,
                  """
              {"code":"VALIDATION_ERROR","message":"Request validation failed","status":400,"path":"/api\
              /v1/admin/search/reindex","validationErrors":{"idempotencyKey":"must be 1 to 128 character\
              s"},"timestamp":"2026-11-14T10:15:30.123Z","correlationId":"b6c1d1e0-3a4f-4f0e-9d2a-5d7f0c\
              2f8a11"}\
              """,
                  """
              {"code":"REINDEX_IN_PROGRESS","message":"A rebuild is already running. Try again when it h\
              as finished.","status":409,"path":"/api/v1/admin/search/reindex","validationErrors":{},"ti\
              mestamp":"2026-11-14T10:15:30.123Z","correlationId":"b6c1d1e0-3a4f-4f0e-9d2a-5d7f0c2f8a11"\
              }\
              """)),
          Map.entry(
              "GET /api/v1/admin/search/reindex/{jobId}",
              new Examples(
                  """
              {"success":true,"data":{"jobId":"0b6e1c52-6f4d-4d43-9d2c-1a1f0a7c9e10","status":"SUCCEEDED\
              ","scope":"ALL","requestedBy":"00000000-0000-4000-8000-000000000001","startedAt":"2026-11-\
              14T10:15:30.123Z","finishedAt":"2026-11-14T10:15:30.123Z","error":null,"results":{}},"time\
              stamp":"2026-11-14T10:15:30.123Z"}\
              """,
                  """
              {"code":"VALIDATION_ERROR","message":"Request validation failed","status":400,"path":"/api\
              /v1/admin/search/reindex/abc","validationErrors":{"jobId":"is not a job id"},"timestamp":"\
              2026-11-14T10:15:30.123Z","correlationId":"b6c1d1e0-3a4f-4f0e-9d2a-5d7f0c2f8a11"}\
              """,
                  null)),
          Map.entry(
              "GET /api/v1/search/bags",
              new Examples(
                  """
              {"success":true,"data":{"items":[{"bagTag":"9900000001","updatedAt":"2026-11-14T10:15:30.1\
              23Z","latestScan":{"airport":"IST","checkpoint":"CHECK_IN","occurredAt":"2026-11-14T10:15:\
              30.123Z"},"legs":[{"legId":"7d0a4b6e-2c31-4f0a-9a57-2f6f7f0b1c22","flightNumber":"TK1981",\
              "airline":"TK","origin":"IST","destination":"FRA","departureAt":"2026-11-14T12:00:00Z","ri\
              skLevel":"HIGH","caseId":"0b6e1c52-6f4d-4d43-9d2c-1a1f0a7c9e10","caseState":"OPEN"}]}],"si\
              ze":20,"nextCursor":null,"hasMore":false},"timestamp":"2026-11-14T10:15:30.123Z"}\
              """,
                  """
              {"code":"VALIDATION_ERROR","message":"Request validation failed","status":400,"path":"/api\
              /v1/search/bags","validationErrors":{"size":"must be between 1 and 100"},"timestamp":"2026\
              -11-14T10:15:30.123Z","correlationId":"b6c1d1e0-3a4f-4f0e-9d2a-5d7f0c2f8a11"}\
              """,
                  null)),
          Map.entry(
              "GET /api/v1/search/index/status",
              new Examples(
                  """
              {"success":true,"data":{"lagEvents":0,"lagSeconds":0.0,"indexedThrough":"2026-11-14T10:15:\
              30.123Z","checkedAt":"2026-11-14T10:15:30.123Z","indexes":{"cases":{"read":"cases-v1","liv\
              e":["cases-v1"],"documents":1},"journeys":{"read":"journeys-v1","live":["journeys-v1"],"do\
              cuments":1}}},"timestamp":"2026-11-14T10:15:30.123Z"}\
              """,
                  null,
                  null)),
          Map.entry(
              "GET /api/v1/reports/airport/{iata}",
              new Examples(
                  """
              {"success":true,"data":{"airport":"IST","from":"2026-11-14T10:00:00Z","to":"2026-11-14T11:\
              00:00Z","indexedThrough":"2026-11-14T10:15:30.123Z","lagSeconds":0.0,"buckets":[{"hour":"2\
              026-11-14T10:00:00Z","riskyBags":2,"resolvedRecoveries":1,"retries":0,"meanResolutionSecon\
              ds":1800.0}],"totals":{"riskyBags":2,"resolvedRecoveries":1,"retries":0,"meanResolutionSec\
              onds":1800.0}},"timestamp":"2026-11-14T10:15:30.123Z"}\
              """,
                  """
              {"code":"VALIDATION_ERROR","message":"from and to must be whole UTC hours","status":400,"p\
              ath":"/api/v1/reports/airport/IST","validationErrors":{},"timestamp":"2026-11-14T10:15:30.\
              123Z","correlationId":"b6c1d1e0-3a4f-4f0e-9d2a-5d7f0c2f8a11"}\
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
