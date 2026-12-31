package com.example.mockplatform.controller;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 公开的 SDK 版本声明端点：认证开启且配置了只读 token 时，/api/mock-client/config 需要 token，
 * 但 /api/mock-client/sdk 必须无 token 可读（接入项目在拿到 token 之前就要判断 SDK 是否过期）。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:mockclientsdk;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=true",
        "mock.client-config.token=sdk-readonly-token",
        "mock.client-config.require-token=true"
})
@AutoConfigureMockMvc
class MockClientSdkIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void sdkReleaseIsPublicWhileConfigStillNeedsToken() throws Exception {
        mockMvc.perform(get("/api/mock-client/config").param("projectCode", "DEMO").param("envCode", "default"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(MockClientConfigController.INVALID_TOKEN_CODE));

        mockMvc.perform(get("/api/mock-client/sdk"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.packageName").value("mock-frontend-sdk"))
                .andExpect(jsonPath("$.latestVersion").value(MockClientConfigController.SDK_LATEST_VERSION))
                .andExpect(jsonPath("$.latestVersion").value(containsString(".")))
                .andExpect(jsonPath("$.minimumVersion").value(MockClientConfigController.SDK_MINIMUM_VERSION))
                .andExpect(jsonPath("$.installCommand").value("npm i -D mock-frontend-sdk@1.2.0"))
                .andExpect(jsonPath("$.upgradeCommand").value("npm i -D mock-frontend-sdk@1.2.0"))
                .andExpect(jsonPath("$.cliCommand").value(containsString("npx mock-frontend-sdk init")))
                .andExpect(jsonPath("$.generatedFiles", hasSize(5)))
                .andExpect(jsonPath("$.generatedFiles", hasItem("mock.config.json")))
                .andExpect(jsonPath("$.generatedFiles", hasItem("mock.vite.config.mjs")))
                .andExpect(jsonPath("$.generatedFiles", hasItem("mock.next.config.mjs")))
                .andExpect(jsonPath("$.features[0].version").value(MockClientConfigController.SDK_LATEST_VERSION))
                .andExpect(jsonPath("$.features[0].title").value(containsString("脚手架")));
    }

}
