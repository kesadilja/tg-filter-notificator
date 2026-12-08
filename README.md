# tg-filter-notificator

A Spring Boot service that follows selected Telegram chats through TDLight. It logs incoming
messages and edit/delete updates, stores one high-water mark per chat in PostgreSQL, and uses
Telegram history to recover messages missed while disconnected.

Incoming text messages are logged only when they match a filtering rule. Each rule contains
semicolon-separated keywords; prefix a keyword with `!` to exclude messages containing it. All
keywords in one rule must match, while any stored rule may accept the message. Matching ignores
case. For example, `java;spring;!junior` accepts a message containing both `java` and `spring`
unless it also contains `junior`.

## Configuration

Set these environment variables before starting the application:

```text
TELEGRAM_PHONE_NUMBER=...
TELEGRAM_API_ID=...
TELEGRAM_API_HASH=...
TELEGRAM_DATABASE_DIRECTORY=target/tdlib-data
TDLIGHT_NATIVES_CLASSIFIER=linux_amd64_gnu_ssl3
DATABASE_URL=jdbc:postgresql://localhost:5432/postgres
DATABASE_USERNAME=postgres
DATABASE_PASSWORD=postgres
DATABASE_SCHEMA=tg_filter_notificator
DATABASE_TABLE=tracked_chat
```

The first Telegram login is interactive and requests the authentication code/password from the
console. Flyway creates the `tg_filter_notificator.tracked_chat` and `tg_filter_notificator.filter_rule` tables
automatically. Filtering rules can be managed through `FilterRuleService`.

Run the application with:

```shell
./mvnw spring-boot:run
```

## Docker Compose

Copy `.env.example` to `.env` and set the Telegram credentials, notification channel, and
connection details for an existing PostgreSQL server. For PostgreSQL on the Docker host,
use `host.docker.internal` in `DATABASE_URL` and set the actual database port. PostgreSQL
must accept connections from the container.

Set `TDLIGHT_NATIVES_CLASSIFIER` in `.env` to the classifier for the target
platform, for example `linux_amd64_gnu_ssl3`.

```shell
cp .env .env
# Edit .env before starting the service.
docker compose up -d --build
```


Chats are managed through `TrackedChatServiceImpl` for now. They can also be inserted manually.

A newly inserted chat has a null cursor. On the next initial connection/reconnection, the service
sets that cursor to the current latest message and begins collecting from that point forward.
