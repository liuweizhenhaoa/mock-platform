package com.example.mockplatform.dto;

import com.example.mockplatform.entity.MqMessage;

import java.util.List;

public record PublishResponse(
        MqMessage produced,
        List<MqMessage> replies
) {
}
