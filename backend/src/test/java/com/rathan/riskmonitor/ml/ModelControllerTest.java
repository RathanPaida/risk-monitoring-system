package com.rathan.riskmonitor.ml;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.startsWith;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class ModelControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    @DisplayName("Analysts can see which model version this replica serves")
    void reportsActiveModel() throws Exception {
        mockMvc.perform(get("/api/ml/model").with(httpBasic("analyst1", "Analyst123!")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.replica").isNotEmpty())
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.loaded").value(true))
                .andExpect(jsonPath("$.version").value(startsWith("iforest-")))
                .andExpect(jsonPath("$.source").value("classpath:ml/isolation_forest.json.gz"))
                .andExpect(jsonPath("$.trees").value(100))
                .andExpect(jsonPath("$.features.length()").value(10));
    }

    @Test
    @DisplayName("Model metadata requires authentication")
    void requiresAuthentication() throws Exception {
        mockMvc.perform(get("/api/ml/model")).andExpect(status().isUnauthorized());
    }
}
