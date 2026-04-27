package com.chatapp.chatservice.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public record PresenceEvent(
        MessageType type,
        String userId,
        PresenceStatus status,
        long timestamp
) {}
