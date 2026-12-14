package com.aerotrace.search.docs;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.examples.Example;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.IntegerSchema;
import io.swagger.v3.oas.models.media.MapSchema;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The OpenAPI definition of this service; every operation needs a bearer token. */
@Configuration(proxyBeanMethods = false)
class OpenApiConfiguration {

  static final String BEARER_AUTH = "bearerAuth";

  @Bean
  OpenAPI searchOpenApi() {
    return new OpenAPI()
        .info(
            new Info()
                .title("AeroTrace Search Service")
                .version("v1")
                .description(
                    "Bag search and the hourly airport report from Elasticsearch read models. "
                        + "Staff only (AGENT, DISPATCHER, ADMIN); PASSENGER is refused. Results "
                        + "are eventually consistent: reports carry indexedThrough and lagSeconds. "
                        + "Successful responses are wrapped as {success, data, timestamp}; errors "
                        + "are the shared ApiError."))
        .addSecurityItem(new SecurityRequirement().addList(BEARER_AUTH))
        .components(
            new Components()
                .addSecuritySchemes(
                    BEARER_AUTH,
                    new SecurityScheme()
                        .type(SecurityScheme.Type.HTTP)
                        .scheme("bearer")
                        .bearerFormat("JWT")
                        .description(
                            "Access token from identity-service, POST /api/v1/auth/login")));
  }

  /** Every operation needs a token, so each documents its 401 and 403. */
  @Bean
  OpenApiCustomizer documentAuthenticationFailures() {
    return openApi -> {
      openApi.getComponents().addSchemas("ApiError", apiError());
      openApi
          .getPaths()
          .forEach(
              (path, item) ->
                  item.readOperations()
                      .forEach(
                          operation -> {
                            operation
                                .getResponses()
                                .addApiResponse(
                                    "401",
                                    error(
                                        401,
                                        "UNAUTHENTICATED",
                                        "Authentication is required",
                                        path));
                            operation
                                .getResponses()
                                .addApiResponse(
                                    "403",
                                    error(
                                        403,
                                        "ACCESS_DENIED",
                                        "You do not have permission to do this",
                                        path));
                          }));
    };
  }

  private static Schema<Object> apiError() {
    Schema<Object> schema = new Schema<>();
    schema
        .type("object")
        .description("The error shape every service returns, with a stable code.")
        .addProperty("code", new StringSchema())
        .addProperty("message", new StringSchema())
        .addProperty("status", new IntegerSchema())
        .addProperty("path", new StringSchema())
        .addProperty("validationErrors", new MapSchema().additionalProperties(new StringSchema()))
        .addProperty("timestamp", new StringSchema().format("date-time"))
        .addProperty("correlationId", new StringSchema());
    return schema;
  }

  private static ApiResponse error(int status, String code, String message, String path) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("code", code);
    body.put("message", message);
    body.put("status", status);
    body.put("path", path);
    body.put("validationErrors", Map.of());
    body.put("timestamp", "2026-11-14T10:15:30.123Z");
    return new ApiResponse()
        .description(message)
        .content(
            new Content()
                .addMediaType(
                    org.springframework.http.MediaType.APPLICATION_JSON_VALUE,
                    new MediaType()
                        .schema(new Schema<>().$ref("#/components/schemas/ApiError"))
                        .addExamples("default", new Example().value(body))));
  }

  @Bean
  OpenApiCustomizer documentOperationExamples() {
    return OperationExamples::apply;
  }
}
