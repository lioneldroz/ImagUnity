package com.imagunity.scenarios;

import com.imagunity.directory.CentralConfiguration;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Banc de scénarios : une organisation complète, dans la JVM des tests.
 *
 * <ul>
 *   <li>le responsable de l'organisation (sa paire de clés, qui signe les entrées, les révocations et la
 *       configuration centrale de chaque box : nœuds DICOM et routes) ;</li>
 *   <li>le vrai service d'annuaire (base H2 en mémoire) ;</li>
 *   <li>un vrai relais IU-T (base H2 en mémoire, morceaux sur disque), qui ne prend les dépôts que des box
 *       enrôlées et actives ;</li>
 *   <li>des box réelles ({@link Box}), chacune avec son PACS simulé de restitution ({@link FakePacs}) ; leurs bases et
 *       leurs dossiers sont sur disque, si bien qu'une box arrêtée puis redémarrée reprend son état.</li>
 * </ul>
 *
 * <p>Tout est réel sauf les PACS : entrée DICOM et DICOMweb, empaquetage, chiffrement, transport par le relais,
 * annuaire signé, restitution en C-STORE. Les échanges passent par HTTP et DICOM sur la boucle locale. Données
 * synthétiques uniquement ; mots de passe d'essai.
 */
final class Bench implements AutoCloseable {

    final Path dir;
    final Path organizationKey;
    /** Responsable de l'organisation : il signe et publie dans l'annuaire. */
    final Responsible responsible = new Responsible();
    final DirectoryServer directory;
    final RelayServer relay;
    private final Map<String, Box> boxes = new LinkedHashMap<>();

    Bench() {
        try {
            dir = Files.createTempDirectory("imagunity-scenario");
            organizationKey = dir.resolve("organisation.pub.json");
            responsible.writePublicKey(organizationKey);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        directory = new DirectoryServer(dir, organizationKey, responsible.code(), Responsible.PASSWORD);
        responsible.publishTo(directory.url());
        relay = new RelayServer(dir, organizationKey, responsible.code(), directory.url());
        relay.start();
    }

    /** Démarre une box (première fois : identité créée) ; voir {@link Box.Spec}. */
    Box box(Box.Spec spec) {
        Box box = new Box(this, spec);
        boxes.put(spec.name(), box);
        box.start();
        return box;
    }

    /**
     * Fait signer par le responsable, puis publie, la configuration centrale de chaque box du banc, et attend que
     * chacune l'applique : son PACS comme seul nœud (source et destination), ses routes sortantes d'après sa
     * {@link Box.Spec} (les box destinataires désignées par leur nom dans le banc), une route entrante vers son PACS.
     * Publiée après l'appairage : une route vers une box pas encore appairée lancerait son appairage automatique.
     */
    private void configure() {
        Map<Box, Long> published = new LinkedHashMap<>();
        for (Box box : boxes.values()) {
            published.put(box, responsible.configure(box, dicom(box), null));
        }
        published.forEach((box, sequence) -> Waits.await(() -> box.console.configurationSequence() == sequence,
                box.spec.name() + " applique sa configuration centrale n° " + sequence));
    }

    /** Publie la durée de conservation de l'historique d'une box, et attend qu'elle l'applique. */
    void keepHistory(Box box, int days) {
        long sequence = responsible.configure(box, dicom(box), new CentralConfiguration.History(days, null));
        Waits.await(() -> box.console.configurationSequence() == sequence,
                box.spec.name() + " applique sa configuration centrale n° " + sequence);
    }

    /** Bloc DICOM de la configuration centrale d'une box. */
    private CentralConfiguration.Dicom dicom(Box box) {
        CentralConfiguration.Node pacs = new CentralConfiguration.Node("pacs", box.pacsAet(), "127.0.0.1",
                box.pacs.port, true, true);
        List<CentralConfiguration.Route> outgoing = new ArrayList<>();
        box.spec.routes().forEach((calledAet, destination) -> outgoing.add(new CentralConfiguration.Route(
                calledAet.toLowerCase(Locale.ROOT).replace('_', '-'), List.of(), calledAet, Map.of(),
                Map.of(), List.of(boxId(destination)))));
        for (Box.Rule rule : box.spec.rules()) {
            outgoing.add(new CentralConfiguration.Route(rule.name(), List.of(), box.spec.routingAet(), rule.and(),
                    Map.of(), rule.to().stream().map(this::boxId).toList()));
        }
        CentralConfiguration.Route incoming = new CentralConfiguration.Route("vers-pacs", List.of(), null, Map.of(),
                Map.of(), List.of("pacs"));
        return new CentralConfiguration.Dicom(box.aet(), List.of(pacs), outgoing, List.of(incoming));
    }

    /**
     * Identifiant d'annuaire de la box de ce nom ; pour un nom qu'aucune box du banc ne porte, un identifiant fixe
     * qu'aucune box n'a (destination jamais appairée).
     */
    private String boxId(String name) {
        Box box = boxes.get(name);
        return (box != null ? box.boxId() : UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8)))
                .toString();
    }

    /**
     * Met en service des liaisons au départ de {@code from} : enrôle les box qui ne le sont pas encore, appaire
     * {@code from} à chacune des autres, puis publie la configuration centrale de tout le banc.
     */
    void connect(Box from, Box... to) {
        boxes.values().stream().filter(box -> !responsible.enrolled(box)).forEach(responsible::enroll);
        for (Box box : to) {
            pair(from, box);
        }
        configure();
    }

    /**
     * Appaire {@code from} à {@code to} par l'annuaire, sous le nom qu'elle a dans le banc, et attend que la
     * poignée de main signée ait lié les deux box.
     */
    private void pair(Box from, Box to) {
        Waits.await(() -> from.console.directoryView(to.boxId()).map(b -> b.path("reachable").asBoolean()
                        && "ACTIVE".equals(b.path("status").asString())).orElse(false),
                from.spec.name() + " voit " + to.spec.name() + " active dans l'annuaire");
        HttpResponse<String> response = from.console.post("/api/v1/directory/boxes/" + to.boxId() + "/pair",
                "{\"name\":\"" + to.spec.name() + "\"}");
        if (response.statusCode() != 202) {
            throw new IllegalStateException("Appairage refusé : " + response.statusCode() + " " + response.body());
        }
        Waits.await(() -> from.console.peerBoundTo(to.boxId()) && to.console.peerBoundTo(from.boxId()),
                "poignée de main entre " + from.spec.name() + " et " + to.spec.name());
    }

    @Override
    public void close() {
        List<Box> all = new ArrayList<>(boxes.values());
        Collections.reverse(all);
        all.forEach(Box::close);
        relay.close();
        directory.close();
        deleteTree(dir); // bases, morceaux, examens synthétiques : rien ne reste sur le disque
    }

    private static void deleteTree(Path root) {
        try (var files = Files.walk(root)) {
            files.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    // fichier encore ouvert : laissé au nettoyage du dossier temporaire
                }
            });
        } catch (IOException e) {
            // dossier déjà supprimé
        }
    }
}
