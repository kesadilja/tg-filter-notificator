package io.github.notification;

import io.github.telegram.TelegramClient;
import it.tdlight.jni.TdApi;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.annotation.Value;

import java.util.List;

import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class TelegramNotificationServiceTest {
    private static final long SOURCE_CHAT_ID = 2222222222222222222L;
    private static final long MESSAGE_ID = 333L;

    @Mock
    private TelegramClient telegramClient;

    @Value("${notification-channel-id}") private long notificationChannelId;

    @Test
    void forwardsTheOriginalMessageToTheConfiguredChannel() {
        TelegramNotificationService telegramNotificationService =
                new TelegramNotificationService(telegramClient);

        var message = new TdApi.Message();
        message.chatId = SOURCE_CHAT_ID;
        message.id = MESSAGE_ID;
        telegramNotificationService.repost(message);
        verify(telegramClient).forwardMessages(
                notificationChannelId, SOURCE_CHAT_ID, new long[]{MESSAGE_ID});
    }

    @Test
    void forwardsAnAlbumAsOneOrderedBatch() {
        TelegramNotificationService telegramNotificationService =
                new TelegramNotificationService(telegramClient);
        var laterMessage = message(335L);
        var earlierMessage = message(334L);

        telegramNotificationService.repost(List.of(laterMessage, earlierMessage));

        verify(telegramClient).forwardMessages(notificationChannelId, SOURCE_CHAT_ID, new long[]{334L, 335L});
    }

    private static TdApi.Message message(long messageId) {
        var message = new TdApi.Message();
        message.chatId = SOURCE_CHAT_ID;
        message.id = messageId;
        return message;
    }
}
