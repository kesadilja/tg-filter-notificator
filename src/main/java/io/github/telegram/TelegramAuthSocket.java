package io.github.telegram;

import it.tdlight.client.TelegramError;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

final class TelegramAuthSocket implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(TelegramAuthSocket.class);

    private final Path path;
    private final ServerSocketChannel server;
    private final Authentication authentication;
    private SocketChannel active;

    TelegramAuthSocket(Path path, Authentication authentication) throws IOException {
        this.path = path;
        this.authentication = authentication;
        // The directory is private to the application user. The socket may remain after a forced stop.
        if (!Files.getPosixFilePermissions(path.toAbsolutePath().getParent())
                .equals(PosixFilePermissions.fromString("rwx------"))) {
            throw new IOException("The Telegram authentication socket directory must have mode 0700");
        }
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            int mode = (int) Files.getAttribute(path, "unix:mode", LinkOption.NOFOLLOW_LINKS);
            if ((mode & 0170000) != 0140000) {
                throw new IOException("The Telegram authentication socket path is already in use by a file");
            }
            Files.delete(path);
        }
        server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        try {
            server.bind(UnixDomainSocketAddress.of(path));
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
        } catch (IOException failure) {
            server.close();
            throw failure;
        }
        Thread.ofVirtual().name("telegram-auth-socket").start(this::acceptConnections);
    }

    private void acceptConnections() {
        try {
            while (server.isOpen()) {
                handleConnection(server.accept());
            }
        } catch (IOException failure) {
            if (server.isOpen()) log.error("Telegram authentication socket stopped accepting connections", failure);
        }
    }

    private synchronized void handleConnection(SocketChannel channel) {
        if (server.isOpen() && active == null) {
            active = channel;
            Thread.ofVirtual().name("telegram-auth-dialog").start(() -> runDialog(channel));
        } else {
            try (channel) {
                new Dialog(channel).write("ERROR", "Another sign-in is already in progress.");
            } catch (IOException ignored) {
                // The peer already disconnected.
            }
        }
    }

    private void runDialog(SocketChannel channel) {
        try (channel) {
            var dialog = new Dialog(channel);
            try {
                String command = dialog.input.readUTF();
                if (!"login".equals(command) && !"reauth".equals(command)) {
                    dialog.write("ERROR", "Unknown Telegram sign-in command.");
                    return;
                }
                authentication.run("reauth".equals(command), dialog);
                dialog.write("DONE", "");
            } catch (IllegalStateException failure) {
                dialog.write("ERROR", failure.getMessage());
            } catch (TimeoutException failure) {
                dialog.write("ERROR", "Timed out waiting for Telegram. Run the command again.");
            } catch (ExecutionException failure) {
                String errorCode = failure.getCause() instanceof TelegramError error
                        ? " (error " + error.getErrorCode() + ")" : "";
                dialog.write("ERROR", "Telegram sign-in request failed" + errorCode + ".");
            }
        } catch (EOFException ignored) {
            // Closing the command releases the dialog without logging out again.
        } catch (IOException ignored) {
            // The peer may close its socket at any point during authentication.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            synchronized (this) {
                active = null;
            }
        }
    }

    @Override
    public synchronized void close() throws IOException {
        try {
            server.close();
            if (active != null) active.close();
        } finally {
            Files.deleteIfExists(path);
        }
    }

    @FunctionalInterface
    interface Authentication {
        void run(boolean reauthenticate, Dialog dialog)
                throws IOException, InterruptedException, TimeoutException, ExecutionException;
    }

    static final class Dialog {
        private final DataInputStream input;
        private final DataOutputStream output;

        private Dialog(SocketChannel channel) {
            input = new DataInputStream(Channels.newInputStream(channel));
            output = new DataOutputStream(Channels.newOutputStream(channel));
        }

        String prompt(String message) throws IOException {
            write("PROMPT", message);
            return input.readUTF();
        }

        void info(String message) throws IOException {
            write("INFO", message);
        }

        private void write(String kind, String message) throws IOException {
            output.writeUTF(kind);
            output.writeUTF(message);
            output.flush();
        }
    }
}
