package com.imagunity.api.directory;

import com.imagunity.api.box.BoxProperties;
import com.imagunity.directory.LocalDirectory;
import com.imagunity.domain.peer.PeerRepository;
import com.imagunity.orchestration.BoxIdentity;
import com.imagunity.transport.TransportException;
import com.imagunity.transport.TransportPort;
import java.time.Clock;
import java.util.Map;
import java.util.NoSuchElementException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Annuaire signé, vu de la box.
 *
 * <pre>
 * GET  /api/v1/directory                      identité de la box, synchronisation, box connues, organisations
 *                                             partenaires (enabled:false sans annuaire)
 * GET  /api/v1/directory/enrollment-request   demande d'enrôlement signée, avec l'adresse de contact de la box
 * </pre>
 */
@RestController
@RequestMapping("/api/v1/directory")
public class DirectoryController {


    private static final System.Logger LOG = System.getLogger(DirectoryController.class.getName());

    private final ObjectProvider<BoxIdentity> identity;
    private final ObjectProvider<LocalDirectory> directory;
    private final BoxProperties box;
    private final Clock clock;
    private final TransportPort transport;
    private final PeerRepository peers;
    private final ObjectProvider<EnrollmentProgress> progress;

    public DirectoryController(ObjectProvider<BoxIdentity> identity, ObjectProvider<LocalDirectory> directory,
                               BoxProperties box, Clock clock, TransportPort transport, PeerRepository peers,
                               ObjectProvider<EnrollmentProgress> progress) {
        this.identity = identity;
        this.directory = directory;
        this.box = box;
        this.clock = clock;
        this.transport = transport;
        this.peers = peers;
        this.progress = progress;
    }

    @GetMapping
    public DirectoryViews.DirectoryView directory() {
        BoxIdentity me = identity.getIfAvailable();
        LocalDirectory local = directory.getIfAvailable();
        if (me == null || local == null) {
            return DirectoryViews.disabled();
        }
        EnrollmentProgress setup = progress.getIfAvailable();
        return DirectoryViews.of(me, local, transport.addressKind(), peers.findAll(),
                setup == null ? null : setup.view(), clock.instant());
    }

    /** @param name nom proposé pour la box (par défaut, le nom de la box) */
    @GetMapping(path = "/enrollment-request", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> enrollmentRequest(@RequestParam(required = false) String name) {
        BoxIdentity me = identity.getIfAvailable();
        if (me == null) {
            throw new NoSuchElementException("Annuaire non activé sur cette box");
        }
        String displayName = name == null || name.isBlank() ? box.name() : name;
        String request = me.enrollmentRequest(displayName, contactAddresses(), clock.instant()).toJson();
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"demande-" + me.boxId() + ".json\"")
                .body(request);
    }

    /** Adresses de contact pour la demande téléchargée ; aucune si le transport ne peut pas les donner. */
    private Map<String, String> contactAddresses() {
        try {
            return transport.contactAddresses();
        } catch (TransportException e) {
            LOG.log(System.Logger.Level.WARNING, "Demande d''enrôlement sans adresse de contact : {0}", e.getMessage());
            return Map.of();
        }
    }
}
