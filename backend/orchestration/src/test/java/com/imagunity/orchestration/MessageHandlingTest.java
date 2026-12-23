package com.imagunity.orchestration;

import static org.assertj.core.api.Assertions.assertThat;

import com.imagunity.domain.peer.Peer;
import com.imagunity.domain.peer.PeerRepository;
import com.imagunity.packaging.PackageReader;
import com.imagunity.packaging.PackagingConfig;
import com.imagunity.packaging.StudyPackager;
import com.imagunity.transport.PeerId;
import com.imagunity.transport.TransportEvent;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Un message que la base indisponible empêche de traiter est signalé en échec au transport, qui le remettra. */
class MessageHandlingTest {

    @TempDir
    Path dir;

    private boolean databaseDown;
    /** Aucun partenaire, ou base indisponible. */
    private final PeerRepository peers = (PeerRepository) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[] {PeerRepository.class}, (proxy, method, args) -> {
                if (databaseDown) {
                    throw new IllegalStateException("base indisponible");
                }
                return method.getReturnType() == Optional.class ? Optional.<Peer>empty() : List.of();
            });

    @Test
    void aMessageThatCannotBeHandledIsReportedToTheTransport() {
        FakeTransport transport = new FakeTransport();
        new SendOrchestrator(new InMemoryRepositories.Transfers(), peers, new StudyPackager(PackagingConfig.defaults()),
                transport, dir.resolve("outbox"), Runnable::run, Clock.systemUTC(), PeerSecurity.none()).start();
        new ReceiveOrchestrator(new InMemoryRepositories.Inbound(), peers, transport, new PackageReader(1L << 30),
                (origin, study, instances) -> { }, dir.resolve("inbox"), 1L << 30, Runnable::run,
                Runnable::run, Runnable::run, Clock.systemUTC(),
                PeerSecurity.none()).start();
        new PeerHandshake(peers, transport, null, null, Runnable::run, Clock.systemUTC(), Duration.ofHours(1))
                .start();

        TransportEvent hello = new TransportEvent.MessageReceived(new PeerId(5), "{\"type\":\"imagunity.peer.hello\",\"version\":1}");
        transport.emit(hello);
        assertThat(transport.handled).hasSize(3).noneMatch(CompletableFuture::isCompletedExceptionally);

        transport.handled.clear();
        databaseDown = true;
        transport.emit(hello);
        assertThat(transport.handled).as("envoi, réception et poignée de main").hasSize(3)
                .allMatch(CompletableFuture::isCompletedExceptionally);
    }
}
