package com.chatapp.chatservice.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public record ChatMessage(
        String messageId,
        MessageType type,
        String senderId,
        String recipientId,
        String content,
        ConversationType conversationType,
        long timestamp
) {}
