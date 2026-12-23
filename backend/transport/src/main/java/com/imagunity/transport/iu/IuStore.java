package com.imagunity.transport.iu;

import com.imagunity.directory.Digests;
import com.imagunity.protocol.Codec;
import com.imagunity.transport.PeerId;
import com.imagunity.transport.TransportException;
import com.imagunity.transport.iu.file.IuFileUploader;
import com.imagunity.transport.iu.message.ReceiveQueue;
import com.imagunity.transport.iu.relay.RelayUrl;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * État durable du transport IU-T, dans un dossier de la box : file de réception, contacts, messages à déposer, envois
 * et réceptions de fichiers (avec l'avancement par morceau, pour reprendre après une coupure ou un redémarrage).
 *
 * <pre>
 * file-&lt;relais&gt;.json     file de réception sur chaque relais (identifiant de relève et clé : secrets) ;
 *                        file.json : file d'une version à un seul relais, toujours relue
 * contacts.json          compteur des identifiants locaux, et contacts (box de l'annuaire)
 * sortants/&lt;n&gt;.json      messages scellés, en attente de dépôt
 * recus/&lt;n&gt;.json         messages reçus, pas encore traités par l'orchestrateur
 * envois/&lt;id&gt;.json       envois de fichiers (morceaux et leurs clés)
 * receptions/&lt;id&gt;.json   réceptions de fichiers (description, morceaux déjà écrits)
 * …/&lt;id&gt;.avancement      morceaux téléversés ou reçus depuis la dernière écriture de l'état du même nom
 * </pre>
 * Chaque fichier est écrit à côté puis mis en place d'un coup : une coupure ne laisse pas de fichier tronqué. Les
 * fichiers sont lisibles par la box seule.
 */
final class IuStore {

    private static final System.Logger LOG = System.getLogger(IuStore.class.getName());

    /** Un contact : box de l'annuaire, et l'identifiant local qui la désigne auprès de l'orchestrateur. */
    record Contact(long peerId, UUID boxId) {
    }

    record Contacts(long next, List<Contact> contacts) {
        Contacts {
            contacts = List.copyOf(contacts);
        }
    }

    /**
     * Message scellé en attente de dépôt dans une file de {@code to}.
     *
     * @param slot rang de l'adresse de file du destinataire (une par relais : 0 pour {@code iu}, 1 pour {@code iu-2}…)
     */
    record Pending(long seq, UUID to, String envelope, Instant createdAt, int slot) {
    }

    /** Message reçu et vérifié, acquitté auprès du relais, que les écouteurs n'ont pas encore traité. */
    record Received(long seq, long peerId, String text, Instant receivedAt) {
    }

    /**
     * Envoi d'un fichier.
     *
     * @param state     morceaux sur le relais principal, {@code null} tant qu'ils ne sont pas créés
     * @param announced téléversé et décrit au destinataire ({@code FileSent} émis)
     * @param described description déjà envoyée (annonce anticipée : avant la fin du téléversement)
     * @param copies    copies des morceaux sur les autres relais (redondance)
     * @param failure   motif de l'échec, gardé tant que l'orchestrateur ne l'a pas traité ; {@code null} sinon
     */
    record Outgoing(long fileId, long peerId, UUID boxId, String path, IuFileUploader.UploadState state,
                    boolean announced, Instant createdAt, boolean described, List<IuFileUploader.UploadState> copies,
                    String failure) {

        Outgoing {
            copies = copies == null ? List.of() : List.copyOf(copies);
        }

        Outgoing(long fileId, long peerId, UUID boxId, String path, IuFileUploader.UploadState state,
                 boolean announced, Instant createdAt) {
            this(fileId, peerId, boxId, path, state, announced, createdAt, announced, List.of(), null);
        }

        /** Toutes les copies : la principale d'abord. */
        List<IuFileUploader.UploadState> all() {
            List<IuFileUploader.UploadState> all = new ArrayList<>();
            if (state != null) {
                all.add(state);
            }
            all.addAll(copies);
            return all;
        }

        /** Copies remplacées : la première devient la principale. */
        Outgoing withAll(List<IuFileUploader.UploadState> all) {
            return new Outgoing(fileId, peerId, boxId, path, all.isEmpty() ? null : all.getFirst(), announced,
                    createdAt, described, all.isEmpty() ? List.of() : all.subList(1, all.size()), failure);
        }

        Outgoing describedNow() {
            return new Outgoing(fileId, peerId, boxId, path, state, announced, createdAt, true, copies, failure);
        }

        Outgoing announcedNow() {
            return new Outgoing(fileId, peerId, boxId, path, state, true, createdAt, true, copies, failure);
        }

        /** Envoi abandonné, ses copies retirées des relais. */
        Outgoing failedNow(String reason) {
            return new Outgoing(fileId, peerId, boxId, path, null, announced, createdAt, described, List.of(),
                    reason);
        }

        /** Rien à reprendre : envoyé, ou en échec. */
        boolean ended() {
            return announced || failure != null;
        }
    }

    /** Étapes d'une réception. */
    enum Status {
        /** Description en cours de réception (en plusieurs messages). */
        COLLECTING,
        /** Proposée à l'orchestrateur ; en attente de son accord. */
        OFFERED,
        DOWNLOADING,
        RECEIVED,
        FAILED
    }

    /**
     * Réception d'un fichier.
     *
     * @param description description du fichier, avec les clés de retrait de ses morceaux ; {@code null} tant qu'elle
     *                    est incomplète, et une fois le fichier reçu (les clés ne servent plus)
     */
    record Incoming(long fileId, long peerId, UUID boxId, String transferId, List<String> fragments,
                    String description, String target, List<Integer> done, Status status, Instant createdAt) {

        Incoming {
            fragments = fragments == null ? null : Collections.unmodifiableList(new ArrayList<>(fragments));
            done = List.copyOf(done);
        }

        Incoming with(Status next) {
            return new Incoming(fileId, peerId, boxId, transferId, fragments, description, target, done, next,
                    createdAt);
        }

        /** Avec ces morceaux en plus parmi ceux déjà reçus. */
        Incoming withDone(Collection<Integer> more) {
            Set<Integer> all = new TreeSet<>(done);
            all.addAll(more);
            return new Incoming(fileId, peerId, boxId, transferId, fragments, description, target, List.copyOf(all),
                    status, createdAt);
        }

        /** Fichier reçu et vérifié : ni description ni avancement, seul le résultat est encore utile. */
        Incoming received() {
            return new Incoming(fileId, peerId, boxId, transferId, null, null, target, List.of(), Status.RECEIVED,
                    createdAt);
        }
    }

    /**
     * Premier identifiant local des contacts et des fichiers. Valeur historique, à ne pas changer : les box déjà
     * installées gardent ainsi leur numérotation.
     */
    static final long FIRST_ID = 1_000_000;

    /** Essais, au plus, pour remplacer un fichier dont l'accès est refusé. */
    static final int REPLACE_ATTEMPTS = 8;
    private static final long FIRST_PAUSE_MS = 5;

    private final Path dir;

    IuStore(Path dir) {
        this.dir = dir;
        try {
            for (String sub : List.of("sortants", "recus", "envois", "receptions")) {
                Files.createDirectories(dir.resolve(sub));
            }
        } catch (IOException e) {
            throw new TransportException("Dossier d'état IU-T inutilisable : " + dir, e);
        }
    }

    // --- File de réception ---

    /** Nom de fichier propre à un relais. */
    private static String key(URI relay) {
        return Digests.hex(RelayUrl.normalize(relay.toString()).getBytes(StandardCharsets.UTF_8))
                .substring(0, 16);
    }

    /** File de réception de la box sur ce relais. */
    synchronized Optional<ReceiveQueue> queue(URI relay) {
        Optional<ReceiveQueue> keyed = read(dir.resolve("file-" + key(relay) + ".json"))
                .map(ReceiveQueue::fromJson);
        if (keyed.isPresent()) {
            return keyed;
        }
        String wanted = RelayUrl.normalize(relay.toString());
        return read(dir.resolve("file.json")).map(ReceiveQueue::fromJson)
                .filter(q -> RelayUrl.normalize(q.relay()).equals(wanted));
    }

    synchronized void saveQueue(ReceiveQueue queue) {
        write(dir.resolve("file-" + key(URI.create(queue.relay())) + ".json"), queue.toJson());
    }

    /**
     * Identifiant de dépôt réservé par la box sur ce relais, publié dans sa demande d'enrôlement avant la création de
     * sa file.
     *
     * @param primary relais principal : un identifiant réservé par une version à un seul relais lui revient
     */
    synchronized Optional<String> reservedSendId(URI relay, boolean primary) {
        Optional<String> keyed = read(dir.resolve("file-reservee-" + key(relay) + ".txt")).map(String::strip);
        if (keyed.isPresent() || !primary) {
            return keyed;
        }
        return read(dir.resolve("file-reservee.txt")).map(String::strip);
    }

    synchronized void saveReservedSendId(URI relay, String sendId) {
        write(dir.resolve("file-reservee-" + key(relay) + ".txt"), sendId);
    }

    // --- Contacts et identifiants ---

    private Contacts contacts() {
        return read(dir.resolve("contacts.json")).map(j -> Codec.json().readValue(j, Contacts.class))
                .orElse(new Contacts(FIRST_ID, List.of()));
    }

    /** Identifiant local neuf (contacts et fichiers), jamais réattribué. */
    synchronized long nextId() {
        Contacts current = contacts();
        write(dir.resolve("contacts.json"), Codec.json().writeValueAsString(
                new Contacts(current.next() + 1, current.contacts())));
        return current.next();
    }

    synchronized Optional<Contact> contactOf(UUID boxId) {
        return contacts().contacts().stream().filter(c -> c.boxId().equals(boxId)).findFirst();
    }

    synchronized Optional<Contact> contact(long peerId) {
        return contacts().contacts().stream().filter(c -> c.peerId() == peerId).findFirst();
    }

    /** Box de ce contact. */
    UUID boxOf(PeerId peer) {
        return contact(peer.value()).map(Contact::boxId)
                .orElseThrow(() -> new TransportException("Contact IU-T inconnu : " + peer));
    }

    /** Contact de cette box, créé s'il n'existe pas ; {@code created} dit lequel. */
    synchronized Contact addContact(UUID boxId, boolean[] created) {
        Optional<Contact> existing = contactOf(boxId);
        if (existing.isPresent()) {
            created[0] = false;
            return existing.get();
        }
        Contacts current = contacts();
        Contact contact = new Contact(current.next(), boxId);
        List<Contact> all = new ArrayList<>(current.contacts());
        all.add(contact);
        write(dir.resolve("contacts.json"), Codec.json().writeValueAsString(new Contacts(current.next() + 1, all)));
        created[0] = true;
        return contact;
    }

    // --- Messages à déposer ---

    synchronized void addPending(UUID to, byte[] envelope, Instant now) {
        addPending(to, 0, envelope, now);
    }

    synchronized void addPending(UUID to, int slot, byte[] envelope, Instant now) {
        long seq = nextId();
        write(dir.resolve("sortants").resolve(String.format("%019d.json", seq)), Codec.json().writeValueAsString(
                new Pending(seq, to, Codec.base64Url(envelope), now, slot)));
    }

    synchronized List<Pending> pending() {
        return list("sortants", Pending.class).stream().sorted(Comparator.comparingLong(Pending::seq)).toList();
    }

    synchronized void removePending(long seq) {
        delete(dir.resolve("sortants").resolve(String.format("%019d.json", seq)));
    }

    // --- Messages reçus, à traiter ---

    synchronized Received addReceived(long peerId, String text, Instant now) {
        Received received = new Received(nextId(), peerId, text, now);
        write(receivedFile(received.seq()), Codec.json().writeValueAsString(received));
        return received;
    }

    synchronized List<Received> received() {
        return list("recus", Received.class);
    }

    synchronized void removeReceived(long seq) {
        delete(receivedFile(seq));
    }

    private Path receivedFile(long seq) {
        return dir.resolve("recus").resolve(String.format("%019d.json", seq));
    }

    // --- Envois ---

    /** Enregistre l'état complet d'un envoi, avancement compris. */
    synchronized void save(Outgoing outgoing) {
        write(dir.resolve("envois").resolve(outgoing.fileId() + ".json"), Codec.json().writeValueAsString(outgoing));
        delete(progressFile("envois", outgoing.fileId()));
    }

    /** Note un morceau téléversé sur ce relais, sans réécrire l'état de l'envoi. */
    synchronized void markUploaded(long fileId, String relay, int index) {
        appendProgress(progressFile("envois", fileId), index, relay);
    }

    synchronized Optional<Outgoing> outgoing(long fileId) {
        return read(dir.resolve("envois").resolve(fileId + ".json"))
                .map(j -> withProgress(Codec.json().readValue(j, Outgoing.class)));
    }

    synchronized List<Outgoing> outgoing() {
        return list("envois", Outgoing.class).stream().map(this::withProgress).toList();
    }

    private Outgoing withProgress(Outgoing outgoing) {
        Map<String, Set<Integer>> uploaded = progress(progressFile("envois", outgoing.fileId()));
        return uploaded.isEmpty() ? outgoing : outgoing.withAll(outgoing.all().stream()
                .map(copy -> copy.withUploaded(uploaded.getOrDefault(copy.relay(), Set.of()))).toList());
    }

    synchronized void deleteOutgoing(long fileId) {
        delete(progressFile("envois", fileId));
        delete(dir.resolve("envois").resolve(fileId + ".json"));
    }

    // --- Réceptions ---

    /** Enregistre l'état complet d'une réception, avancement compris. */
    synchronized void save(Incoming incoming) {
        Path progress = progressFile("receptions", incoming.fileId());
        if (incoming.status() == Status.DOWNLOADING && incoming.done().isEmpty()) {
            // Téléchargement repris de zéro (autre emplacement) : l'ancien avancement ne doit jamais s'y appliquer. Dans
            // les autres cas, il n'est supprimé qu'une fois repris dans l'état : un arrêt brutal ne le perd pas.
            delete(progress);
        }
        write(dir.resolve("receptions").resolve(incoming.fileId() + ".json"),
                Codec.json().writeValueAsString(incoming));
        delete(progress);
    }

    /** Note un morceau reçu et écrit, sans réécrire l'état de la réception. */
    synchronized void markReceived(long fileId, int index) {
        appendProgress(progressFile("receptions", fileId), index, RECEIVED_CHUNK);
    }

    synchronized Optional<Incoming> incoming(long fileId) {
        return read(dir.resolve("receptions").resolve(fileId + ".json"))
                .map(j -> withProgress(Codec.json().readValue(j, Incoming.class)));
    }

    private Incoming withProgress(Incoming incoming) {
        Set<Integer> received = progress(progressFile("receptions", incoming.fileId())).get(RECEIVED_CHUNK);
        return received == null || incoming.status() != Status.DOWNLOADING ? incoming : incoming.withDone(received);
    }

    synchronized Optional<Incoming> incoming(UUID boxId, String transferId) {
        return incoming().stream().filter(i -> i.boxId().equals(boxId) && i.transferId().equals(transferId))
                .findFirst();
    }

    synchronized List<Incoming> incoming() {
        return list("receptions", Incoming.class).stream().map(this::withProgress).toList();
    }

    synchronized void deleteIncoming(long fileId) {
        delete(progressFile("receptions", fileId));
        delete(dir.resolve("receptions").resolve(fileId + ".json"));
    }

    // --- Avancement par morceau ---

    /** Origine notée pour un morceau reçu (pour un morceau téléversé : le relais). */
    private static final String RECEIVED_CHUNK = "recu";
    private static final Pattern PROGRESS = Pattern.compile("(\\d{1,9}) (\\S+);");

    private Path progressFile(String sub, long fileId) {
        return dir.resolve(sub).resolve(fileId + ".avancement");
    }

    /**
     * Ajoute un morceau, forcé sur le disque. La fin de ligne est écrite avant et le {@code ;} après : un ajout coupé
     * n'est jamais lu comme un autre rang, même complété par l'ajout suivant.
     */
    private static void appendProgress(Path file, int index, String origin) {
        try {
            boolean created = !Files.exists(file);
            append(file, "\n" + index + " " + origin + ";");
            if (created) {
                restrict(file);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void append(Path file, String text) throws IOException {
        try (FileChannel channel = FileChannel.open(file,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            ByteBuffer bytes = ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8));
            while (bytes.hasRemaining()) {
                channel.write(bytes);
            }
            channel.force(true);
        }
    }

    /** Morceaux notés, par origine. */
    private static Map<String, Set<Integer>> progress(Path file) {
        Map<String, Set<Integer>> progress = new HashMap<>();
        read(file).ifPresent(text -> text.lines().map(PROGRESS::matcher).filter(Matcher::matches)
                .forEach(m -> progress.computeIfAbsent(m.group(2), k -> new HashSet<>())
                        .add(Integer.parseInt(m.group(1)))));
        return progress;
    }

    // --- Fichiers ---

    private <T> List<T> list(String sub, Class<T> type) {
        List<Path> paths;
        try (Stream<Path> files = Files.list(dir.resolve(sub))) {
            paths = files.filter(p -> p.getFileName().toString().endsWith(".json")).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        List<T> all = new ArrayList<>();
        for (Path p : paths) {
            try {
                all.add(Codec.json().readValue(readString(p), type));
            } catch (RuntimeException e) {
                // Fichier abîmé (coupure de courant, disque) : mis de côté, sans quoi il ferait échouer chaque
                // lecture du dossier, donc tous les dépôts, envois ou réceptions, et pas seulement le sien.
                LOG.log(System.Logger.Level.ERROR, "État IU-T illisible, mis de côté : " + p, e);
                try {
                    Files.move(p, p.resolveSibling(p.getFileName() + ".illisible"),
                            StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException moveFailed) {
                    LOG.log(System.Logger.Level.WARNING, "Fichier illisible non déplacé : " + p, moveFailed);
                }
            }
        }
        return all;
    }

    private static Optional<String> read(Path file) {
        if (!Files.exists(file)) {
            return Optional.empty();
        }
        return Optional.of(readString(file));
    }

    private static String readString(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void write(Path file, String content) {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            // Écrit et forcé sur le disque avant d'être mis en place : sans cela, une coupure de courant peut laisser,
            // sous le nom définitif, un fichier vide (écriture retardée du système de fichiers).
            try (FileChannel channel = FileChannel.open(tmp,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE)) {
                ByteBuffer bytes = ByteBuffer.wrap(content.getBytes(StandardCharsets.UTF_8));
                while (bytes.hasRemaining()) {
                    channel.write(bytes);
                }
                channel.force(true);
            }
            restrict(tmp);
            replace(tmp, file, IuStore::move);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Met un fichier en place, en remplaçant l'ancien ; remplaçable dans les tests. */
    @FunctionalInterface
    interface Mover {
        void move(Path from, Path to) throws IOException;
    }

    private static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * Met {@code tmp} en place de {@code file}, avec de nouveaux essais si l'accès est refusé. Windows refuse de
     * remplacer un fichier qu'un autre programme (antivirus, indexation) tient ouvert, en général quelques
     * millisecondes. Attentes doublées à chaque essai, 635 ms en tout : au-delà, le refus est durable et remonte.
     */
    static void replace(Path tmp, Path file, Mover mover) throws IOException {
        long pause = FIRST_PAUSE_MS;
        for (int attempt = 1; ; attempt++) {
            try {
                mover.move(tmp, file);
                return;
            } catch (AccessDeniedException e) {
                if (attempt == REPLACE_ATTEMPTS) {
                    throw e;
                }
                try {
                    Thread.sleep(pause);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt(); // arrêt de la box : on n'insiste pas
                    throw e;
                }
                pause *= 2;
            }
        }
    }

    private static void restrict(Path file) throws IOException {
        try {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException e) {
            // système de fichiers sans droits POSIX
        }
    }

    private static void delete(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // --- Messages déjà traités (anti-rejeu, gardé au redémarrage) ---

    private Path seenFile() {
        return dir.resolve("messages-vus.txt");
    }

    /** Identifiants des messages déjà traités, avec leur date de traitement. */
    synchronized Map<String, Instant> seenMessages() {
        Map<String, Instant> seen = new LinkedHashMap<>();
        try {
            if (Files.exists(seenFile())) {
                for (String line : Files.readAllLines(seenFile())) {
                    String[] parts = line.split(" ", 2);
                    if (parts.length == 2) {
                        try {
                            seen.put(parts[0], Instant.parse(parts[1]));
                        } catch (DateTimeParseException e) {
                            // ligne abîmée : ignorée
                        }
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return seen;
    }

    synchronized void markSeen(String messageId, Instant at) {
        try {
            Files.writeString(seenFile(), messageId + " " + at + "\n", StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Oublie les messages traités avant {@code limit}. */
    synchronized void forgetSeenBefore(Instant limit) {
        Map<String, Instant> kept = seenMessages();
        kept.values().removeIf(at -> at.isBefore(limit));
        StringBuilder text = new StringBuilder();
        kept.forEach((id, at) -> text.append(id).append(' ').append(at).append('\n'));
        write(seenFile(), text.toString());
    }
}
