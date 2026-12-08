package io.github.telegram;

import io.github.config.TelegramProperties;
import io.github.processor.TelegramUpdateListener;
import it.tdlight.ClientFactory;
import it.tdlight.Init;
import it.tdlight.Log;
import it.tdlight.ResultHandler;
import it.tdlight.client.APIToken;
import it.tdlight.client.TDLibSettings;
import it.tdlight.client.TelegramError;
import it.tdlight.jni.TdApi;
import it.tdlight.util.UnsupportedNativeLibraryException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

@Component
public final class TdLightTelegramClient implements TelegramClient {
    private static final Logger log = LoggerFactory.getLogger(TdLightTelegramClient.class);
    private static final int REQUEST_TIMEOUT_SECONDS = 30;

    private final TelegramProperties properties;
    private final String authSocketPath;

    private ClientFactory factory;
    private it.tdlight.TelegramClient client;
    private TelegramUpdateListener listener;
    private TelegramAuthSocket authSocket;
    private TdApi.AuthorizationState authState;
    private boolean initializationFailed;
    private boolean stopping;
    private boolean chatsLoaded;
    private boolean ready;
    private TdApi.ConnectionState connectionState;

    TdLightTelegramClient(TelegramProperties properties,
                          @Value("${telegram.auth-socket:}") String authSocketPath) {
        this.properties = properties;
        this.authSocketPath = authSocketPath;
    }

    @Override
    public void start(TelegramUpdateListener listener) {
        start(listener, TdLightTelegramClient::openFactory);
    }

    private static ClientFactory openFactory() {
        try {
            Init.init();
        } catch (UnsupportedNativeLibraryException failure) {
            throw new IllegalStateException("Could not load TDLight", failure);
        }
        // Native request logs include authentication parameters at TDLight's default verbosity.
        Log.disable();
        return ClientFactory.acquireCommonClientFactory();
    }

    void start(TelegramUpdateListener listener, Supplier<ClientFactory> factorySupplier) {
        try {
            synchronized (this) {
                if (factory != null) return;
                this.listener = listener;
                factory = factorySupplier.get();
                openClient();
                if (!authSocketPath.isBlank()) {
                    authSocket = new TelegramAuthSocket(Path.of(authSocketPath), this::authenticate);
                }
            }
        } catch (IOException | RuntimeException failure) {
            try {
                close();
            } catch (Exception cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw new IllegalStateException("Could not start Telegram client", failure);
        }
    }

    private void openClient() {
        authState = null;
        initializationFailed = false;
        chatsLoaded = false;
        connectionState = null;
        var openedClient = factory.createClient();
        client = openedClient;
        ResultHandler<TdApi.Update> updates = update -> onUpdate(openedClient, update);
        openedClient.initialize(updates,
                ignored -> log.warn("Could not handle a Telegram update"),
                ignored -> log.warn("TDLight request failed"));
    }

    private synchronized void onUpdate(it.tdlight.TelegramClient source, TdApi.Object update) {
        if (source != client) return;
        switch (update) {
            case TdApi.UpdateAuthorizationState auth -> onAuthorizationState(source, auth.authorizationState);
            case TdApi.UpdateConnectionState connection -> {
                connectionState = connection.state;
                updateReadiness();
            }
            default -> {
                if (authState instanceof TdApi.AuthorizationStateReady && !stopping) {
                    switch (update) {
                        case TdApi.UpdateNewMessage message -> {
                            if (ready) listener.onNewMessage(message);
                        }
                        case TdApi.UpdateMessageContent content -> listener.onMessageContentChanged(content);
                        case TdApi.UpdateMessageEdited edit -> listener.onMessageEdited(edit);
                        case TdApi.UpdateDeleteMessages deletion -> listener.onMessagesDeleted(deletion);
                        default -> { }
                    }
                }
            }
        }
    }

    private void onAuthorizationState(it.tdlight.TelegramClient source, TdApi.AuthorizationState state) {
        authState = state;
        switch (state) {
            case TdApi.AuthorizationStateWaitTdlibParameters ignored -> {
                if (!stopping) source.sendAsync(tdlibParameters()).whenComplete((ok, failure) -> {
                    if (failure != null) onInitializationFailure(source);
                });
            }
            case TdApi.AuthorizationStateWaitPhoneNumber ignored -> log.info("Telegram sign-in is required");
            case TdApi.AuthorizationStateReady ignored -> {
                log.info("Telegram session is authorized");
                if (!stopping) {
                    CompletableFuture.allOf(loadChats(source, new TdApi.ChatListMain()),
                            loadChats(source, new TdApi.ChatListArchive()))
                            .thenRun(() -> onChatsLoaded(source));
                }
            }
            default -> { }
        }
        updateReadiness();
        notifyAll();
    }

    private TdApi.SetTdlibParameters tdlibParameters() {
        var settings = TDLibSettings.create(new APIToken(properties.apiId(), properties.apiHash()));
        var directory = properties.databaseDirectory();
        return new TdApi.SetTdlibParameters(settings.isUsingTestDatacenter(), directory.toString(),
                directory.resolve("downloads").toString(), null, settings.isFileDatabaseEnabled(),
                settings.isChatInfoDatabaseEnabled(), settings.isMessageDatabaseEnabled(), false,
                properties.apiId(), properties.apiHash(), settings.getSystemLanguageCode(),
                settings.getDeviceModel(), settings.getSystemVersion(), settings.getApplicationVersion());
    }

    private CompletableFuture<Void> loadChats(it.tdlight.TelegramClient source, TdApi.ChatList list) {
        return source.sendAsync(new TdApi.LoadChats(list, 2000))
                .orTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .handle((ok, failure) -> {
                    if (failure != null && !(failure instanceof TelegramError error && error.getErrorCode() == 404)) {
                        log.warn("Could not load a Telegram chat list");
                    }
                    return null;
                });
    }

    private synchronized void onInitializationFailure(it.tdlight.TelegramClient source) {
        if (source != client || stopping) return;
        initializationFailed = true;
        log.error("TDLight could not open its database or accept its configuration");
        notifyAll();
    }

    private synchronized void onChatsLoaded(it.tdlight.TelegramClient source) {
        if (source != client || stopping || !(authState instanceof TdApi.AuthorizationStateReady)) return;
        chatsLoaded = true;
        updateReadiness();
    }

    private void updateReadiness() {
        boolean usable = !stopping && chatsLoaded && authState instanceof TdApi.AuthorizationStateReady
                && connectionState instanceof TdApi.ConnectionStateReady;
        if (usable == ready) return;
        ready = usable;
        listener.onConnectionStateChanged(new TdApi.UpdateConnectionState(
                usable ? connectionState : new TdApi.ConnectionStateConnecting()));
    }

    private synchronized <R extends TdApi.Object> CompletableFuture<R> sendAuthorized(TdApi.Function<R> request) {
        if (stopping || !(authState instanceof TdApi.AuthorizationStateReady)) {
            return CompletableFuture.failedFuture(new IllegalStateException("Telegram session is unavailable"));
        }
        return client.sendAsync(request).orTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    @Override
    public CompletableFuture<TdApi.Chat> getChat(long chatId) {
        return sendAuthorized(new TdApi.GetChat(chatId));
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
        return sendAuthorized(new TdApi.GetChatHistory(chatId, fromMessageId, offset, limit, onlyLocal));
    }

    @Override
    public CompletableFuture<TdApi.Messages> forwardMessages(
            long destinationChatId, long sourceChatId, long[] messageIds) {
        return sendAuthorized(new TdApi.ForwardMessages(
                destinationChatId,
                null,
                sourceChatId,
                messageIds,
                new TdApi.MessageSendOptions(),
                false,
                false));
    }

    private void authenticate(boolean reauthenticate, TelegramAuthSocket.Dialog dialog)
            throws IOException, InterruptedException, TimeoutException, ExecutionException {
        reopenClosedClient();
        var state = awaitActionableState(null);
        if (state instanceof TdApi.AuthorizationStateReady) {
            if (!reauthenticate) {
                dialog.info("The Telegram session is already authorized.");
                return;
            }
            if (!"yes".equals(dialog.prompt("Sign out of Telegram and replace the session? Type yes to confirm: "))) {
                dialog.info("The existing Telegram session was kept.");
                return;
            }
            submitAuthRequest(state, new TdApi.LogOut());
            awaitClosed();
            reopenClosedClient();
            state = awaitActionableState(null);
        }

        while (!(state instanceof TdApi.AuthorizationStateReady)) {
            TdApi.Function<TdApi.Ok> request = switch (state) {
                case TdApi.AuthorizationStateWaitPhoneNumber ignored ->
                        new TdApi.SetAuthenticationPhoneNumber(properties.phoneNumber(), null);
                case TdApi.AuthorizationStateWaitCode ignored -> authenticationCode(dialog);
                case TdApi.AuthorizationStateWaitPassword ignored ->
                        new TdApi.CheckAuthenticationPassword(dialog.prompt("Two-step verification password: "));
                case TdApi.AuthorizationStateWaitEmailAddress ignored ->
                        new TdApi.SetAuthenticationEmailAddress(dialog.prompt("Telegram verification email address: ").strip());
                case TdApi.AuthorizationStateWaitEmailCode ignored ->
                        new TdApi.CheckAuthenticationEmailCode(new TdApi.EmailAddressAuthenticationCode(
                                dialog.prompt("Telegram email verification code: ").strip()));
                default -> throw new IllegalStateException(
                        "This Telegram sign-in step is unsupported: " + state.getClass().getSimpleName());
            };
            try {
                submitAuthRequest(state, request);
            } catch (ExecutionException failure) {
                if (failure.getCause() instanceof TelegramError error && error.getErrorCode() == 400
                        && !(state instanceof TdApi.AuthorizationStateWaitPhoneNumber)
                        && !(request instanceof TdApi.ResendAuthenticationCode)) {
                    dialog.info("Telegram rejected the input. Try again.");
                    state = awaitActionableState(null);
                    continue;
                }
                throw failure;
            }
            // A resend can produce another instance of the same authorization state.
            state = request instanceof TdApi.ResendAuthenticationCode ? awaitActionableState(null) : awaitActionableState(state);
        }
        dialog.info("Telegram sign-in succeeded.");
    }

    private static TdApi.Function<TdApi.Ok> authenticationCode(TelegramAuthSocket.Dialog dialog) throws IOException {
        var code = dialog.prompt("Telegram verification code (or type resend): ").strip();
        return "resend".equals(code) ? new TdApi.ResendAuthenticationCode()
                : new TdApi.CheckAuthenticationCode(code);
    }

    private void submitAuthRequest(TdApi.AuthorizationState expected, TdApi.Function<TdApi.Ok> request)
            throws ExecutionException, InterruptedException, TimeoutException {
        CompletableFuture<TdApi.Ok> response;
        synchronized (this) {
            if (stopping || authState == null || authState.getClass() != expected.getClass()) {
                throw new IllegalStateException("The Telegram sign-in step changed. Run the command again.");
            }
            response = client.sendAsync(request);
        }
        response.get(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    private synchronized TdApi.AuthorizationState awaitActionableState(TdApi.AuthorizationState previous)
            throws InterruptedException, TimeoutException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(REQUEST_TIMEOUT_SECONDS);
        while (true) {
            if (stopping) throw new IllegalStateException("The application is shutting down.");
            if (initializationFailed) throw new IllegalStateException("TDLight initialization failed. Check the application logs.");
            if (authState instanceof TdApi.AuthorizationStateClosed) {
                throw new IllegalStateException("TDLight closed. Run the sign-in command again.");
            }
            if (authState != null && !(authState instanceof TdApi.AuthorizationStateWaitTdlibParameters)
                    && !(authState instanceof TdApi.AuthorizationStateLoggingOut)
                    && !(authState instanceof TdApi.AuthorizationStateClosing)
                    && (previous == null || previous.getClass() != authState.getClass())) {
                return authState;
            }
            waitForUpdate(deadline);
        }
    }

    private synchronized void reopenClosedClient() {
        if (stopping) throw new IllegalStateException("The application is shutting down.");
        if (authState instanceof TdApi.AuthorizationStateClosed) openClient();
    }

    private synchronized void awaitClosed() throws InterruptedException, TimeoutException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(REQUEST_TIMEOUT_SECONDS);
        while (!(authState instanceof TdApi.AuthorizationStateClosed)) {
            waitForUpdate(deadline);
        }
    }

    private void waitForUpdate(long deadline) throws InterruptedException, TimeoutException {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw new TimeoutException();
        TimeUnit.NANOSECONDS.timedWait(this, remaining);
    }

    @Override
    public void close() throws Exception {
        TelegramAuthSocket socket;
        ClientFactory startedFactory;
        CompletableFuture<TdApi.Ok> closeRequest;
        synchronized (this) {
            if (stopping) return;
            stopping = true;
            notifyAll();
            socket = authSocket;
            startedFactory = factory;
            closeRequest = client != null && !(authState instanceof TdApi.AuthorizationStateClosed)
                    && !(authState instanceof TdApi.AuthorizationStateLoggingOut)
                    && !(authState instanceof TdApi.AuthorizationStateClosing)
                    ? client.sendAsync(new TdApi.Close()) : null;
        }
        try {
            if (socket != null) socket.close();
            if (closeRequest != null) closeRequest.get(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (client != null) awaitClosed();
        } finally {
            if (startedFactory != null) startedFactory.close();
        }
    }
}
