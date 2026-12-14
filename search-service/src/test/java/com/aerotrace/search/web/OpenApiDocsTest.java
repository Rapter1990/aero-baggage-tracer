package com.aerotrace.search.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.aerotrace.search.base.AbstractSearchTest;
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
class OpenApiDocsTest extends AbstractSearchTest {

  private static final Set<String> CONFLICTS = Set.of("post /api/v1/admin/search/reindex");

  @Autowired MockMvc mockMvc;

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
    assertThat(
            new ObjectMapper()
                .readTree(definition)
                .at("/paths/~1api~1v1~1admin~1search~1reindex/post/responses/202")
                .has("content"))
        .isTrue();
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
