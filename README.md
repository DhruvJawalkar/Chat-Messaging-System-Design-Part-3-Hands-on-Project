# Chat Messaging System

> Part of the series **Developing Intuition on Building Blocks — Part 3** by Dhruv Jawalkar.

A real-time chat application built to demonstrate RabbitMQ messaging patterns in a production-realistic setup. Every design decision maps to a specific messaging concept — this is a learning project, not a simplified demo.

---

## Architecture

![Architecture & RabbitMQ Topology](Architecture%20Diagram/Chat%20Messaging%20System%20-%20Architecture%20%26%20RabbitMQ%20Topology.png)

The system is composed of four independently deployable services communicating through RabbitMQ:

- **Chat Service** — WebSocket/STOMP entry point. Accepts browser connections, routes messages to the correct RabbitMQ exchange, manages session queues per connected user.
- **History Consumer** — Durably persists every room message to PostgreSQL. Uses manual acknowledgement and idempotency checks to guarantee exactly-once writes even under retries.
- **Presence Service** — Maintains in-memory presence state (ONLINE / OFFLINE / AWAY) and handles typing indicators. Loss-tolerant — stale state self-heals on the next event.
- **Browser Client** — React app that connects directly to RabbitMQ via STOMP over WebSocket, subscribing to session queues and room queues without the Chat Service in the delivery path.

---

## Tech Stack

| Layer | Technology |
|---|---|
| Backend services | Java 21, Spring Boot 3.x, spring-amqp |
| Message broker | RabbitMQ 3.13+ (Management plugin, Web STOMP plugin) |
| Database | PostgreSQL 15 |
| Browser client | React 18, @stomp/stompjs 7.x |
| Infrastructure | Docker Compose |
| Build tool | Maven (multi-module) |

---

## RabbitMQ Topology

The topology is the core teaching artefact of the project. Each exchange type and queue configuration is deliberate.

### Exchanges

| Name | Type | Purpose |
|---|---|---|
| `chat.direct` | Direct | Direct Message routing — key `dm.{userId}` |
| `room.{roomId}` | Fanout | Room broadcast — one exchange per room, fans out to all session queues |
| `chat.topic` | Topic | History (`chat.room.#`) and presence (`chat.presence.#`) routing |
| `dlx.chat` | Direct | Dead Letter Exchange — receives unprocessable messages |

### Queues

| Name | Type | Durable | Notes |
|---|---|---|---|
| `dm.{userId}` | Classic | no | Exclusive, auto-delete session queue — one per connected user |
| `room.{roomId}.{userId}` | Classic | no | Exclusive, auto-delete — per-user room session |
| `chat.history` | **Quorum** | yes | DLX=dlx.chat, TTL=7 days, publisher confirms required |
| `chat.presence` | Classic | no | Loss-tolerant — typing / presence signals |
| `chat.dead-letter` | Classic | yes | DLQ — permanently parks failed messages, never requeued |

### Routing Keys

| Event | Key | Exchange |
|---|---|---|
| Direct message | `dm.{recipientUserId}` | `chat.direct` |
| Room message | `chat.room.{roomId}` | `chat.topic` |
| Typing indicator | `chat.presence.typing` | `chat.topic` |
| Presence status | `chat.presence.status` | `chat.topic` |

### Delivery Guarantees

| Queue | Guarantee | Mechanism |
|---|---|---|
| `chat.history` | At-least-once | Manual ack, prefetch=50, idempotent consumer |
| `chat.presence` | At-most-once | autoAck — loss acceptable |
| `chat.dead-letter` | At-least-once | Manual ack — permanently parked |
| Session queues | At-most-once | Non-persistent, exclusive, browser-only delivery |

---

## Project Structure

```
chat-messaging-system/
├── docker-compose.yml               — Full stack: RabbitMQ + PostgreSQL + services
├── rabbitmq/enabled_plugins         — Enables management + web_stomp plugins
├── chat-service/                    — Spring Boot: WebSocket/STOMP entry point + producer
│   └── src/main/java/com/chatapp/chatservice/
│       ├── config/RabbitMqTopologyConfig.java   — declares all exchanges & queues on startup
│       ├── config/WebSocketConfig.java
│       ├── controller/ChatController.java
│       ├── producer/ChatMessageProducer.java     — publisher confirms + unconfirmed message map
│       └── producer/SessionQueueManager.java     — creates/destroys session queues per connection
├── history-consumer/                — Spring Boot: persists chat.history → PostgreSQL
│   └── src/main/java/com/chatapp/historyconsumer/
│       ├── consumer/HistoryConsumer.java         — manual ack, idempotency check, DLX on failure
│       └── repository/MessageHistoryRepository.java
├── presence-service/                — Spring Boot: presence state + typing indicators
│   └── src/main/java/com/chatapp/presenceservice/
│       ├── consumer/PresenceConsumer.java        — autoAck, updates in-memory state
│       └── state/PresenceStateStore.java
└── browser-client/                  — React: STOMP over WebSocket
    └── src/
        ├── chat/ChatClient.js                    — STOMP connection manager
        ├── chat/RoomView.jsx
        ├── chat/DirectMessageView.jsx
        └── presence/PresenceIndicator.jsx
```

---

## Ports

| Service | Port | URL |
|---|---|---|
| RabbitMQ AMQP | 5672 | — |
| RabbitMQ Management UI | 15672 | http://localhost:15672 (guest/guest) |
| RabbitMQ STOMP/WS | 15674 | ws://localhost:15674/ws |
| PostgreSQL | 5432 | — |
| Chat Service | 8080 | ws://localhost:8080/ws |
| Browser Client | 3000 | http://localhost:3000 |

---

## Bringing Up the Stack

**Prerequisites:** Docker Desktop running, Java 21, Maven 3.9+, Node 18+.

```bash
# Build all Spring Boot services
mvn clean package -DskipTests

# Start the full stack (RabbitMQ, PostgreSQL, all services)
docker-compose up --build

# Tear down (add -v to also remove volumes / wipe data)
docker-compose down
```

Once up:
- RabbitMQ Management UI → http://localhost:15672 (guest / guest)
- Browser Client dev server → `cd browser-client && npm install && npm start`

---

## Phase-wise Development Plan

The project is built in six phases, each targeting a specific messaging concept. Complete one phase and verify it before starting the next.

### Phase 1 — Project Scaffolding, Docker Compose, Topology Declaration ✅
Set up the Maven multi-module project, Docker Compose stack, and declare the complete RabbitMQ topology in `RabbitMqTopologyConfig.java`. Verify in the Management UI that all exchanges and queues are present with the correct arguments (quorum type, DLX, TTL).

**Concepts:** Exchange types, queue types (classic vs quorum), durable vs transient, dead-letter configuration.

### Phase 2 — Chat Service: WebSocket, Producer, Session Queue Lifecycle
Implement WebSocket/STOMP endpoint, `ChatMessageProducer` with async publisher confirms, and `SessionQueueManager` that creates / deletes exclusive session queues on browser connect / disconnect.

**Concepts:** Publisher confirms, session queues, routing key selection per message type, AMQP message properties (messageId, deliveryMode, contentType).

### Phase 3 — History Consumer: Manual Ack, Idempotency, PostgreSQL
Wire up `HistoryConsumer` with `AcknowledgeMode.MANUAL`, prefetch=50, and an idempotency check against `messageId` before each write. Failed messages `basicNack(tag, false, false)` to route to the DLX.

**Concepts:** Manual acknowledgement, prefetch / QoS, idempotent consumer pattern, DLX routing on failure.

### Phase 4 — Presence Service + DLQ Monitor
Build `PresenceConsumer` (autoAck) updating in-memory `PresenceStateStore`, and `DlqMonitor` that reads the `x-death` header and logs at ERROR level on every DLQ arrival.

**Concepts:** At-most-once delivery, in-memory state from events, dead-letter header inspection, operational alerting pattern.

### Phase 5 — Browser Client: STOMP over WebSocket
Create the React app with `ChatClient.js` connecting directly to RabbitMQ via STOMP, subscribing to `dm.{userId}` and `room.{roomId}.{userId}` queues. Implement `RoomView`, `DirectMessageView`, typing indicators, and `PresenceIndicator`.

**Concepts:** Browser-to-broker direct connection, STOMP protocol, subscription lifecycle, typing debounce pattern.

### Phase 6 — Integration Verification + Experiments
Run end-to-end smoke tests, verify the three durability layers survive a RabbitMQ restart, and work through the experiment prompts to build intuition around queue depth, prefetch, fanout delivery, and auto-reconnect.

**Experiment prompts** (in `INSTRUCTIONS.md`):
1. Stop the history-consumer, send 10 messages, watch queue depth, restart — observe drain.
2. Force a DLQ message by throwing an exception — read the `x-death` header in logs.
3. Watch channel lifecycle in the Management UI as browsers connect and disconnect.
4. Connect three users to room_general — observe fanout delivering to three queues simultaneously.
5. Change prefetch from 50 → 1 and send 50 messages rapidly — watch the Unacked column.
6. Kill the RabbitMQ container while the browser is connected — observe auto-reconnect.

---

## Building Iteratively with Claude Code

This project is designed to be built phase by phase using Claude Code. The `CLAUDE.md` file in the repo root is the authoritative memory file for Claude — it contains the full topology spec, message schemas, delivery guarantees, and non-negotiable implementation rules.

### Getting started

```bash
# Open Claude Code in the project directory
claude
```

### Prompt to start each phase

Use this pattern to hand off a phase to Claude Code:

```
Read CLAUDE.md and INSTRUCTIONS.md. We are starting Phase <N>: <phase title>.
Implement all tasks for this phase following the non-negotiable rules in CLAUDE.md.
After implementation, run through the verification checklist and confirm each item.
Update the Current Build Status in CLAUDE.md when the phase is complete.
```

**Example for Phase 2:**
```
Read CLAUDE.md and INSTRUCTIONS.md. We are starting Phase 2: Chat Service WebSocket,
Producer, and Session Queue Lifecycle. Implement WebSocketConfig, ChatMessageProducer
with async publisher confirms, SessionQueueManager, and ChatController. Follow the
non-negotiable rules in CLAUDE.md exactly. Run through the Phase 2 verification
checklist and confirm each item before marking the phase complete.
```

### What Claude Code will and won't change

Claude Code is instructed (via `CLAUDE.md`) to never simplify the topology in ways that remove teaching concepts. In particular it will:
- Always use a Quorum Queue for `chat.history`
- Always use publisher confirms on chat messages
- Always use manual ack + idempotency in the History Consumer
- Never requeue failed messages (routes to DLX instead)
- Always declare topology in `RabbitMqTopologyConfig`, not via `@RabbitListener` auto-declare

---

## References

- Companion PDF: `Project1_ChatMessagingSystem_Companion.pdf`
- Architecture diagram: https://link.excalidraw.com/l/5sVhqUivTXa/A5LpBjlskJd
- RabbitMQ Spring AMQP docs: https://docs.spring.io/spring-amqp/docs/current/reference/html/
- StompJS docs: https://stomp-js.github.io/stomp-websocket/
