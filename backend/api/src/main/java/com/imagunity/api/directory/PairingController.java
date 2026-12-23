package com.imagunity.api.directory;

import com.imagunity.directory.BoxEntry;
import com.imagunity.directory.LocalDirectory;
import com.imagunity.domain.peer.PeerRepository;
import com.imagunity.orchestration.BoxIdentity;
import com.imagunity.orchestration.PairingService;
import com.imagunity.transport.TransportPort;
import java.time.Clock;
import java.util.NoSuchElementException;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Appairage avec une box de l'annuaire.
 *
 * <pre>
 * POST /api/v1/directory/boxes/{boxId}/pair   {"name": "box-b"} : se connecte à l'adresse publiée de cette box (202)
 * </pre>
 * L'appairage par l'annuaire n'est qu'un début : le partenaire n'est autorisé qu'une fois lié à cette box par la
 * poignée de main signée.
 */
@RestController
@RequestMapping("/api/v1/directory")
public class PairingController {

    /** Corps de {@code POST /boxes/{boxId}/pair}. */
    public record PairRequest(String name) {
    }

    private final ObjectProvider<BoxIdentity> identity;
    private final ObjectProvider<LocalDirectory> directory;
    private final Clock clock;
    private final TransportPort transport;
    private final PairingService pairing;
    private final PeerRepository peers;

    public PairingController(ObjectProvider<BoxIdentity> identity, ObjectProvider<LocalDirectory> directory,
                             Clock clock, TransportPort transport, PairingService pairing, PeerRepository peers) {
        this.identity = identity;
        this.directory = directory;
        this.clock = clock;
        this.transport = transport;
        this.pairing = pairing;
        this.peers = peers;
    }

    /**
     * Se connecte à l'adresse publiée d'une box active, de l'organisation ou d'un partenaire dont l'accord couvre les
     * deux box, sous le nom choisi par l'opérateur.
     */
    @PostMapping("/boxes/{boxId}/pair")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void pair(@PathVariable UUID boxId, @RequestBody PairRequest request) {
        BoxIdentity me = identity.getIfAvailable();
        LocalDirectory local = directory.getIfAvailable();
        if (me == null || local == null) {
            throw new NoSuchElementException("Annuaire non activé sur cette box");
        }
        BoxEntry entry = local.entry(boxId).orElseThrow(() -> new NoSuchElementException("Box inconnue : " + boxId));
        if (boxId.equals(me.boxId())) {
            throw new IllegalStateException("C'est cette box");
        }
        if (entry.statusAt(clock.instant()) != BoxEntry.Status.ACTIVE) {
            throw new IllegalStateException("Box « " + entry.displayName() + " » non active dans l'annuaire");
        }
        local.boxRefusal(me.boxId(), boxId).ifPresent(refusal -> {
            throw new IllegalStateException(refusal);
        });
        String address = entry.transport().get(transport.addressKind());
        if (address == null) {
            throw new IllegalStateException("Box « " + entry.displayName() + " » sans adresse de contact publiée");
        }
        if (peers.findAll().stream().anyMatch(p -> boxId.equals(p.boxId()))) {
            throw new IllegalStateException("Box « " + entry.displayName() + " » déjà appairée");
        }
        pairing.join(request.name(), address, boxId);
    }

    /** Appairage impossible dans l'état actuel (box non active, déjà appairée, nom déjà pris…). */
    @ExceptionHandler(IllegalStateException.class)
    ProblemDetail conflict(IllegalStateException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
    }
}
