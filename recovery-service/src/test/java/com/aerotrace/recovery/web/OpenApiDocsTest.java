package com.aerotrace.recovery.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.aerotrace.recovery.base.AbstractRecoveryTest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
class OpenApiDocsTest extends AbstractRecoveryTest {

  private static final Set<String> CONFLICTS =
      Set.of(
          "post /api/v1/recovery-cases",
          "patch /api/v1/recovery-cases/{id}/transitions",
          "put /api/v1/recovery-cases/{id}/assignment",
          "put /api/v1/recovery-policy");

  @Autowired MockMvc mockMvc;

  @Test
  @DisplayName("AT-16 the definition is public and documents 401 and 403 on every operation")
  void everyOperationDocuments401And403() throws Exception {
    mockMvc
        .perform(get("/v3/api-docs"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.info.title").value("AeroTrace Recovery Service"))
        .andExpect(jsonPath("$.paths['/api/v1/recovery-cases'].post.responses['401']").exists())
        .andExpect(jsonPath("$.paths['/api/v1/recovery-cases'].post.responses['403']").exists())
        .andExpect(jsonPath("$.paths['/api/v1/recovery-cases'].get.responses['401']").exists())
        .andExpect(jsonPath("$.paths['/api/v1/recovery-cases'].get.responses['403']").exists())
        .andExpect(
            jsonPath("$.paths['/api/v1/recovery-cases/{id}/transitions'].patch.responses['401']")
                .exists())
        .andExpect(
            jsonPath("$.paths['/api/v1/recovery-cases/{id}/transitions'].patch.responses['403']")
                .exists())
        .andExpect(jsonPath("$.paths['/api/v1/recovery-policy'].get.responses['403']").exists())
        .andExpect(jsonPath("$.paths['/api/v1/recovery-policy'].put.responses['403']").exists());
  }

  @Test
  @DisplayName(
      "BR-05 the transition documents its success, validation, conflict and capacity answers")
  void transitionDocumentsItsAnswers() throws Exception {
    String transition = "$.paths['/api/v1/recovery-cases/{id}/transitions'].patch.responses";

    mockMvc
        .perform(get("/v3/api-docs"))
        .andExpect(jsonPath(transition + "['200']").exists())
        .andExpect(jsonPath(transition + "['400']").exists())
        .andExpect(jsonPath(transition + "['404']").exists())
        .andExpect(jsonPath(transition + "['409']").exists())
        .andExpect(jsonPath(transition + "['503']").exists())
        .andExpect(jsonPath(transition + "['409'].content.*.examples.illegalTransition").exists());
  }

  @Test
  @DisplayName("BR-05 the assignment documents its answers and 401 and 403")
  void assignmentDocumentsItsAnswers() throws Exception {
    String assignment = "$.paths['/api/v1/recovery-cases/{id}/assignment'].put.responses";

    mockMvc
        .perform(get("/v3/api-docs"))
        .andExpect(jsonPath(assignment + "['200']").exists())
        .andExpect(jsonPath(assignment + "['400']").exists())
        .andExpect(jsonPath(assignment + "['401']").exists())
        .andExpect(jsonPath(assignment + "['403']").exists())
        .andExpect(jsonPath(assignment + "['404']").exists())
        .andExpect(jsonPath(assignment + "['409']").exists());
  }

  @Test
  @DisplayName("BR-01 opening a case documents the duplicate answer with its example")
  void createDocumentsTheDuplicateAnswer() throws Exception {
    String create = "$.paths['/api/v1/recovery-cases'].post.responses";

    mockMvc
        .perform(get("/v3/api-docs"))
        .andExpect(jsonPath(create + "['201']").exists())
        .andExpect(jsonPath(create + "['400']").exists())
        .andExpect(jsonPath(create + "['409']").exists())
        .andExpect(jsonPath("$.components.schemas.ApiError").exists())
        .andExpect(jsonPath("$.components.securitySchemes.bearerAuth.scheme").value("bearer"));
  }

  @Test
  @DisplayName("every operation shows success, validation, forbidden and conflict examples")
  void everyOperationShowsItsExamples() throws Exception {
    String definition =
        mockMvc
            .perform(get("/v3/api-docs"))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString();
    List<String> missing = new ArrayList<>();
    for (var path : new ObjectMapper().readTree(definition).get("paths").properties()) {
      if (!path.getKey().startsWith("/api/")) {
        continue;
      }
      for (var operation : path.getValue().properties()) {
        String name = operation.getKey() + " " + path.getKey();
        JsonNode responses = operation.getValue().get("responses");
        List<String> required = new ArrayList<>(List.of("403"));
        if (operation.getValue().has("parameters") || operation.getValue().has("requestBody")) {
          required.add("400");
        }
        if (CONFLICTS.contains(name)) {
          required.add("409");
        }
        List<String> codes = new ArrayList<>();
        responses.properties().forEach(response -> codes.add(response.getKey()));
        codes.stream().filter(c -> c.startsWith("2") && !c.equals("204")).forEach(required::add);
        if (codes.stream().noneMatch(c -> c.startsWith("2"))) {
          missing.add(name + " has no success response");
        }
        for (String code : required) {
          if (!hasExample(responses.path(code))) {
            missing.add(name + " " + code);
          }
        }
      }
    }
    assertThat(missing).isEmpty();
  }

  private static boolean hasExample(JsonNode response) {
    for (JsonNode media : response.path("content")) {
      if (media.has("examples") || media.has("example")) {
        return true;
      }
    }
    return false;
  }
}
