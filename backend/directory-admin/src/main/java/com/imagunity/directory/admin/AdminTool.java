package com.imagunity.directory.admin;

import com.imagunity.directory.DirectoryException;
import com.imagunity.directory.JavaRuntimeCheck;
import java.io.Console;
import java.io.IOException;
import java.io.PrintStream;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Outil du responsable de l'organisation (et, en attendant son intégration, de l'installateur d'une box).
 *
 * <pre>
 * organisation-creer --organisation &lt;id&gt; --cles &lt;fichier&gt;
 * empreinte          --cle-publique &lt;fichier&gt;
 * box-demande        --cles &lt;fichier&gt; --box-id &lt;uuid&gt; --nom &lt;nom&gt; [--iu &lt;adresse&gt;] --sortie &lt;fichier&gt;
 * enroler            --cles &lt;clé organisation&gt; --demande &lt;fichier&gt; [--validite-jours 90] [--serie 1] --sortie &lt;fichier&gt;
 * revoquer           --cles &lt;clé organisation&gt; --entree &lt;fichier&gt; --motif &lt;texte&gt; --sortie &lt;fichier&gt;
 * verifier           --cle-publique &lt;fichier&gt; --entree &lt;fichier&gt;
 * publier            --annuaire &lt;url&gt; --entree &lt;fichier&gt; [--compte &lt;utilisateur:mot de passe&gt;]
 * proteger           --cles &lt;fichier&gt; [--box]
 * interface          --cles &lt;clé organisation&gt; --codes &lt;fichier&gt; --annuaire &lt;url&gt; [--port 0] [--ouvrir]
 * </pre>
 * Les clés privées sont chiffrées par phrase de passe : elle vient de {@code IMAGUNITY_PHRASE_ORGANISATION} (clé du
 * responsable) ou {@code IMAGUNITY_PHRASE_BOX} (clé d'une box), sinon elle est demandée au terminal (deux fois à la
 * création). {@code --sans-phrase} crée une clé en clair (déconseillé).
 * Pour {@code publier}, le compte peut venir de la variable {@code IMAGUNITY_ANNUAIRE_COMPTE} (préférable : un
 * argument de ligne de commande est visible des autres utilisateurs de la machine).
 */
public final class AdminTool {

    static final String ACCOUNT_VARIABLE = "IMAGUNITY_ANNUAIRE_COMPTE";
    static final String ORGANIZATION_PASSPHRASE = "IMAGUNITY_PHRASE_ORGANISATION";
    static final String BOX_PASSPHRASE = "IMAGUNITY_PHRASE_BOX";

    /** Saisie masquée au terminal ; {@code null} si aucun terminal. */
    @FunctionalInterface
    interface Prompt {
        char[] ask(String label);

        /** Réponse visible (confirmation) ; par défaut comme {@link #ask}. */
        default String answer(String label) {
            char[] answer = ask(label);
            return answer == null ? null : new String(answer);
        }
    }

    private final AdminCommand.Terminal terminal;

    AdminTool(PrintStream out, PrintStream err, Clock clock, Map<String, String> environment) {
        this(out, err, clock, environment, label -> null);
    }

    AdminTool(PrintStream out, PrintStream err, Clock clock, Map<String, String> environment, Prompt prompt) {
        this.terminal = new AdminCommand.Terminal(out, err, clock, environment, prompt);
    }

    public static void main(String[] args) {
        JavaRuntimeCheck.warnIfVulnerable();
        Console console = System.console();
        Prompt prompt = console == null ? label -> null : new Prompt() {
            @Override
            public char[] ask(String label) {
                return console.readPassword("%s : ", label);
            }

            @Override
            public String answer(String label) {
                return console.readLine("%s : ", label);
            }
        };
        System.exit(new AdminTool(System.out, System.err, Clock.systemUTC(), System.getenv(), prompt).run(args));
    }

    /** Exécute une commande ; renvoie le code de sortie (0 : succès, 1 : refus ou erreur, 2 : usage). */
    int run(String[] args) {
        if (args.length == 0) {
            return usage("Commande manquante");
        }
        Map<String, String> options;
        try {
            options = options(args);
        } catch (IllegalArgumentException e) {
            return usage(e.getMessage());
        }
        try {
            return switch (args[0]) {
                case "organisation-creer" -> new KeyCommands(terminal, options).createOrganization();
                case "empreinte" -> new KeyCommands(terminal, options).fingerprint();
                case "box-demande" -> new KeyCommands(terminal, options).boxRequest();
                case "enroler" -> new EntryCommands(terminal, options).enroll();
                case "revoquer" -> new EntryCommands(terminal, options).revoke();
                case "verifier" -> new EntryCommands(terminal, options).verify();
                case "publier" -> new EntryCommands(terminal, options).publish();
                case "proteger" -> new KeyCommands(terminal, options).protect();
                case "configuration-signer" -> new ConfigurationCommands(terminal, options).signConfiguration();
                case "configuration-publier" -> new ConfigurationCommands(terminal, options).publishConfiguration();
                case "essai-connexion" -> new ConfigurationCommands(terminal, options).requestTest();
                case "code-creer" -> new EntryCommands(terminal, options).createCode();
                case "enroler-attente" -> new EntryCommands(terminal, options).enrollPending();
                case "renouveler" -> new EntryCommands(terminal, options).renewAll();
                case "interface" -> new InterfaceCommand(terminal, options).run();
                case "reconnaitre" -> new FederationCommands(terminal, options).recognize();
                case "reconnaissances" -> new FederationCommands(terminal, options).listRecognitions();
                case "reconnaissance-revoquer" -> new FederationCommands(terminal, options).revokeRecognition();
                case "fraicheur-deleguer" -> new FreshnessCommands(terminal, options).delegateFreshness();
                case "fraicheur-verifier" -> new FreshnessCommands(terminal, options).checkFreshness();
                default -> usage("Commande inconnue : " + args[0]);
            };
        } catch (AdminCommand.MissingOptionException e) {
            return usage(e.getMessage());
        } catch (DirectoryException | IllegalArgumentException | IOException e) {
            terminal.err().println("Erreur : " + e.getMessage());
            return 1;
        }
    }

    private int usage(String problem) {
        terminal.err().println(problem);
        terminal.err().println("""
                Usage :
                  organisation-creer --organisation <id> --cles <fichier>
                  empreinte          --cle-publique <fichier>
                  box-demande        --cles <fichier> --box-id <uuid> --nom <nom> [--iu <adresse>] --sortie <fichier>
                  enroler            --cles <clé organisation> --demande <fichier> [--validite-jours 90] [--serie 1]
                                     [--groupes imagerie-nord,urgences] --sortie <fichier>
                  revoquer           --cles <clé organisation> --entree <fichier> --motif <texte> --sortie <fichier>
                  verifier           --cle-publique <fichier> --entree <fichier>
                  publier            --annuaire <url> --entree <fichier> [--compte <utilisateur:mot de passe>]
                  proteger           --cles <fichier> [--box]
                  configuration-signer  --cles <clé organisation> --brouillon <fichier> --sortie <fichier> [--confirmer]
                  configuration-publier --annuaire <url> --configuration <fichier> [--compte <utilisateur:mot de passe>]
                  essai-connexion    --cles <clé organisation> --annuaire <url> --box-id <uuid>
                                     [--compte <utilisateur:mot de passe>]
                  code-creer         --codes <fichier> --nom <nom de la box> [--groupes a,b] [--validite-jours 30]
                  enroler-attente    --cles <clé organisation> --codes <fichier> --annuaire <url> [--validite-jours 90]
                                     [--confirmer]
                  renouveler         --cles <clé organisation> --annuaire <url> [--avant-jours 15] [--validite-jours 90]
                                     [--confirmer]
                  interface          --cles <clé organisation> --codes <fichier> --annuaire <url> [--validite-jours 90]
                                     [--port 0] [--ouvrir]
                  reconnaitre        --cles <clé organisation> --annuaire <url> --partenaire <clé publique partenaire>
                                     --annuaire-partenaire <url> --relais <url,url> [--groupes-locaux a,b|*]
                                     [--groupes-partenaire c,d|*] [--validite-jours 90] [--confirmer]
                  reconnaissances    --cles <clé organisation> --annuaire <url>
                  reconnaissance-revoquer --cles <clé organisation> --annuaire <url> --empreinte <empreinte du partenaire>
                                     --motif <texte> [--confirmer]
                  fraicheur-deleguer --cles <clé organisation> --sortie-cle <fichier> --sortie-delegation <fichier>
                                     [--validite-jours 30]
                  fraicheur-verifier --cles <clé organisation> --annuaire <url>
                Phrases de passe : IMAGUNITY_PHRASE_ORGANISATION, IMAGUNITY_PHRASE_BOX, ou saisie au terminal ;
                --sans-phrase à la création d'une clé (déconseillé).""");
        return 2;
    }

    /** Options {@code --nom valeur} et drapeaux sans valeur ({@code --sans-phrase}, {@code --box}). */
    private static final Set<String> FLAGS = Set.of("sans-phrase", "box", "confirmer", "ouvrir");

    private static Map<String, String> options(String[] args) {
        Map<String, String> options = new HashMap<>();
        for (int i = 1; i < args.length; i++) {
            if (!args[i].startsWith("--")) {
                throw new IllegalArgumentException("Option mal formée : " + args[i]);
            }
            String name = args[i].substring(2);
            if (FLAGS.contains(name)) {
                options.put(name, "oui");
                continue;
            }
            if (i + 1 >= args.length) {
                throw new IllegalArgumentException("Option mal formée : " + args[i]);
            }
            options.put(name, args[++i]);
        }
        return options;
    }
}
