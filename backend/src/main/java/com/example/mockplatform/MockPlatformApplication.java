package com.example.mockplatform;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class MockPlatformApplication {

    public static void main(String[] args) {
        SpringApplication.run(MockPlatformApplication.class, args);
    }
}
