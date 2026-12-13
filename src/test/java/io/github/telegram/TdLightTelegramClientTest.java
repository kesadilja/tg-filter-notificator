package io.github.telegram;

import io.github.config.TelegramProperties;
import io.github.processor.TelegramUpdateListener;
import it.tdlight.jni.TdApi;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class TdLightTelegramClientTest {
    private final ScheduledExecutorService recovery = mock(ScheduledExecutorService.class);
    private final TelegramUpdateListener listener = mock(TelegramUpdateListener.class);
    private final TdLightTelegramClient.ConnectionFactory factory = mock(TdLightTelegramClient.ConnectionFactory.class);
    private final List<Consumer<TdApi.Update>> clients = new ArrayList<>();
    private final TelegramProperties properties = new TelegramProperties("+10000000000", 1, "test", Path.of("target"));

    @Test
    void replacesClosedClientAndWaitsForAuthorizationAndConnection() throws Exception {
        try (var app = start()) {
            authorization(0, new TdApi.AuthorizationStateReady());
            connection(0, new TdApi.ConnectionStateReady());
            verify(listener).onConnectionStateChanged(new TdApi.UpdateConnectionState(new TdApi.ConnectionStateReady()));

            connection(0, new TdApi.ConnectionStateConnecting());
            verifyNoInteractions(recovery);
            authorization(0, new TdApi.AuthorizationStateClosed());
            authorization(0, new TdApi.AuthorizationStateClosed());
            assertThat(app.getChat(1)).hasFailed();

            runScheduled(5);
            assertThat(clients).hasSize(2);
            connection(0, new TdApi.ConnectionStateReady());
            connection(1, new TdApi.ConnectionStateReady());
            verify(listener, times(1)).onConnectionStateChanged(new TdApi.UpdateConnectionState(new TdApi.ConnectionStateReady()));
            authorization(1, new TdApi.AuthorizationStateReady());
            verify(listener, times(2)).onConnectionStateChanged(new TdApi.UpdateConnectionState(new TdApi.ConnectionStateReady()));
        }
    }

    @Test
    void readinessMarkerTracksAuthorizedConnectionAndShutdown(@TempDir Path directory) throws Exception {
        var marker = directory.resolve("telegram-ready");
        try (var app = start(marker)) {
            assertThat(marker).doesNotExist();
            authorization(0, new TdApi.AuthorizationStateReady());
            assertThat(marker).doesNotExist();
            connection(0, new TdApi.ConnectionStateReady());
            assertThat(marker).exists();
            connection(0, new TdApi.ConnectionStateConnecting());
            assertThat(marker).doesNotExist();
            connection(0, new TdApi.ConnectionStateReady());
            assertThat(marker).exists();
            authorization(0, new TdApi.AuthorizationStateClosed());
            assertThat(marker).doesNotExist();
            runScheduled(5);
            connection(1, new TdApi.ConnectionStateReady());
            authorization(1, new TdApi.AuthorizationStateReady());
            assertThat(marker).exists();
        }
        assertThat(marker).doesNotExist();
    }

    @Test
    void backsOffAfterRepeatedClosureAndCancelsRecoveryOnShutdown() throws Exception {
        Runnable pending;
        try (var app = start()) {
            authorization(0, new TdApi.AuthorizationStateClosed());
            runScheduled(5);
            authorization(1, new TdApi.AuthorizationStateClosed());
            runScheduled(10);
            authorization(2, new TdApi.AuthorizationStateClosed());
            pending = scheduled(20);
        }
        verify(recovery).shutdownNow();
        pending.run();
        assertThat(clients).hasSize(3);
        verify(factory).close();
    }

    @Test
    void ignoresClientClosureDuringGracefulShutdown() throws Exception {
        var app = start();
        var connection = createdConnection;
        doAnswer(invocation -> {
            authorization(0, new TdApi.AuthorizationStateClosed());
            return null;
        }).when(connection).closeAndWait();

        app.close();
        verify(connection).closeAndWait();
        verify(recovery).shutdownNow();
        verifyNoMoreInteractions(recovery);
    }

    private TdLightTelegramClient.Connection createdConnection;

    private TdLightTelegramClient start() {
        return start(null);
    }

    private TdLightTelegramClient start(Path marker) {
        when(factory.open(any(), any())).thenAnswer(invocation -> {
            clients.add(invocation.getArgument(1));
            createdConnection = mock(TdLightTelegramClient.Connection.class);
            return createdConnection;
        });
        var app = new TdLightTelegramClient(properties, recovery, marker);
        app.start(listener, factory);
        return app;
    }

    private void authorization(int client, TdApi.AuthorizationState state) {
        clients.get(client).accept(new TdApi.UpdateAuthorizationState(state));
    }

    private void connection(int client, TdApi.ConnectionState state) {
        clients.get(client).accept(new TdApi.UpdateConnectionState(state));
    }

    private void runScheduled(long delay) {
        scheduled(delay).run();
    }

    private Runnable scheduled(long delay) {
        var task = ArgumentCaptor.forClass(Runnable.class);
        verify(recovery).schedule(task.capture(), eq(delay), eq(TimeUnit.SECONDS));
        return task.getValue();
    }
}
