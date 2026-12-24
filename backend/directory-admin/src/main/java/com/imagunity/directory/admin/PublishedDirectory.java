package com.imagunity.directory.admin;

import com.imagunity.directory.BoxEntry;
import com.imagunity.directory.CentralConfiguration;
import com.imagunity.directory.DirectoryException;
import com.imagunity.directory.EntryVerifier;
import com.imagunity.directory.HybridPublicKey;
import com.imagunity.directory.Json;
import com.imagunity.directory.Recognition;
import com.imagunity.directory.RecognitionVerifier;
import com.imagunity.directory.SerialMemory;
import com.imagunity.directory.SignedDocument;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;

/**
 * Ce que l'annuaire publie, lu par l'outil du responsable et vérifié avec la clé de l'organisation. Un document signé
 * par une autre clé, ou altéré, est laissé de côté : ni montré, ni réémis.
 */
final class PublishedDirectory {

    /** Document publié : son contenu vérifié, et l'original signé. */
    record Published<T>(T content, SignedDocument document) {
    }

    /** Lecture refusée par l'annuaire, avec le statut HTTP de sa réponse. */
    static final class ReadRefused extends DirectoryException {
        final int status;

        ReadRefused(String what, int status) {
            super("Lecture " + what + " refusée par l'annuaire (HTTP " + status + ")");
            this.status = status;
        }
    }

    private static final Consumer<String> IGNORED = reason -> { };

    private final DirectoryCalls calls;
    private final String organization;
    private final HybridPublicKey key;
    private final Clock clock;

    PublishedDirectory(DirectoryCalls calls, String organization, HybridPublicKey key, Clock clock) {
        this.calls = calls;
        this.organization = organization;
        this.key = key;
        this.clock = clock;
    }

    /** Entrées des box de l'organisation, par identifiant. */
    Map<UUID, Published<BoxEntry>> entries() throws IOException {
        return entries("/directory/v1/entries", "des entrées", organization, key);
    }

    /** Entrées des box d'un partenaire reconnu, vérifiées avec sa clé. */
    Map<UUID, Published<BoxEntry>> entries(Recognition.Partner partner) throws IOException {
        return entries("/directory/v1/partners/" + partner.fingerprint() + "/entries", "des entrées du partenaire",
                partner.organization(), partner.publicKey());
    }

    private Map<UUID, Published<BoxEntry>> entries(String path, String what, String owner, HybridPublicKey ownerKey)
            throws IOException {
        EntryVerifier verifier = new EntryVerifier(owner, ownerKey, SerialMemory.inMemory(), clock);
        Map<UUID, Published<BoxEntry>> entries = new LinkedHashMap<>();
        for (Published<BoxEntry> p : read(path, what, "entries", d -> verifier.verify(d).entry(), IGNORED)) {
            entries.put(p.content().boxId(), p);
        }
        return entries;
    }

    /**
     * Reconnaissances de partenaires.
     *
     * @param rejected reçoit la raison pour laquelle un document est laissé de côté
     */
    List<Published<Recognition>> recognitions(Consumer<String> rejected) throws IOException {
        return read("/directory/v1/recognitions", "des reconnaissances", "recognitions",
                d -> new RecognitionVerifier(organization, key, SerialMemory.inMemory()).verify(d), rejected);
    }

    List<Published<Recognition>> recognitions() throws IOException {
        return recognitions(IGNORED);
    }

    /** Documents de configuration centralisée. */
    List<Published<CentralConfiguration>> configurations() throws IOException {
        return read("/directory/v1/configurations", "des configurations", "configurations",
                d -> CentralConfiguration.verify(d, organization, key, clock), IGNORED);
    }

    private <T> List<Published<T>> read(String path, String what, String field, Function<SignedDocument, T> verifier,
                                        Consumer<String> rejected) throws IOException {
        HttpResponse<String> response = calls.read(path);
        if (response.statusCode() != 200) {
            throw new ReadRefused(what, response.statusCode());
        }
        List<Published<T>> list = new ArrayList<>();
        for (JsonNode item : Json.MAPPER.readTree(response.body()).path(field)) {
            try {
                SignedDocument document = SignedDocument.fromJson(item.toString());
                list.add(new Published<>(verifier.apply(document), document));
            } catch (DirectoryException | IllegalArgumentException e) {
                rejected.accept(e.getMessage());
            }
        }
        return list;
    }
}
