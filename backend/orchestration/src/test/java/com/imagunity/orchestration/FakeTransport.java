package com.imagunity.orchestration;

import com.imagunity.transport.PeerId;
import com.imagunity.transport.TransportEvent;
import com.imagunity.transport.TransportException;
import com.imagunity.transport.TransportPort;
import java.io.UncheckedIOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Function;

/** Faux transport : enregistre les appels, simule des pannes, diffuse des événements. */
final class FakeTransport implements TransportPort {

    record SentFile(PeerId peer, Path file, long fileId) {
    }

    record SentMessage(PeerId peer, String text) {
    }

    final List<SentFile> files = new ArrayList<>();
    final List<SentMessage> messages = new ArrayList<>();
    final List<String> acceptedLinks = new ArrayList<>();
    final List<Consumer<TransportEvent>> listeners = new CopyOnWriteArrayList<>();
    boolean failSendFile;
    boolean failSendMessage;
    boolean failAccept;
    /** Les pannes viennent du dossier d'état du transport (fichier verrouillé, disque plein), pas du relais. */
    boolean failOnDisk;
    long nextFileId = 100;
    /** Box authentifiée par le transport pour chaque contact (vide : non fournie). */
    final Map<Long, UUID> authenticated = new HashMap<>();

    @Override
    public Optional<UUID> authenticatedBox(PeerId peer) {
        return Optional.ofNullable(authenticated.get(peer.value()));
    }

    @Override
    public String contactAddress() {
        return "https://relais.example/iu/v1/queues/" + "a".repeat(43);
    }

    @Override
    public void connect(String contactAddress) {
        if (failAccept) {
            throw new TransportException("adresse inconnue");
        }
        acceptedLinks.add(contactAddress);
    }

    @Override
    public void sendMessage(PeerId peer, String text) {
        if (failSendMessage) {
            throw failure("relais injoignable");
        }
        messages.add(new SentMessage(peer, text));
    }

    @Override
    public long sendFile(PeerId peer, Path file) {
        if (failSendFile) {
            throw failure("relais injoignable");
        }
        long id = nextFileId++;
        files.add(new SentFile(peer, file, id));
        return id;
    }

    private RuntimeException failure(String reason) {
        return failOnDisk ? new UncheckedIOException(new AccessDeniedException("contacts.json"))
                : new TransportException(reason);
    }

    /** Fichiers retirés du relais. */
    final List<Long> discarded = new ArrayList<>();
    boolean failDiscard;

    @Override
    public void discardSentFile(long fileId) {
        if (failDiscard) {
            throw failure("fichier déjà supprimé");
        }
        discarded.add(fileId);
    }

    /** Téléchargements demandés : identifiant de fichier → emplacement cible. */
    final Map<Long, Path> downloads = new LinkedHashMap<>();
    boolean failReceive;

    @Override
    public void receiveFile(long fileId, Path target) {
        if (failReceive) {
            throw failure("relais injoignable");
        }
        downloads.put(fileId, target);
    }

    @Override
    public void addListener(Consumer<TransportEvent> listener) {
        listeners.add(listener);
    }

    /** Fins de traitement rendues par les écouteurs asynchrones. */
    final List<CompletableFuture<Void>> handled = new CopyOnWriteArrayList<>();

    @Override
    public void subscribe(
            Function<TransportEvent, CompletableFuture<Void>> listener) {
        listeners.add(event -> handled.add(listener.apply(event)));
    }

    void emit(TransportEvent event) {
        listeners.forEach(l -> l.accept(event));
    }

    @Override
    public void close() {
    }
}
