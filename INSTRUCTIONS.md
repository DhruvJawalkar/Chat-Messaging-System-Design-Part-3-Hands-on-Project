# Phased Implementation Instructions
# Chat Messaging System — Claude Code Build Plan

Read CLAUDE.md before starting any phase. It contains the full topology,
schemas, delivery guarantees, and non-negotiable rules. Do not proceed
if CLAUDE.md has not been read.

After completing each phase, confirm it is working before moving to the next.
Update the "Current Build Status" checklist in CLAUDE.md after each phase.

---

## Phase 1 — Project Scaffolding, Docker Compose, Topology Declaration

**Goal:** Full stack starts with `docker-compose up`. Chat Service connects to
RabbitMQ and declares the complete broker topology on startup. Verify topology
in the Management UI before proceeding.

### Tasks

**1.1 Create Maven multi-module parent pom.xml**
- Parent POM with modules: `chat-service`, `history-consumer`, `presence-service`
- Spring Boot parent 3.x, Java 21
- Shared dependencies: `spring-boot-starter-amqp`, `spring-boot-starter-web`,
  `jackson-databind`, `lombok`

**1.2 Create docker-compose.yml**
- RabbitMQ service: image `rabbitmq:3-management`
  - Enable plugins: `rabbitmq_management`, `rabbitmq_web_stomp`
  - Enable plugins via `rabbitmq-plugins enable` in entrypoint or custom config
  - Ports: 5672, 15672, 15674
- PostgreSQL service: image `postgres:15`
  - Database: chatdb, user: chatuser, password: chatpass
  - Port: 5432
- chat-service: build `./chat-service`, port 8080, depends_on rabbitmq + postgres
- history-consumer: build `./history-consumer`, depends_on rabbitmq + postgres
- presence-service: build `./presence-service`, depends_on rabbitmq
- Add healthchecks so services wait for RabbitMQ to be ready before connecting

**1.3 Create shared model module (or package in chat-service)**
- `ChatMessage` record: messageId, type, senderId, recipientId, content,
  conversationType (enum: DM/ROOM), timestamp
- `PresenceEvent` record: type, userId, status (enum: ONLINE/OFFLINE/AWAY), timestamp
- `ConversationType` enum: DM, ROOM

**1.4 Create RabbitMqTopologyConfig.java in chat-service**
Declare exactly the following — refer to CLAUDE.md for the full topology spec:
- `chat.direct` — DirectExchange, durable
- `chat.topic` — TopicExchange, durable
- `dlx.chat` — DirectExchange, durable (Dead Letter Exchange)
- `chat.history` — Quorum Queue, durable, with arguments:
  - `x-queue-type: quorum`
  - `x-dead-letter-exchange: dlx.chat`
  - `x-dead-letter-routing-key: chat.history`
  - `x-message-ttl: 604800000` (7 days)
- `chat.presence` — Classic Queue, non-durable
- `chat.dead-letter` — Classic Queue, durable
- Bindings:
  - `chat.history` → `chat.topic` with routing key `chat.room.#`
  - `chat.presence` → `chat.topic` with routing key `chat.presence.#`
  - `chat.dead-letter` → `dlx.chat` with routing key `chat.history`

**1.5 application.yml for chat-service**
- Spring AMQP connection to RabbitMQ (host/port/user/pass from env vars)
- Publisher confirms enabled: `spring.rabbitmq.publisher-confirm-type=correlated`
- Publisher returns enabled: `spring.rabbitmq.publisher-returns=true`

### Verification Checklist
- [ ] `docker-compose up` starts all services without errors
- [ ] http://localhost:15672 (guest/guest) shows Management UI
- [ ] Exchanges tab shows: `chat.direct`, `chat.topic`, `dlx.chat`
- [ ] Queues tab shows: `chat.history` (type: quorum), `chat.presence`, `chat.dead-letter`
- [ ] Bindings on `chat.topic` show `chat.room.#` and `chat.presence.#`
- [ ] `chat.history` queue shows DLX argument in queue details

---

## Phase 2 — Chat Service: WebSocket, Producer, Session Queue Lifecycle

**Goal:** Browser can connect via WebSocket. Sending a message publishes to the
correct exchange with correct routing key and AMQP properties. Session queues
are created on connect and deleted on disconnect.

### Tasks

**2.1 WebSocketConfig.java**
- Enable WebSocket message broker with STOMP
- Register STOMP endpoint at `/ws` with SockJS fallback
- Message broker prefix: `/topic`, `/queue`
- Application destination prefix: `/app`

**2.2 ChatMessageProducer.java**
- Inject `RabbitTemplate`
- Configure async confirm callback on `@PostConstruct`:
  - Use `ConcurrentSkipListMap<Long, ChatMessage>` for unconfirmed messages
  - On ack: remove from map
  - On nack: log error with messageId and schedule retry (simple retry with 3 attempts)
- `sendRoomMessage(ChatMessage message)`:
  - Set messageId = `UUID.randomUUID().toString()` before publish
  - Set MessageProperties: messageId, deliveryMode=PERSISTENT, contentType=application/json, timestamp
  - Publish to `chat.topic` exchange with routing key `chat.room.{recipientId}`
  - Use CorrelationData keyed on publish sequence number
- `sendDirectMessage(ChatMessage message)`:
  - Same property setup as room message
  - Publish to `chat.direct` exchange with routing key `dm.{recipientId}`
- `sendPresenceEvent(PresenceEvent event)`:
  - No confirms — publish to `chat.topic` with routing key `chat.presence.status`
  - deliveryMode=NON_PERSISTENT
- `sendTypingEvent(PresenceEvent event)`:
  - No confirms — publish to `chat.topic` with routing key `chat.presence.typing`
  - deliveryMode=NON_PERSISTENT

**2.3 SessionQueueManager.java**
- Inject `AmqpAdmin`, `RabbitTemplate`
- `createSessionQueue(String userId) -> String`:
  - Declare `dm.{userId}` — non-durable, exclusive, auto-delete
  - Bind to `chat.direct` with routing key `dm.{userId}`
  - Return queue name
- `joinRoom(String userId, String roomId)`:
  - Declare `room.{roomId}` FanoutExchange (durable) if not exists
  - Declare `room.{roomId}.{userId}` — non-durable, exclusive, auto-delete
  - Bind to `room.{roomId}` fanout exchange
- `leaveRoom(String userId, String roomId)`:
  - Remove binding of `room.{roomId}.{userId}` from `room.{roomId}` exchange
- `deleteSessionQueue(String userId)`:
  - Delete `dm.{userId}` (auto-delete handles this on disconnect, but explicit for clarity)

**2.4 ChatController.java**
- `@MessageMapping("/chat.send")` — receives ChatMessage from browser
  - Attach messageId (UUID) and timestamp if not set
  - Route: DM → `sendDirectMessage`, ROOM → `sendRoomMessage`
  - Also publish room messages to room fanout exchange for session delivery:
    `chat.topic` routing key `chat.room.{roomId}` for history
    `room.{roomId}` fanout exchange for live session delivery (separate publish)
- `@MessageMapping("/chat.presence")` — receives PresenceEvent
  - Route TYPING events → `sendTypingEvent`
  - Route PRESENCE events → `sendPresenceEvent`
- `@EventListener(SessionConnectEvent.class)` — on WebSocket connect:
  - Extract userId from STOMP headers
  - Call `sessionQueueManager.createSessionQueue(userId)`
- `@EventListener(SessionDisconnectEvent.class)` — on WebSocket disconnect:
  - Extract userId
  - Call `sessionQueueManager.deleteSessionQueue(userId)`

### Verification Checklist
- [ ] Chat Service starts without errors
- [ ] WebSocket endpoint accessible at ws://localhost:8080/ws
- [ ] Connecting via a STOMP test client creates `dm.{userId}` queue in Management UI
- [ ] Disconnecting removes the session queue from Management UI
- [ ] Publishing a ROOM message routes to `chat.history` queue (check Ready count)
- [ ] Publishing a ROOM message also routes to room session queues
- [ ] Publisher confirm callback fires (check logs for confirmation)

---

## Phase 3 — History Consumer: Manual Ack, Idempotency, PostgreSQL

**Goal:** Every message that arrives on `chat.history` is persisted to PostgreSQL
exactly once. Failed messages route to DLQ. Verify idempotency by sending
the same messageId twice — only one row should appear in the database.

### Tasks

**3.1 PostgreSQL schema (schema.sql)**
```sql
CREATE TABLE IF NOT EXISTS message_history (
    id              BIGSERIAL PRIMARY KEY,
    message_id      VARCHAR(36) NOT NULL UNIQUE,  -- UUID, unique constraint for idempotency
    sender_id       VARCHAR(100) NOT NULL,
    recipient_id    VARCHAR(100) NOT NULL,
    content         TEXT NOT NULL,
    conversation_type VARCHAR(10) NOT NULL,
    sent_at         TIMESTAMP NOT NULL,
    created_at      TIMESTAMP DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS processed_messages (
    message_id  VARCHAR(36) PRIMARY KEY,
    processed_at TIMESTAMP DEFAULT NOW()
);
```
- Run on startup via `spring.sql.init.mode=always`

**3.2 MessageHistory.java entity + MessageHistoryRepository**
- JPA entity mapping to `message_history` table
- `MessageHistoryRepository extends JpaRepository`
- Add method: `boolean existsByMessageId(String messageId)`

**3.3 RabbitMqConsumerConfig.java in history-consumer**
- Declare `SimpleRabbitListenerContainerFactory` named `historyContainerFactory`:
  - `AcknowledgeMode.MANUAL`
  - `setPrefetchCount(50)`
  - Connection factory from application.yml

**3.4 HistoryConsumer.java**
- `@RabbitListener(queues = "chat.history", ackMode = "MANUAL", containerFactory = "historyContainerFactory")`
- Method signature: `handleMessage(ChatMessage message, long deliveryTag, Channel channel)`
- Logic:
  1. Check `repository.existsByMessageId(message.messageId())`
  2. If exists: `channel.basicAck(deliveryTag, false)` and return
  3. If not: save `MessageHistory.from(message)` in a `@Transactional` call
  4. On success: `channel.basicAck(deliveryTag, false)`
  5. On `DataIntegrityViolationException` (race condition duplicate): `basicAck` — safe
  6. On any other exception: log error, `channel.basicNack(deliveryTag, false, false)`
     — requeue=false routes to DLX → DLQ

**3.5 application.yml for history-consumer**
- RabbitMQ connection (env vars)
- PostgreSQL datasource (env vars)
- JPA: `spring.jpa.hibernate.ddl-auto=none` (schema.sql handles DDL)

### Verification Checklist
- [ ] History Consumer starts and connects to `chat.history` queue
- [ ] Management UI shows 1 consumer on `chat.history`
- [ ] Sending a ROOM message → row appears in `message_history` table
- [ ] Sending the same messageId again → only 1 row in table (idempotency)
- [ ] Stopping History Consumer → messages accumulate in `chat.history` (Ready count rises)
- [ ] Restarting Consumer → queue drains, all messages persisted
- [ ] Throwing a test exception → message routes to `chat.dead-letter` DLQ

---

## Phase 4 — Presence Service + DLQ Monitor

**Goal:** Presence events update in-memory state. Typing indicators are broadcast
to connected users. DLQ Monitor logs and alerts on any dead-lettered message.

### Tasks

**4.1 PresenceStateStore.java**
- Thread-safe `ConcurrentHashMap<String, PresenceStatus>` (userId → status)
- `update(String userId, PresenceStatus status)`
- `getStatus(String userId) -> PresenceStatus`
- `getAllOnlineUsers() -> Set<String>`

**4.2 PresenceConsumer.java**
- Two `@RabbitListener` methods, both `ackMode = "AUTO"`:
  - `handlePresence(PresenceEvent event)`:
    - Update `presenceStateStore`
    - Log status change
  - `handleTyping(PresenceEvent event)` (queue `chat.presence`, filter by type=TYPING):
    - Log typing indicator (in production: broadcast to room session queues)

**4.3 DlqMonitor.java in presence-service or as separate bean in chat-service**
- `@RabbitListener(queues = "chat.dead-letter", ackMode = "MANUAL")`
- Read `x-death` header:
  - Extract `count` and `reason` from first entry in x-death list
- Log at ERROR level: `[DLQ] messageId={} count={} reason={}`
- In production this fires an alert — implement as a simple log statement + counter metric
- `channel.basicAck(deliveryTag, false)` — ack, permanently parked

**4.4 application.yml for presence-service**
- RabbitMQ connection only (no database)

### Verification Checklist
- [ ] Presence Service starts and shows 1 consumer on `chat.presence`
- [ ] Sending a PRESENCE event → status visible in `PresenceStateStore` (via log or endpoint)
- [ ] Sending a TYPING event → log entry in Presence Service
- [ ] Dead-lettering a message manually (via Management UI → Publish to DLX) →
      DLQ Monitor logs the messageId, count, and reason

---

## Phase 5 — Browser Client: STOMP over WebSocket

**Goal:** Browser connects, subscribes to session and room queues, sends and
receives messages in real time. Typing indicators appear while another user types.

### Tasks

**5.1 Create React app**
- `npx create-react-app browser-client` or Vite equivalent
- Install: `@stomp/stompjs`, `sockjs-client`

**5.2 ChatClient.js — STOMP connection manager**
- `Client` from `@stomp/stompjs`
- `brokerURL`: `ws://localhost:15674/ws`
- `connectHeaders`: `{ login: 'guest', passcode: 'guest', 'heart-beat': '10000,10000' }`
- `reconnectDelay`: 5000
- `onConnect`: subscribe to `dm.{userId}` and `room.{roomId}.{userId}`
- `onDisconnect`: log disconnect
- `onStompError`: log error
- Export: `sendMessage(content, roomId)`, `sendDirectMessage(content, recipientId)`,
  `sendTyping(roomId, isTyping)`, `connect(userId)`, `disconnect()`

**5.3 RoomView.jsx**
- Display incoming messages from room subscription
- Input + send button — calls `ChatClient.sendMessage`
- Typing indicator: debounce input → `ChatClient.sendTyping`
- Show "User is typing..." when typing event received from another user

**5.4 DirectMessageView.jsx**
- Same pattern as RoomView but uses DM subscription and `sendDirectMessage`

**5.5 App.jsx**
- Hardcoded users for demo: user_alice, user_bob, user_carol
- User selector dropdown (simulates login — no auth)
- On user select: `ChatClient.connect(userId)`
- Route to RoomView (room_general) and DirectMessageView

**5.6 PresenceIndicator.jsx**
- Subscribe to `chat.presence` topic (via STOMP)
- Show coloured dot per user (green=ONLINE, grey=OFFLINE)

### Verification Checklist
- [ ] Browser loads at http://localhost:3000
- [ ] Selecting a user connects to RabbitMQ via WebSocket (check Connections tab in Management UI)
- [ ] Selecting a user creates `dm.{userId}` queue (visible in Management UI Queues tab)
- [ ] Sending a message from user_alice → appears in user_bob's view
- [ ] Message appears in `message_history` database table
- [ ] Typing in input field → "user_alice is typing..." appears for user_bob
- [ ] Switching users → old session queue disappears, new one appears
- [ ] Refreshing page → reconnect, session queues recreated

---

## Phase 6 — Integration Verification + Experiment Prompts

**Goal:** Full end-to-end flow verified. All concepts from the article are
observable in the running system.

### Tasks

**6.1 End-to-end smoke test**
Send 10 messages between two users. Verify:
- All 10 appear in the other user's browser
- All 10 appear in the `message_history` table
- Management UI shows 0 unacked messages after processing

**6.2 Verify the three durability layers**
- Restart the RabbitMQ container (`docker-compose restart rabbitmq`)
- Verify `chat.history` Quorum Queue survives and retains any unprocessed messages
- Verify `chat.presence` queue is gone after restart (non-durable — expected)
- Verify session queues are gone (expected — non-durable, exclusive)

**6.3 Update CLAUDE.md**
Mark all phases complete in the "Current Build Status" section.

### Experiment Prompts (run these after full verification)

These are open-ended — observe the system behaviour without guidance:

1. Stop the history-consumer container. Send 10 messages. Watch the `chat.history`
   queue depth in the Management UI. Restart the consumer. What do you observe?

2. Introduce a deliberate exception in HistoryConsumer for messages containing
   the word "test". Send a message with "test". Find it in the DLQ.
   Read the x-death header in the DLQ Monitor logs.

3. Open the Channels tab in the Management UI. Connect and disconnect
   browser users. What do you observe about channel lifecycle?

4. Connect three browser users to room_general. Send a message from one.
   Observe the Fanout Exchange delivering to three session queues simultaneously.

5. Change the History Consumer prefetch count from 50 to 1.
   Send 50 messages rapidly. Watch the Unacked column stay at 1.
   Restore prefetch to 50 and observe the drain rate change.

6. Kill the RabbitMQ container while the browser client is connected.
   Observe auto-reconnect behaviour in the browser console.
   Watch the connection reappear in the Management UI.

---

## Notes for Claude Code

- Read CLAUDE.md at the start of every session — it contains the authoritative
  topology and rules that take precedence over any simplification you might consider.
- When in doubt about a queue configuration, refer to the "Non-Negotiable
  Implementation Rules" section of CLAUDE.md.
- Each phase should be fully working before the next begins.
  Do not proceed if the verification checklist for a phase has unchecked items.
- The project uses Spring Boot auto-configuration where possible but declares
  RabbitMQ topology explicitly (not via auto-declare on @RabbitListener).
  This is intentional — topology declaration is a teaching moment.
- If you encounter a dependency version conflict, prefer the versions managed
  by the Spring Boot 3.x parent POM.
