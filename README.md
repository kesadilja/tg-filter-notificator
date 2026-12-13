# tg-filter-notificator

A Spring Boot service that follows selected Telegram chats through TDLight. It logs incoming
messages and edit/delete updates, stores one high-water mark per chat in PostgreSQL, and uses
Telegram history to recover messages missed while disconnected.

Incoming text messages are logged only when they match a filtering rule. Each rule contains
semicolon-separated keywords; prefix a keyword with `!` to exclude messages containing it. All
keywords in one rule must match, while any stored rule may accept the message. Matching ignores
case. For example, `java;spring;!junior` accepts a message containing both `java` and `spring`
unless it also contains `junior`.


The first Telegram login is interactive and requests the authentication code/password from the
console. Flyway creates the `tg_filter_notificator.tracked_chat` and `tg_filter_notificator.filter_rule` tables
automatically. Filtering rules can be managed through `FilterRuleService`.

Run the application with:

```shell
./mvnw spring-boot:run
```

## Docker Compose

Set `TELEGRAM_PHONE_NUMBER`, `TELEGRAM_API_ID`, `TELEGRAM_API_HASH`, and
`NOTIFICATION_CHANNEL_ID` in `.env`. Set `TDLIGHT_NATIVES_CLASSIFIER` to the
classifier for the target platform, for example `linux_amd64_gnu_ssl3`.
Compose starts PostgreSQL 16 and waits for it to accept connections before starting
the application. PostgreSQL stores its data in the `postgres-data` volume.
Set `DATABASE_USERNAME` and `DATABASE_PASSWORD` in `.env` before the first start
to override the default credentials (`postgres` for both).

```shell
docker compose up -d --build
```

TDLight reuses the session in the `telegram-session` volume. If the Telegram client
closes unexpectedly, the application opens a replacement and resumes processing once
Telegram is authorized and connected. Any verification code or two-step password is
entered in the attached container console with input hidden.

Chats are managed through `TrackedChatServiceImpl` for now. They can also be inserted manually.

A newly inserted chat has a null cursor. On the next initial connection/reconnection, the service
sets that cursor to the current latest message and begins collecting from that point forward.

## Production CI/CD

See [Lightsail deployment](deploy/README.md) for the GitHub Actions workflow, private GHCR
image, SSH setup, environment secrets, first Telegram authorization, and rollback.
