package com.aerotrace.recovery.docs;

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
              "POST /api/v1/recovery-cases",
              new Examples(
                  """
              {"success":true,"data":{"caseId":"0b6e1c52-6f4d-4d43-9d2c-1a1f0a7c9e10","bagTag":"99000000\
              01","legId":"7d0a4b6e-2c31-4f0a-9a57-2f6f7f0b1c22","state":"OPEN","version":1,"reason":"Mi\
              ssed connection","plannedAction":null,"assignedTo":null,"scannerAnomalyAt":null,"createdAt\
              ":"2026-11-14T10:15:30.123Z","updatedAt":"2026-11-14T10:15:30.123Z"},"timestamp":"2026-11-\
              14T10:15:30.123Z"}\
              """,
                  null,
                  null)),
          Map.entry(
              "GET /api/v1/recovery-cases",
              new Examples(
                  """
              {"success":true,"data":{"items":[{"caseId":"0b6e1c52-6f4d-4d43-9d2c-1a1f0a7c9e10","bagTag"\
              :"9900000001","legId":"7d0a4b6e-2c31-4f0a-9a57-2f6f7f0b1c22","state":"OPEN","version":1,"r\
              eason":"Missed connection","plannedAction":null,"assignedTo":null,"scannerAnomalyAt":null,\
              "createdAt":"2026-11-14T10:15:30.123Z","updatedAt":"2026-11-14T10:15:30.123Z"}],"page":0,"\
              size":20,"totalElements":1,"totalPages":1},"timestamp":"2026-11-14T10:15:30.123Z"}\
              """,
                  """
              {"code":"VALIDATION_ERROR","message":"Request validation failed","status":400,"path":"/api\
              /v1/recovery-cases","validationErrors":{"state":"has an invalid format"},"timestamp":"2026\
              -11-14T10:15:30.123Z","correlationId":"b6c1d1e0-3a4f-4f0e-9d2a-5d7f0c2f8a11"}\
              """,
                  null)),
          Map.entry(
              "PATCH /api/v1/recovery-cases/{id}/transitions",
              new Examples(
                  """
              {"success":true,"data":{"caseId":"0b6e1c52-6f4d-4d43-9d2c-1a1f0a7c9e10","bagTag":"99000000\
              01","legId":"7d0a4b6e-2c31-4f0a-9a57-2f6f7f0b1c22","state":"ASSESSING","version":2,"reason\
              ":"Missed connection","plannedAction":null,"assignedTo":null,"scannerAnomalyAt":null,"crea\
              tedAt":"2026-11-14T10:15:30.123Z","updatedAt":"2026-11-14T10:15:30.123Z"},"timestamp":"202\
              6-11-14T10:15:30.123Z"}\
              """,
                  """
              {"code":"VALIDATION_ERROR","message":"Request validation failed","status":400,"path":"/api\
              /v1/recovery-cases/0b6e1c52-6f4d-4d43-9d2c-1a1f0a7c9e10/transitions","validationErrors":{"\
              reason":"must not be blank"},"timestamp":"2026-11-14T10:15:30.123Z","correlationId":"b6c1d\
              1e0-3a4f-4f0e-9d2a-5d7f0c2f8a11"}\
              """,
                  null)),
          Map.entry(
              "PUT /api/v1/recovery-cases/{id}/assignment",
              new Examples(
                  """
              {"success":true,"data":{"caseId":"0b6e1c52-6f4d-4d43-9d2c-1a1f0a7c9e10","bagTag":"99000000\
              01","legId":"7d0a4b6e-2c31-4f0a-9a57-2f6f7f0b1c22","state":"ASSESSING","version":3,"reason\
              ":"Missed connection","plannedAction":null,"assignedTo":"00000000-0000-4000-8000-000000000\
              002","scannerAnomalyAt":null,"createdAt":"2026-11-14T10:15:30.123Z","updatedAt":"2026-11-1\
              4T10:15:30.123Z"},"timestamp":"2026-11-14T10:15:30.123Z"}\
              """,
                  """
              {"code":"VALIDATION_ERROR","message":"Request validation failed","status":400,"path":"/api\
              /v1/recovery-cases/0b6e1c52-6f4d-4d43-9d2c-1a1f0a7c9e10/assignment","validationErrors":{"a\
              ssignee":"must not be blank"},"timestamp":"2026-11-14T10:15:30.123Z","correlationId":"b6c1\
              d1e0-3a4f-4f0e-9d2a-5d7f0c2f8a11"}\
              """,
                  null)),
          Map.entry(
              "GET /api/v1/recovery-policy",
              new Examples(
                  """
              {"success":true,"data":{"minimumExpediteMinutes":5,"version":1},"timestamp":"2026-11-14T10\
              :15:30.123Z"}\
              """,
                  null,
                  null)),
          Map.entry(
              "PUT /api/v1/recovery-policy",
              new Examples(
                  """
              {"success":true,"data":{"minimumExpediteMinutes":60,"version":2},"timestamp":"2026-11-14T1\
              0:15:30.123Z"}\
              """,
                  """
              {"code":"VALIDATION_ERROR","message":"Request validation failed","status":400,"path":"/api\
              /v1/recovery-policy","validationErrors":{"minimumExpediteMinutes":"must be less than or eq\
              ual to 720"},"timestamp":"2026-11-14T10:15:30.123Z","correlationId":"b6c1d1e0-3a4f-4f0e-9d\
              2a-5d7f0c2f8a11"}\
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
