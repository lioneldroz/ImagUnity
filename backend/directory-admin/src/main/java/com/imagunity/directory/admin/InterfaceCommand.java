package com.imagunity.directory.admin;

import java.awt.Desktop;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.Map;

/** Commande {@code interface} : page locale du responsable, voir {@link LocalInterface}. */
final class InterfaceCommand extends AdminCommand {

    InterfaceCommand(Terminal terminal, Map<String, String> options) {
        super(terminal, options);
    }

    /**
     * Interface locale : page servie sur 127.0.0.1 qui liste les demandes en attente et les fait valider (signature
     * sur ce poste, publication) ou refuser ; s'arrête depuis la page ou par Ctrl+C.
     */
    int run() throws IOException {
        Path keys = Path.of(require("cles"));
        Path codes = Path.of(require("codes"));
        // Compte de dépôt : fourni au lancement, sinon saisi dans la page (onglet « Démarrage »).
        LocalInterface.Accounts accounts = new LocalInterface.Accounts(givenAccount());
        DirectoryCalls calls = new DirectoryCalls(require("annuaire"), accounts::get);
        long days = validityDays("90");
        int port = Integer.parseInt(options.getOrDefault("port", "0"));
        if (days < 1 || days > 3650 || port < 0 || port > 65535) {
            throw new IllegalArgumentException("Validité (1 à 3650 jours) ou port (0 à 65535) hors limites");
        }
        char[] phrase = givenPassphrase(AdminTool.ORGANIZATION_PASSPHRASE);
        try (LocalInterface ui = LocalInterface.start(keys, codes, calls, days, port, clock, out,
                phrase, accounts)) {
            out.println("Interface du responsable : " + ui.url());
            if (!ui.initialized()) {
                out.println("Aucune organisation dans " + keys.toAbsolutePath() + " : la page propose de la créer "
                        + "(onglet « Démarrage »).");
            }
            out.println("À ouvrir dans le navigateur de ce poste (adresse personnelle, ne pas la partager) ; "
                    + "arrêt par le bouton « Quitter » ou Ctrl+C.");
            if (options.containsKey("ouvrir")) {
                browse(ui.url());
            }
            ui.awaitClose();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        out.println("Interface arrêtée");
        return 0;
    }

    private void browse(URI url) {
        try {
            Desktop.getDesktop().browse(url);
        } catch (IOException | RuntimeException e) {
            err.println("Navigateur non ouvert (" + e.getClass().getSimpleName() + ") : ouvrir l'adresse à la main");
        }
    }
}
