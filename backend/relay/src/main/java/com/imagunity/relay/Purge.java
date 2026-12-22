package com.imagunity.relay;

import com.imagunity.relay.access.ReplayStore;
import com.imagunity.relay.chunks.ChunkService;
import com.imagunity.relay.queues.QueueService;
import java.time.Duration;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Purge des morceaux, des messages et des identifiants de requête expirés, chaque minute, par une seule instance
 * à la fois (bail en base, repris par une autre si cette instance s'arrête).
 */
public final class Purge {

    static final String LEASE = "purge";
    static final Duration LEASE_FOR = Duration.ofMinutes(3);

    private final ChunkService chunks;
    private final QueueService queues;
    private final ReplayStore replay;
    private final RelayLease lease;

    Purge(ChunkService chunks, QueueService queues, ReplayStore replay, RelayLease lease) {
        this.chunks = chunks;
        this.queues = queues;
        this.replay = replay;
        this.lease = lease;
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    public void run() {
        if (!lease.acquire(LEASE, LEASE_FOR)) {
            return; // une autre instance purge
        }
        chunks.purge();
        queues.purge();
        replay.purge();
    }
}
