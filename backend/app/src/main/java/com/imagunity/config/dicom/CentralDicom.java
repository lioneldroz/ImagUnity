package com.imagunity.config.dicom;

import com.imagunity.dicom.input.CentralInput;
import com.imagunity.dicom.input.RouteRefusedException;
import com.imagunity.dicom.restore.DicomRestorer;
import com.imagunity.dicom.restore.DicomValidationException;
import com.imagunity.dicom.restore.RestoreConfig;
import com.imagunity.directory.LocalDirectory;
import com.imagunity.domain.peer.PeerRepository;
import com.imagunity.rules.DicomRouting;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.dcm4che3.data.Attributes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Nœuds et routes DICOM de la configuration centralisée, appliqués par la box sans redémarrage :
 * <ul>
 *   <li>entrée DICOM : sources admises (AET, et adresse si le nœud en a une), AET appelés, routes sortantes vers des
 *       box, désignées par leur identifiant d'annuaire et résolues en contacts appairés ;</li>
 *   <li>restitution : routes entrantes, vers un ou plusieurs PACS selon la box émettrice et le contenu, sous l'AET
 *       de la box fixé par la configuration ;</li>
 * </ul>
 */
public final class CentralDicom {

    private static final Logger LOG = LoggerFactory.getLogger(CentralDicom.class);

    private final Supplier<Optional<DicomRouting>> routing;
    private final PeerRepository peers;
    private final LocalDirectory directory;
    private final DeviceChecks devices;

    /**
     * @param routing configuration DICOM centrale en vigueur
     * @param devices où noter les connexions des sources, acceptées ou refusées
     */
    public CentralDicom(Supplier<Optional<DicomRouting>> routing, PeerRepository peers, LocalDirectory directory,
                        DeviceChecks devices) {
        this.routing = routing;
        this.peers = peers;
        this.directory = directory;
        this.devices = devices;
    }

    /** Entrée DICOM centrale, si la configuration appliquée en fixe une. */
    public Optional<CentralInput> input() {
        return routing.get().map(Input::new);
    }

    /** Choix des PACS de restitution, si la configuration appliquée a des routes entrantes. */
    public Optional<DicomRestorer.Router> router() {
        return routing.get().filter(d -> !d.incoming().isEmpty()).map(Router::new);
    }

    private final class Input implements CentralInput {

        private final DicomRouting d;

        Input(DicomRouting d) {
            this.d = d;
        }

        @Override
        public boolean callingAllowed(String callingAet, InetAddress from) {
            Optional<DicomRouting.Node> node = d.source(callingAet);
            if (node.isEmpty()) {
                return false;
            }
            String host = node.get().host();
            String name = node.get().name();
            if (host == null) {
                devices.received(name);
                return true;
            }
            try {
                for (InetAddress address : InetAddress.getAllByName(host)) {
                    if (address.equals(from)) {
                        devices.received(name);
                        return true;
                    }
                }
                LOG.warn("Source {} : connexion depuis {}, attendue depuis {}", callingAet,
                        from == null ? "?" : from.getHostAddress(), host);
            } catch (UnknownHostException e) {
                LOG.warn("Source {} : adresse {} introuvable", callingAet, host);
            }
            devices.refused(name, from == null ? "?" : from.getHostAddress());
            return false;
        }

        @Override
        public boolean calledKnown(String calledAet) {
            return d.calledAets().contains(calledAet);
        }

        @Override
        public List<String> destinations(String source, String calledAet, Attributes dataset) {
            DicomRouting.Outgoing route = d.outgoingFor(source, calledAet, dataset).orElseThrow(() ->
                    new RouteRefusedException("Aucune route sortante ne correspond (source " + source + ", AET "
                            + calledAet + ")"));
            List<String> names = new ArrayList<>();
            List<String> missing = new ArrayList<>();
            // Une requête par box désignée (en général une ou deux), et non la liste entière des partenaires.
            for (UUID box : route.to()) {
                peers.findByBoxId(box).ifPresentOrElse(p -> names.add(p.name()), () -> missing.add(label(box)));
            }
            if (!missing.isEmpty()) {
                throw new RouteRefusedException("Route " + route.name() + " : box " + String.join(", ", missing)
                        + " pas encore appairée(s) (appairage automatique en cours)");
            }
            return names;
        }
    }

    private final class Router implements DicomRestorer.Router {

        private final DicomRouting d;

        Router(DicomRouting d) {
            this.d = d;
        }

        @Override
        public List<RestoreConfig> targets(UUID origin, Attributes dataset) throws DicomValidationException {
            DicomRouting.Incoming route = d.incomingFor(origin, dataset).orElseThrow(() ->
                    new DicomValidationException("Aucune route entrante ne correspond (box émettrice "
                            + (origin == null ? "inconnue" : label(origin)) + ")"));
            if (d.aet() == null) {
                throw new DicomValidationException("AET de la box absent de sa configuration centrale : "
                        + "restitution impossible");
            }
            List<RestoreConfig> targets = new ArrayList<>();
            for (String name : route.to()) {
                targets.add(target(name));
            }
            return targets;
        }

        @Override
        public boolean uses(RestoreConfig target) {
            return d.aet() != null && d.incoming().stream().flatMap(route -> route.to().stream())
                    .anyMatch(name -> target(name).equals(target));
        }

        private RestoreConfig target(String name) {
            DicomRouting.Node node = d.nodes().get(name);
            return new RestoreConfig(node.host(), node.port(), node.aet(), d.aet());
        }
    }

    private String label(UUID box) {
        return directory.entry(box).map(e -> "« " + e.displayName() + " »").orElse(box.toString());
    }
}
