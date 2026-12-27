package com.imagunity.release;

import com.imagunity.crypto.TrustException;
import java.io.Console;
import java.io.IOException;
import java.io.PrintStream;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;

/**
 * Mises à jour signées : outil de l'éditeur, et lanceur de la box.
 *
 * <pre>
 * Éditeur (poste hors ligne qui garde la clé) :
 *   cle-creer  --editeur &lt;nom&gt; --cles &lt;fichier&gt; [--sans-phrase]
 *   empreinte  --cle-publique &lt;fichier&gt;
 *   signer     --cles &lt;fichier&gt; --artefact &lt;jar&gt; --registre &lt;registre&gt; [--sortie &lt;manifeste&gt;]
 *              (version lue dans le jar, numéro suivant du registre, registre mis à jour ;
 *               sans registre : --version &lt;v&gt; --sequence &lt;n&gt;)
 *   verifier   --cle-publique &lt;fichier&gt; --manifeste &lt;fichier&gt; --artefact &lt;jar&gt;
 *
 * Box (au démarrage, avant le logiciel) :
 *   choisir    écrit sur la sortie standard « jar TAB version TAB n° » de la version à exécuter
 *   choisir --essai
 *              sous systemd : une nouvelle version est mise à l'essai, jusqu'au verdict de « surveiller ». Écrit la même
 *              ligne dans $RUNTIME_DIRECTORY/choix, suivie de « TAB n° confirmé TAB n° écarté TAB version écartée »
 *              (0 et - : aucune). Un n° confirmé inférieur au n° choisi : cette version est à l'essai. N'interroge pas
 *              le serveur : le démarrage de la box ne dépend ni du réseau, ni de la durée d'un téléchargement
 *   preparer-base --numero &lt;n&gt; --confirmee &lt;n&gt;
 *              sous le compte de la box : copie la base avant un essai, la remet en place après un essai manqué
 *
 * Box (verdict d'un essai) :
 *   surveiller                attend que la box réponde, puis confirme la version à l'essai, ou l'écarte
 *   confirmer  --numero &lt;n&gt;   la box répond : version retenue, plus de retour possible
 *   ecarter    --numero &lt;n&gt;   elle ne répond pas : le démarrage suivant reprend la version précédente
 *
 * Box (mise à jour automatique, logiciel en marche) :
 *   mettre-a-jour             télécharge, attend la fin des réceptions DICOM, puis redémarre la box
 *   telecharger  installe une version plus récente (dépôt, serveur) sans la démarrer ; écrit « nouvelle TAB n° »
 *                si une version plus récente que celle en marche est prête (redémarrer la box), sinon « a-jour TAB n° »
 *   interroger [--complet]    lit et vérifie ce que publie le serveur, sans rien installer ; --complet : télécharge
 *                             aussi le lanceur publié, pour prouver que le téléchargement marche
 *
 * Box (services systemd, par lanceur.sh) :
 *   amorcer &lt;commande&gt;        exécute « choisir --essai », « surveiller » ou « mettre-a-jour » avec le lanceur en place,
 *                             et essaie un nouveau lanceur ({@link Bootstrap})
 * </pre>
 *
 * La phrase de passe de la clé de l'éditeur vient de {@code IMAGUNITY_PHRASE_EDITEUR}, sinon elle est demandée au
 * terminal (deux fois à la création).
 */
public final class ReleaseTool {

    private final PrintStream err;
    private final PublisherCommands publisher;
    private final BoxCommands box;

    ReleaseTool(PrintStream out, PrintStream err, Clock clock, Map<String, String> environment,
                PublisherCommands.Prompt prompt, HttpClient http) {
        this.err = err;
        this.publisher = new PublisherCommands(out, err, clock, environment, prompt);
        this.box = new BoxCommands(out, err, clock, environment, http);
    }

    public static void main(String[] args) {
        Console console = System.console();
        PublisherCommands.Prompt prompt = console == null ? label -> null
                : label -> console.readPassword("%s : ", label);
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL).build();
        System.exit(new ReleaseTool(System.out, System.err, Clock.systemUTC(), System.getenv(), prompt, http)
                .run(args));
    }

    /** Exécute une commande ; renvoie le code de sortie (0 : succès, 1 : refus ou erreur, 2 : usage). */
    int run(String[] args) {
        try {
            if (args.length > 0 && args[0].equals("amorcer")) {
                return box.bootstrap(this::run, Arrays.copyOfRange(args, 1, args.length));
            }
            Options options = Options.parse(args);
            switch (args[0]) {
                case "cle-creer" -> publisher.createKey(options);
                case "empreinte" -> publisher.fingerprint(options);
                case "signer" -> publisher.sign(options);
                case "verifier" -> publisher.verify(options);
                case "choisir" -> box.choose(options.has("essai"));
                case "telecharger" -> box.download();
                case "mettre-a-jour" -> {
                    return box.update();
                }
                case "interroger" -> box.query(options.has("complet"));
                case "surveiller" -> {
                    return box.watch();
                }
                case "confirmer" -> box.confirm(options.requireNumber("numero"));
                case "ecarter" -> box.reject(options.requireNumber("numero"));
                case "preparer-base" -> box.prepareDatabase(options.requireNumber("numero"),
                        options.requireNumber("confirmee"));
                default -> throw new IllegalStateException("Commande sans traitement : " + args[0]);
            }
            return 0;
        } catch (Options.UsageException e) {
            return usage(e.getMessage());
        } catch (ReleaseException | TrustException | IllegalArgumentException | IOException e) {
            err.println("Erreur : " + e.getMessage());
            return 1;
        }
    }

    private int usage(String problem) {
        err.println(problem);
        err.println("""
                Usage :
                  cle-creer  --editeur <nom> --cles <fichier> [--sans-phrase]
                  empreinte  --cle-publique <fichier>
                  signer     --cles <fichier> --artefact <jar> --registre <registre-versions.json>
                             [--sortie <manifeste>]
                             (sans registre : --version <v> --sequence <n>)
                  verifier   --cle-publique <fichier> --manifeste <fichier> --artefact <jar>
                  choisir    [--essai]   (box : configuration par IMAGUNITY_RELEASE_*)
                  telecharger (box en marche : installe une version plus récente, sans la démarrer)
                  mettre-a-jour (box sous systemd : télécharge, puis redémarre la box au moment calme)
                  surveiller (box sous systemd : verdict sur la version à l'essai)
                  interroger [--complet]   (box : lit et vérifie ce que publie le serveur, sans rien installer)
                  amorcer    choisir --essai | surveiller | mettre-a-jour   (box sous systemd : avec le bon lanceur)
                  confirmer  --numero <n>   (box : essai réussi, version retenue)
                  ecarter    --numero <n>   (box : essai manqué, retour à la version précédente)
                  preparer-base --numero <n> --confirmee <n>   (box : copie ou remise en place de sa base)""");
        return 2;
    }
}
