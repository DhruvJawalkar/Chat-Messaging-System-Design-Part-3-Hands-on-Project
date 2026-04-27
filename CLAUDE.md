# Chat Messaging System — Project Memory

## What This Project Is

A real-time chat application demonstrating RabbitMQ messaging patterns in a
production-realistic setup. It is a **learning project** — every implementation
decision maps to a specific messaging concept. Do not simplify the architecture
in ways that remove those concepts.

Part of the series: **Developing Intuition on Building Blocks — Part 3**
by Dhruv Jawalkar.

---

## Tech Stack

| Layer | Technology |
|-------|-----------|
| Backend services | Java 21, Spring Boot 3.x, spring-amqp |
| Message broker | RabbitMQ 3.13+ (Management plugin, Web STOMP plugin enabled) |
| Database | PostgreSQL 15 |
| Browser client | React 18, @stomp/stompjs 7.x |
| Infrastructure | Docker Compose |
| Build tool | Maven (multi-module project) |

---

## Project Structure

```
chat-messaging-system/
├── CLAUDE.md                        ← This file — read at every session start
├── INSTRUCTIONS.md                  ← Phased build plan
├── docker-compose.yml               ← Full stack: RabbitMQ + PostgreSQL + services
├── chat-service/                    ← Spring Boot: WebSocket/STOMP entry point + producer
│   ├── pom.xml
│   └── src/main/java/com/chatapp/chatservice/
│       ├── ChatServiceApplication.java
│       ├── config/
│       │   ├── RabbitMqTopologyConfig.java
│       │   └── WebSocketConfig.java
│       ├── controller/
│       │   └── ChatController.java
│       ├── producer/
│       │   ├── ChatMessageProducer.java
│       │   └── SessionQueueManager.java
│       └── model/
│           ├── ChatMessage.java
│           └── PresenceEvent.java
├── history-consumer/                ← Spring Boot: persists chat.history → PostgreSQL
│   ├── pom.xml
│   └── src/main/java/com/chatapp/historyconsumer/
│       ├── HistoryConsumerApplication.java
│       ├── consumer/
│       │   └── HistoryConsumer.java
│       ├── config/
│       │   └── RabbitMqConsumerConfig.java
│       └── repository/
│           ├── MessageHistoryRepository.java
│           └── MessageHistory.java
├── presence-service/                ← Spring Boot: presence state + typing indicators
│   ├── pom.xml
│   └── src/main/java/com/chatapp/presenceservice/
│       ├── PresenceServiceApplication.java
│       ├── consumer/
│       │   └── PresenceConsumer.java
│       └── state/
│           └── PresenceStateStore.java
└── browser-client/                  ← React app: STOMP over WebSocket
    ├── package.json
    └── src/
        ├── App.jsx
        ├── chat/
        │   ├── ChatClient.js
        │   ├── RoomView.jsx
        │   └── DirectMessageView.jsx
        └── presence/
            └── PresenceIndicator.jsx
```

---

## RabbitMQ Topology (DO NOT CHANGE)

This topology is the core teaching artefact of the project. Every exchange type
and queue configuration is deliberate.

### Exchanges

| Name | Type | Durable | Purpose |
|------|------|---------|---------|
| `chat.direct` | Direct | yes | DM routing — key = `dm.{userId}` |
| `room.{roomId}` | Fanout | yes | Room broadcast — one exchange per room |
| `chat.topic` | Topic | yes | History (`chat.room.#`) + presence (`chat.presence.#`) |
| `dlx.chat` | Direct | yes | Dead Letter Exchange |

### Queues

| Name | Type | Durable | Persistent | Notes |
|------|------|---------|------------|-------|
| `dm.{userId}` | Classic | no | no | Exclusive, auto-delete — session queue |
| `room.{roomId}.{userId}` | Classic | no | no | Exclusive, auto-delete — per-user room session |
| `chat.history` | **Quorum** | yes | yes | DLX=dlx.chat, TTL=7 days, publisher confirms required |
| `chat.presence` | Classic | no | no | Loss-tolerant — typing/presence signals |
| `chat.dead-letter` | Classic | yes | yes | DLQ — alert on any arrival, never requeue |

### Key Routing Keys

- DM: `dm.{recipientUserId}` → Direct Exchange
- Room message: `chat.room.{roomId}` → Topic Exchange (routes to history + room fanout)
- Typing indicator: `chat.presence.typing` → Topic Exchange
- Presence status: `chat.presence.status` → Topic Exchange

---

## Delivery Guarantee by Queue

| Queue | Guarantee | Why |
|-------|-----------|-----|
| `chat.history` | At-least-once | Manual ack, prefetch=50, idempotent consumer (messageId dedup) |
| `chat.presence` | At-most-once | autoAck=true — loss acceptable, stale state resolves on next event |
| `chat.dead-letter` | At-least-once | Manual ack — permanently park, never requeue |
| Session queues | At-most-once | Non-persistent, exclusive — browser delivery only |

---

## Message Schemas

### ChatMessage (JSON)
```json
{
  "messageId":        "UUID — set by producer",
  "type":             "CHAT | TYPING | PRESENCE",
  "senderId":         "user_alice",
  "recipientId":      "room_general OR user_bob",
  "content":          "message text",
  "conversationType": "DM | ROOM",
  "timestamp":        1714000000000
}
```

### PresenceEvent (JSON)
```json
{
  "type":      "PRESENCE",
  "userId":    "user_alice",
  "status":    "ONLINE | OFFLINE | AWAY",
  "timestamp": 1714000000000
}
```

### AMQP Properties (always set on chat messages)
- `messageId` — UUID (producer-set, used for History Consumer deduplication)
- `contentType` — `application/json`
- `deliveryMode` — 2 (PERSISTENT) for chat messages; 1 (NON_PERSISTENT) for presence/typing
- `timestamp` — epoch ms

---

## Non-Negotiable Implementation Rules

These rules exist to preserve the teaching intent of the project.
Do not override them even if a simpler alternative exists:

1. **Quorum Queue for chat.history** — declare with `QueueBuilder.durable("chat.history").quorum()`
2. **Publisher confirms on chat messages** — async confirm callback with unconfirmed message map
3. **Manual ack on HistoryConsumer** — `AcknowledgeMode.MANUAL`, prefetch=50
4. **idempotency check in HistoryConsumer** — check `messageId` before writing, same transaction
5. **autoAck on PresenceConsumer** — explicitly `AcknowledgeMode.AUTO`
6. **requeue=false on HistoryConsumer failure** — `basicNack(tag, false, false)` routes to DLX
7. **DLQ Monitor reads x-death header** — log count and reason on every arrival
8. **Session queues are exclusive + auto-delete** — `QueueBuilder.nonDurable().exclusive().autoDelete()`
9. **messageId set by producer, not consumer** — UUID generated in ChatMessageProducer before publish
10. **Topology declared by Chat Service on startup** — all exchanges and durable queues in `RabbitMqTopologyConfig`

---

## Environment Variables (Docker Compose defaults)

```
RABBITMQ_HOST=rabbitmq
RABBITMQ_PORT=5672
RABBITMQ_USER=guest
RABBITMQ_PASS=guest
RABBITMQ_STOMP_PORT=15674

POSTGRES_HOST=postgres
POSTGRES_PORT=5432
POSTGRES_DB=chatdb
POSTGRES_USER=chatuser
POSTGRES_PASS=chatpass
```

---

## Ports

| Service | Port | Purpose |
|---------|------|---------|
| RabbitMQ AMQP | 5672 | Spring Boot services |
| RabbitMQ Management UI | 15672 | Observability (guest/guest) |
| RabbitMQ STOMP/WS | 15674 | Browser client |
| PostgreSQL | 5432 | History Consumer |
| Chat Service | 8080 | Browser WebSocket endpoint |
| Browser Client | 3000 | React dev server |

---

## Current Build Status

Track phase completion here. Update after each phase is verified working.

- [x] Phase 1 — Project scaffolding, Docker Compose, RabbitMQ topology declaration
- [ ] Phase 2 — Chat Service: WebSocket/STOMP, producer, session queue lifecycle
- [ ] Phase 3 — History Consumer: manual ack, idempotency, PostgreSQL persistence
- [ ] Phase 4 — Presence Service + DLQ Monitor
- [ ] Phase 5 — Browser Client: STOMP over WebSocket, room and DM views
- [ ] Phase 6 — Integration verification + experiment prompts

---

## References

- Companion PDF: `Project1_ChatMessagingSystem_Companion.pdf` (see article)
- Architecture diagram: https://link.excalidraw.com/l/5sVhqUivTXa/A5LpBjlskJd
- Article series: Developing Intuition on Building Blocks — Part 3
- RabbitMQ Spring docs: https://docs.spring.io/spring-amqp/docs/current/reference/html/
- StompJS docs: https://stomp-js.github.io/stomp-websocket/
