package io.github.telegram;

import java.io.Console;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.util.Arrays;

public final class TelegramAuthCli {
    private TelegramAuthCli() {
    }

    public static void main(String[] args) {
        if (args.length > 1 || (args.length == 1 && !"--reauth".equals(args[0]))) {
            System.err.println("Usage: telegram-auth.sh [--reauth]");
            System.exit(2);
        }
        var console = System.console();
        var path = System.getenv("TELEGRAM_AUTH_SOCKET");
        if (console == null || !console.isTerminal() || path == null || path.isBlank()) {
            System.err.println("Telegram sign-in requires an interactive terminal and TELEGRAM_AUTH_SOCKET.");
            System.exit(2);
        }
        try {
            if (authenticate(console, path, args.length == 1)) return;
        } catch (IOException failure) {
            System.err.println("The Telegram sign-in connection closed. Check that the application is running.");
        }
        System.exit(1);
    }

    private static boolean authenticate(Console console, String path, boolean reauthenticate) throws IOException {
        try (var socket = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            socket.connect(UnixDomainSocketAddress.of(path));
            var input = new DataInputStream(Channels.newInputStream(socket));
            var output = new DataOutputStream(Channels.newOutputStream(socket));
            output.writeUTF(reauthenticate ? "reauth" : "login");
            output.flush();
            while (true) {
                var kind = input.readUTF();
                var message = input.readUTF();
                switch (kind) {
                    case "PROMPT" -> {
                        char[] answer = console.readPassword("%s", message);
                        if (answer == null) return false;
                        try {
                            output.writeUTF(new String(answer));
                            output.flush();
                        } finally {
                            Arrays.fill(answer, '\0');
                        }
                    }
                    case "INFO" -> console.printf("%s%n", message);
                    case "DONE" -> { return true; }
                    case "ERROR" -> {
                        System.err.println(message);
                        return false;
                    }
                    default -> throw new IOException("Unrecognized response from Telegram sign-in socket");
                }
            }
        }
    }
}
