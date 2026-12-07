package com.example.mockplatform.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class OpenApiConfig {

    @Bean
    public OpenAPI mockPlatformOpenApi() {
        return new OpenAPI().info(new Info()
                .title("Mock Platform API")
                .version("1.0.0")
                .description("Team internal mock platform: HTTP / Java method / MQ / cache"));
    }
}
