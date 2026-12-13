package io.github.telegram;

import io.github.config.TelegramProperties;
import io.github.processor.TelegramUpdateListener;
import it.tdlight.Init;
import it.tdlight.Log;
import it.tdlight.client.APIToken;
import it.tdlight.client.AuthenticationSupplier;
import it.tdlight.client.ClientInteraction;
import it.tdlight.client.InputParameter;
import it.tdlight.client.SimpleTelegramClientFactory;
import it.tdlight.client.TDLibSettings;
import it.tdlight.jni.TdApi;
import it.tdlight.util.UnsupportedNativeLibraryException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

@Component
public final class TdLightTelegramClient implements TelegramClient {
    private static final Logger log = LoggerFactory.getLogger(TdLightTelegramClient.class);
    private static final int INITIAL_RETRY_SECONDS = 5;
    private static final int MAX_RETRY_SECONDS = 60;

    private final TelegramProperties properties;
    private final Path readinessFile;
    private final ScheduledExecutorService recovery;
    private final ExecutorService terminal = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("telegram-auth-console").factory());

    private ConnectionFactory factory;
    private TelegramUpdateListener listener;
    private Session session;
    private boolean stopping;
    private int retrySeconds = INITIAL_RETRY_SECONDS;

    @Autowired
    TdLightTelegramClient(TelegramProperties properties,
                          @Value("${telegram.readiness-file:}") String readinessFile) {
        this(properties, Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon().name("telegram-client-recovery").factory()),
                readinessFile.isBlank() ? null : Path.of(readinessFile));
    }

    TdLightTelegramClient(TelegramProperties properties, ScheduledExecutorService recovery) {
        this(properties, recovery, null);
    }

    TdLightTelegramClient(TelegramProperties properties, ScheduledExecutorService recovery, Path readinessFile) {
        this.readinessFile = readinessFile;
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.recovery = recovery;
    }

    @Override
    public synchronized void start(TelegramUpdateListener listener) {
        if (factory != null) return;
        start(listener, nativeFactory());
    }

    synchronized void start(TelegramUpdateListener listener, ConnectionFactory factory) {
        writeReadiness(false);
        this.listener = listener;
        this.factory = factory;
        try {
            openSession();
        } catch (RuntimeException failure) {
            this.factory = null;
            factory.close();
            throw failure;
        }
    }

    private ConnectionFactory nativeFactory() {
        try {
            Init.init();
        } catch (UnsupportedNativeLibraryException failure) {
            throw new IllegalStateException("Could not load TDLight", failure);
        }
        // TDLight's default native log level includes authentication request parameters.
        Log.disable();
        var nativeFactory = new SimpleTelegramClientFactory();
        return new ConnectionFactory() {
            @Override
            public Connection open(ClientInteraction interaction, Consumer<TdApi.Update> updates) {
                var token = new APIToken(properties.apiId(), properties.apiHash());
                var settings = TDLibSettings.create(token);
                settings.setDatabaseDirectoryPath(properties.databaseDirectory());
                settings.setDownloadedFilesDirectoryPath(properties.databaseDirectory().resolve("downloads"));
                var builder = nativeFactory.builder(settings);
                builder.setClientInteraction(interaction);
                builder.addUpdatesHandler(updates::accept);
                builder.addUpdateExceptionHandler(ignored -> log.warn("Could not handle a Telegram update"));
                builder.addDefaultExceptionHandler(ignored -> log.warn("TDLight request failed"));
                var client = builder.build(AuthenticationSupplier.user(properties.phoneNumber()));
                return new Connection() {
                    @Override
                    public <R extends TdApi.Object> CompletableFuture<R> send(TdApi.Function<R> request) {
                        return client.send(request);
                    }

                    @Override
                    public void closeAndWait() throws InterruptedException {
                        client.closeAndWait();
                    }
                };
            }

            @Override
            public void close() {
                nativeFactory.close();
            }
        };
    }

    private void openSession() {
        var opened = new Session();
        session = opened;
        try {
            opened.connection = factory.open((parameter, ignored) -> readFromTerminal(opened, parameter),
                    update -> onUpdate(opened, update));
        } catch (RuntimeException failure) {
            session = null;
            throw failure;
        }
    }

    private synchronized void onUpdate(Session source, TdApi.Update update) {
        if (stopping || session != source) return;
        switch (update) {
            case TdApi.UpdateAuthorizationState auth -> {
                source.authorized = auth.authorizationState instanceof TdApi.AuthorizationStateReady;
                updateReadiness(source);
                if (auth.authorizationState instanceof TdApi.AuthorizationStateClosed) {
                    session = null;
                    scheduleRecovery();
                }
            }
            case TdApi.UpdateConnectionState connection -> {
                source.networkState = connection.state;
                updateReadiness(source);
            }
            default -> {
                if (!source.ready) return;
                switch (update) {
                    case TdApi.UpdateNewMessage message -> listener.onNewMessage(message);
                    case TdApi.UpdateMessageContent content -> listener.onMessageContentChanged(content);
                    case TdApi.UpdateMessageEdited edit -> listener.onMessageEdited(edit);
                    case TdApi.UpdateDeleteMessages deletion -> listener.onMessagesDeleted(deletion);
                    default -> { }
                }
            }
        }
    }

    private void updateReadiness(Session source) {
        boolean ready = source.authorized && source.networkState instanceof TdApi.ConnectionStateReady;
        if (source.ready == ready) return;
        source.ready = ready;
        writeReadiness(ready);
        if (ready) retrySeconds = INITIAL_RETRY_SECONDS;
        listener.onConnectionStateChanged(new TdApi.UpdateConnectionState(
                ready ? source.networkState : new TdApi.ConnectionStateConnecting()));
    }

    // The optional marker is local to the container (tmpfs in production).
    // No Telegram credentials or message content are written here.
    private void writeReadiness(boolean ready) {
        if (readinessFile == null) return;
        try {
            if (ready) Files.writeString(readinessFile, "ready\n");
            else Files.deleteIfExists(readinessFile);
        } catch (IOException exception) {
            log.error("Could not update Telegram readiness marker", exception);
        }
    }

    private void scheduleRecovery() {
        log.warn("Telegram client is unavailable. Retrying in {} seconds", retrySeconds);
        recovery.schedule(this::recoverSession, retrySeconds, TimeUnit.SECONDS);
        retrySeconds = Math.min(retrySeconds * 2, MAX_RETRY_SECONDS);
    }

    private synchronized void recoverSession() {
        if (stopping || session != null) return;
        try {
            openSession();
        } catch (RuntimeException failure) {
            log.warn("Could not reopen TDLight");
            scheduleRecovery();
        }
    }

    private synchronized <R extends TdApi.Object> CompletableFuture<R> send(TdApi.Function<R> request) {
        if (stopping || session == null || !session.authorized || session.connection == null) {
            return CompletableFuture.failedFuture(new IllegalStateException("Telegram session is unavailable"));
        }
        return session.connection.send(request);
    }

    @Override
    public CompletableFuture<TdApi.Chat> getChat(long chatId) {
        return send(new TdApi.GetChat(chatId));
    }

    @Override
    public CompletableFuture<TdApi.Messages> getChatHistory(
            long chatId,
            long fromMessageId,
            int offset,
            int limit,
            boolean onlyLocal
    ) {
        if (limit <= 0 || limit > 100) {
            throw new IllegalArgumentException("limit must be between 1 and 100");
        }
        if (offset > 0 || offset < -99 || limit < -offset) {
            throw new IllegalArgumentException("invalid history offset/limit combination");
        }
        return send(new TdApi.GetChatHistory(chatId, fromMessageId, offset, limit, onlyLocal));
    }

    @Override
    public CompletableFuture<TdApi.Messages> forwardMessages(
            long destinationChatId, long sourceChatId, long[] messageIds) {
        return send(new TdApi.ForwardMessages(
                destinationChatId,
                null,
                sourceChatId,
                messageIds,
                new TdApi.MessageSendOptions(),
                false,
                false));
    }

    @Override
    public void close() throws InterruptedException {
        Connection connection;
        ConnectionFactory startedFactory;
        synchronized (this) {
            if (stopping) return;
            stopping = true;
            writeReadiness(false);
            recovery.shutdownNow();
            terminal.shutdownNow();
            connection = session == null ? null : session.connection;
            session = null;
            startedFactory = factory;
        }
        try {
            if (connection != null) connection.closeAndWait();
        } finally {
            if (startedFactory != null) startedFactory.close();
        }
    }

    private CompletableFuture<String> readFromTerminal(Session source, InputParameter parameter) {
        return CompletableFuture.supplyAsync(() -> {
            checkCurrentSession(source);
            var console = System.console();
            if (console == null || !console.isTerminal()) {
                throw new IllegalStateException("Telegram authorization requires an interactive terminal");
            }
            while (true) {
                char[] answer = console.readPassword("Enter %s: ", parameter.name());
                if (answer == null) {
                    throw new IllegalStateException("No Telegram authorization input available");
                }
                try {
                    checkCurrentSession(source);
                    var value = new String(answer);
                    if (!value.isBlank()) return value;
                    console.printf("Enter a non-blank value.%n");
                } finally {
                    Arrays.fill(answer, '\0');
                }
            }
        }, terminal);
    }

    private synchronized void checkCurrentSession(Session source) {
        if (stopping || session != source) {
            throw new IllegalStateException("Telegram client has closed");
        }
    }

    private static final class Session {
        private Connection connection;
        private TdApi.ConnectionState networkState;
        private boolean authorized;
        private boolean ready;
    }

    interface ConnectionFactory {
        Connection open(ClientInteraction interaction, Consumer<TdApi.Update> updates);
        void close();
    }

    interface Connection {
        <R extends TdApi.Object> CompletableFuture<R> send(TdApi.Function<R> request);
        void closeAndWait() throws InterruptedException;
    }
}
