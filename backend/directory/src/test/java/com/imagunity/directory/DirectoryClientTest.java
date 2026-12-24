package com.imagunity.directory;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.imagunity.crypto.TrustException;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Un annuaire figé ou malveillant ne bloque pas la box : chaque lecture a une fin. */
@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class DirectoryClientTest {

    private static final Duration SECOND = Duration.ofSeconds(1);

    @Test
    void aResponseThatStallsHalfwayIsAbandoned() throws Exception {
        try (MuteServer server = new MuteServer("HTTP/1.1 200 OK\r\nContent-Length: 1000\r\n\r\n{\"org")) {
            DirectoryClient client = new DirectoryClient(server.url(), SECOND);
            assertThatThrownBy(client::fetch).isInstanceOf(TrustException.class)
                    .hasMessageContaining("injoignable").hasMessageContaining("interrompue");
        }
    }

    @Test
    void aResponseLongerThanTheLimitIsRefused() throws Exception {
        try (MuteServer server = new MuteServer("HTTP/1.1 200 OK\r\nContent-Length: " + (DirectoryClient.MAX_RESPONSE
                + 1L) + "\r\n\r\n" + "x".repeat(DirectoryClient.MAX_RESPONSE + 1))) {
            DirectoryClient client = new DirectoryClient(server.url(), SECOND);
            assertThatThrownBy(client::fetch).isInstanceOf(TrustException.class)
                    .hasMessageContaining("trop longue");
        }
    }

    @Test
    void anEventStreamThatNeverAnswersIsAbandoned() throws Exception {
        try (MuteServer server = new MuteServer("")) {
            DirectoryClient client = new DirectoryClient(server.url(), SECOND).eventsIdle(SECOND);
            assertThatThrownBy(() -> client.listen((event, data) -> { })).isInstanceOf(TrustException.class)
                    .hasMessageContaining("sans réponse");
        }
    }
}
