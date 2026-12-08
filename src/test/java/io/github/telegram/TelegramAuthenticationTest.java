package io.github.telegram;

import io.github.config.TelegramProperties;
import io.github.processor.TelegramUpdateListener;
import it.tdlight.ClientFactory;
import it.tdlight.ResultHandler;
import it.tdlight.client.TelegramError;
import it.tdlight.jni.TdApi;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@EnabledOnOs(OS.LINUX)
class TelegramAuthenticationTest {
    @TempDir
    Path directory;

    @Test
    @Timeout(10)
    void waitsForAnOperatorAndOnlyAnnouncesReadinessAfterAuthorization() throws Exception {
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        var socket = directory.resolve("auth.sock");
        var nativeClient = mock(it.tdlight.TelegramClient.class);
        var factory = mock(ClientFactory.class);
        when(factory.createClient()).thenReturn(nativeClient);
        var listener = mock(TelegramUpdateListener.class);
        var updates = captureUpdates(nativeClient);

        var codeAttempts = new AtomicInteger();
        when(nativeClient.sendAsync(any())).thenAnswer(invocation -> {
            var request = invocation.getArgument(0, TdApi.Function.class);
            switch (request) {
                case TdApi.SetAuthenticationPhoneNumber ignored ->
                        emit(updates, new TdApi.AuthorizationStateWaitCode());
                case TdApi.CheckAuthenticationCode ignored -> {
                    if (codeAttempts.incrementAndGet() == 1) {
                        return CompletableFuture.failedFuture(new TelegramError(
                                new TdApi.Error(400, "PHONE_CODE_INVALID")));
                    }
                    emit(updates, new TdApi.AuthorizationStateWaitPassword());
                }
                case TdApi.CheckAuthenticationPassword ignored ->
                        emit(updates, new TdApi.AuthorizationStateReady());
                case TdApi.Close ignored -> emit(updates, new TdApi.AuthorizationStateClosed());
                default -> { }
            }
            return CompletableFuture.completedFuture(new TdApi.Ok());
        });

        var properties = new TelegramProperties("+10000000000", 1, "test", directory, 2L);
        try (var service = new TdLightTelegramClient(properties, socket.toString())) {
            service.start(listener, () -> factory);
            emit(updates, new TdApi.AuthorizationStateWaitPhoneNumber());
            updates.join().onResult(new TdApi.UpdateConnectionState(new TdApi.ConnectionStateReady()));
            verify(nativeClient, never()).sendAsync(any(TdApi.SetAuthenticationPhoneNumber.class));
            updates.join().onResult(new TdApi.UpdateNewMessage());
            verifyNoInteractions(listener);

            try (var channel = connect(socket)) {
                var input = new DataInputStream(Channels.newInputStream(channel));
                var output = new DataOutputStream(Channels.newOutputStream(channel));
                output.writeUTF("login");
                expect(input, "PROMPT", "Telegram verification code");
                try (var concurrent = connect(socket)) {
                    expect(new DataInputStream(Channels.newInputStream(concurrent)), "ERROR", "already in progress");
                }
                output.writeUTF("bad");
                expect(input, "INFO", "Telegram rejected");
                expect(input, "PROMPT", "Telegram verification code");
                output.writeUTF("correct");
                expect(input, "PROMPT", "Two-step verification password");
                assertThat(service.getChat(1)).hasFailed();
                output.writeUTF("password");
                expect(input, "INFO", "sign-in succeeded");
                expect(input, "DONE", "");
            }
            verify(nativeClient, times(1)).sendAsync(any(TdApi.SetAuthenticationPhoneNumber.class));
            verify(listener).onConnectionStateChanged(new TdApi.UpdateConnectionState(new TdApi.ConnectionStateReady()));
        }
        assertThat(socket).doesNotExist();
    }

    @Test
    @Timeout(10)
    void reauthenticationWaitsForTheExistingClientToClose() throws Exception {
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        var socket = directory.resolve("auth.sock");
        var oldClient = mock(it.tdlight.TelegramClient.class);
        var newClient = mock(it.tdlight.TelegramClient.class);
        var oldUpdates = captureUpdates(oldClient);
        var newUpdates = captureUpdates(newClient);
        var factory = mock(ClientFactory.class);
        when(factory.createClient()).thenReturn(oldClient, newClient);
        when(oldClient.sendAsync(any(TdApi.LogOut.class))).thenReturn(CompletableFuture.completedFuture(new TdApi.Ok()));
        when(newClient.sendAsync(any())).thenAnswer(invocation -> {
            switch (invocation.getArgument(0, TdApi.Function.class)) {
                case TdApi.SetAuthenticationPhoneNumber ignored ->
                        emit(newUpdates, new TdApi.AuthorizationStateWaitCode());
                case TdApi.CheckAuthenticationCode ignored ->
                        emit(newUpdates, new TdApi.AuthorizationStateReady());
                case TdApi.Close ignored -> emit(newUpdates, new TdApi.AuthorizationStateClosed());
                default -> { }
            }
            return CompletableFuture.completedFuture(new TdApi.Ok());
        });

        var properties = new TelegramProperties("+10000000000", 1, "test", directory, 2L);
        try (var service = new TdLightTelegramClient(properties, socket.toString())) {
            service.start(mock(TelegramUpdateListener.class), () -> factory);
            emit(oldUpdates, new TdApi.AuthorizationStateReady());

            try (var channel = connect(socket)) {
                var input = new DataInputStream(Channels.newInputStream(channel));
                var output = new DataOutputStream(Channels.newOutputStream(channel));
                output.writeUTF("reauth");
                expect(input, "PROMPT", "Type yes to confirm");
                verify(oldClient, never()).sendAsync(any(TdApi.LogOut.class));
                output.writeUTF("yes");
                verify(oldClient, timeout(1000)).sendAsync(any(TdApi.LogOut.class));
                verify(factory, times(1)).createClient();

                emit(oldUpdates, new TdApi.AuthorizationStateClosed());
                emit(newUpdates, new TdApi.AuthorizationStateWaitPhoneNumber());
                expect(input, "PROMPT", "Telegram verification code");
                output.writeUTF("correct");
                expect(input, "INFO", "sign-in succeeded");
                expect(input, "DONE", "");
            }
        }
    }

    private static CompletableFuture<ResultHandler<TdApi.Update>> captureUpdates(it.tdlight.TelegramClient client) {
        var updates = new CompletableFuture<ResultHandler<TdApi.Update>>();
        doAnswer(invocation -> {
            updates.complete(invocation.getArgument(0));
            return null;
        }).when(client).initialize(org.mockito.ArgumentMatchers.<ResultHandler<TdApi.Update>>any(), any(), any());
        return updates;
    }

    private static void emit(CompletableFuture<ResultHandler<TdApi.Update>> updates, TdApi.AuthorizationState state)
            throws Exception {
        updates.get(2, TimeUnit.SECONDS).onResult(new TdApi.UpdateAuthorizationState(state));
    }

    private static SocketChannel connect(Path path) throws IOException {
        var channel = SocketChannel.open(StandardProtocolFamily.UNIX);
        channel.connect(UnixDomainSocketAddress.of(path));
        return channel;
    }

    private static void expect(DataInputStream input, String kind, String message) throws IOException {
        assertThat(input.readUTF()).isEqualTo(kind);
        assertThat(input.readUTF()).contains(message);
    }
}
