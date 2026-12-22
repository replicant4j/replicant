package replicant.server.transport;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.websocket.Session;
import org.jspecify.annotations.NonNull;

public final class WebSocketUtil {
    private static final Logger LOG = Logger.getLogger(WebSocketUtil.class.getName());
    private static final long SEND_TIMEOUT_SECONDS = 10;

    private WebSocketUtil() {}

    /**
     * Wait for one ordered write. On failure the caller must discard the connection.
     * A timeout does not cancel a queued frame, so retrying it could duplicate delivery.
     */
    public static boolean sendText(@NonNull final Session session, @NonNull final String message) {
        final var start = System.nanoTime();
        try {
            // Payara 5's Tyrus ignores Async.setSendTimeout. Bound the completion wait ourselves.
            session.getAsyncRemote().sendText(message).get(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            return true;
        } catch (final InterruptedException | ExecutionException | TimeoutException | RuntimeException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            final var failure = e instanceof ExecutionException && null != e.getCause() ? e.getCause() : e;
            LOG.log(
                    Level.WARNING,
                    "event=websocket.send.failed webSocketSessionId=" + session.getId()
                            + " durationMs=" + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
                            + " failure=" + failure.getClass().getSimpleName());
            return false;
        }
    }
}
