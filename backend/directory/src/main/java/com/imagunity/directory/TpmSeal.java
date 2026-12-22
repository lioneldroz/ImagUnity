package com.imagunity.directory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Secret scellé dans le TPM de la box, par les outils {@code tpm2-tools} : seul ce TPM peut le desceller, et
 * seulement si l'état de démarrage mesuré (registres PCR choisis) est celui du scellement.
 *
 * <p>Le TPM ne sait pas conserver de clé ML-DSA ni ML-KEM : il garde le secret qui chiffre les fichiers de clés de la
 * box. Le secret scellé ({@code <base>.tpm.pub}, {@code <base>.tpm.priv}) est chiffré par la clé de stockage du TPM,
 * recréée à l'identique à chaque usage (clé primaire du propriétaire) : copié ailleurs, il ne s'ouvre pas.
 *
 * <p>Le TPM est désigné par la variable {@code TPM2TOOLS_TCTI} (par défaut {@code /dev/tpmrm0}). Les objets
 * transitoires sont vidés entre deux commandes, pour fonctionner aussi sans gestionnaire de ressources.
 *
 * <p>Clé primaire et secret scellé sont exclus de la protection contre les attaques par dictionnaire
 * ({@code noda}) : sans cela, une box sans surveillance passerait en verrouillage après quelques arrêts non propres
 * (coupures de courant), que le TPM compte comme des tentatives suspectes, et ne démarrerait plus pendant des heures.
 * Ces objets n'ont pas de mot de passe à deviner ; le secret est protégé par le TPM lui-même et, si voulu, par la
 * politique PCR, qui reste obligatoire ({@code userwithauth} absent). Un secret scellé par une version antérieure
 * (sans {@code noda}) est descellé avec l'ancien modèle, puis scellé de nouveau.
 */
public final class TpmSeal {

    /** Exécute une commande ; renvoie sa sortie standard, ou échoue avec son message d'erreur. */
    @FunctionalInterface
    public interface Runner {
        byte[] run(List<String> command, byte[] input) throws IOException;
    }

    /** Modèle de la clé primaire de stockage (attributs par défaut, plus {@code noda}). */
    static final String PRIMARY_ATTRIBUTES =
            "restricted|decrypt|fixedtpm|fixedparent|sensitivedataorigin|userwithauth|noda";
    private static final String SEALED_ATTRIBUTES = "fixedtpm|fixedparent|noda";

    private final Path publicPart;
    private final Path privatePart;
    private final String pcrs;
    private final Runner runner;

    /**
     * @param base fichier de référence (identité de la box) : le secret scellé est à côté
     * @param pcrs registres PCR auxquels lier le secret, par exemple {@code sha256:0,7} ({@code null} ou vide : aucun)
     */
    public TpmSeal(Path base, String pcrs, Runner runner) {
        this.publicPart = Path.of(base + ".tpm.pub");
        this.privatePart = Path.of(base + ".tpm.priv");
        this.pcrs = pcrs == null || pcrs.isBlank() ? null : pcrs.strip();
        this.runner = runner;
        String warning = pcrWarning(this.pcrs);
        if (warning != null) {
            System.getLogger(TpmSeal.class.getName()).log(System.Logger.Level.WARNING, warning);
        }
    }

    /**
     * Avertissement sur un lien PCR trop faible : sans PCR, un autre système démarré sur la même machine descelle le
     * secret ; le PCR 7 seul (démarrage sécurisé) est le même pour tout système signé par la même autorité UEFI.
     *
     * @return l'avertissement, ou {@code null} si le chargeur ou le noyau sont aussi mesurés
     */
    static String pcrWarning(String pcrs) {
        if (pcrs == null) {
            return "Secret TPM lié à aucun registre PCR : un autre système démarré sur cette machine (clé USB) peut le "
                    + "desceller. En production : IMAGUNITY_DIRECTORY_IDENTITY_TPM_PCRS=sha256:0,4,7,8,9 (ou 11 avec un "
                    + "noyau UKI), voir docs/reference/cles-tpm.md";
        }
        Set<String> registers = Set.of(pcrs.replaceFirst("^[a-z0-9]+:", "").split(","))
                .stream().map(String::strip).collect(Collectors.toSet());
        if (registers.stream().noneMatch(Set.of("4", "8", "9", "11")::contains)) {
            return "Secret TPM lié aux PCR " + pcrs + " sans le chargeur ni le noyau (4, 8, 9 ou 11) : un autre "
                    + "système signé pour le démarrage sécurisé peut produire les mêmes valeurs, voir docs/reference/cles-tpm.md";
        }
        return null;
    }

    public TpmSeal(Path base, String pcrs) {
        this(base, pcrs, TpmSeal::exec);
    }

    public boolean exists() throws IOException {
        finishSwitch();
        return Files.exists(publicPart) && Files.exists(privatePart);
    }

    /** Nouvelle version d'une partie du secret scellé, en attente du remplacement. */
    private static Path pending(Path part) {
        return Path.of(part + ".nouveau");
    }

    /** Marqueur posé une fois les deux nouvelles parties complètes : le remplacement peut alors être terminé. */
    private Path ready() {
        return Path.of(publicPart + ".pret");
    }

    /**
     * Les deux parties du secret scellé doivent aller ensemble. Elles sont remplacées en trois temps : nouvelles
     * parties écrites à côté, marqueur, puis renommages. Après un arrêt (coupure de courant) entre deux renommages,
     * le remplacement est terminé ici ; avant le marqueur, la nouvelle paire incomplète est abandonnée et l'ancienne
     * reste en place. Jamais une partie d'une paire avec une partie de l'autre.
     */
    private void finishSwitch() throws IOException {
        if (Files.exists(ready())) {
            for (Path part : List.of(publicPart, privatePart)) {
                if (Files.exists(pending(part))) {
                    Files.move(pending(part), part, StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE);
                }
            }
            Files.delete(ready());
        } else {
            Files.deleteIfExists(pending(publicPart));
            Files.deleteIfExists(pending(privatePart));
        }
    }

    /** Scelle ce secret ; le secret scellé précédent est remplacé d'un coup, même en cas d'arrêt. */
    public void seal(byte[] secret) throws IOException {
        finishSwitch();
        Path work = workDir();
        try {
            Path primary = work.resolve("primaire.ctx");
            flush();
            createPrimary(primary, false);
            flush();
            List<String> create = new ArrayList<>(List.of("tpm2_create", "-Q", "-C", primary.toString(), "-i", "-",
                    "-u", work.resolve("scelle.pub").toString(), "-r", work.resolve("scelle.priv").toString(),
                    // Avec une politique PCR, pas de « userwithauth » : la politique est alors obligatoire.
                    "-a", pcrs != null ? SEALED_ATTRIBUTES : SEALED_ATTRIBUTES + "|userwithauth"));
            if (pcrs != null) {
                Path values = work.resolve("pcr.bin");
                Path policy = work.resolve("politique");
                run("tpm2_pcrread", "-Q", "-o", values.toString(), pcrs);
                run("tpm2_createpolicy", "-Q", "--policy-pcr", "-l", pcrs, "-f", values.toString(), "-L",
                        policy.toString());
                flush();
                create.addAll(List.of("-L", policy.toString()));
            }
            runner.run(create, secret);
            flush();
            for (Path part : List.of(work.resolve("scelle.pub"), work.resolve("scelle.priv"))) {
                if (part.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                    Files.setPosixFilePermissions(part, PosixFilePermissions.fromString("rw-------"));
                }
            }
            Files.move(work.resolve("scelle.pub"), pending(publicPart), StandardCopyOption.REPLACE_EXISTING);
            Files.move(work.resolve("scelle.priv"), pending(privatePart), StandardCopyOption.REPLACE_EXISTING);
            Files.write(ready(), new byte[0]);
            finishSwitch();
        } finally {
            deleteRecursively(work);
        }
    }

    /**
     * Descelle le secret ; un secret scellé par une version antérieure est scellé de nouveau, au modèle actuel.
     *
     * @throws IOException si le TPM refuse (autre TPM, état de démarrage différent) ou ne répond pas
     */
    public byte[] unseal() throws IOException {
        finishSwitch();
        IOException current;
        try {
            return unseal(false);
        } catch (IOException e) {
            current = e;
        }
        byte[] secret;
        try {
            secret = unseal(true);
        } catch (IOException legacy) {
            throw current;
        }
        seal(secret);
        System.getLogger(TpmSeal.class.getName()).log(System.Logger.Level.INFO,
                "Secret scellé par une version antérieure : scellé de nouveau, exclu du verrouillage anti-force brute");
        return secret;
    }

    private byte[] unseal(boolean legacyPrimary) throws IOException {
        Path work = workDir();
        try {
            Path primary = work.resolve("primaire.ctx");
            Path sealed = work.resolve("scelle.ctx");
            flush();
            createPrimary(primary, legacyPrimary);
            flush();
            run("tpm2_load", "-Q", "-C", primary.toString(), "-u", publicPart.toString(), "-r",
                    privatePart.toString(), "-c", sealed.toString());
            flush();
            List<String> unseal = new ArrayList<>(List.of("tpm2_unseal", "-c", sealed.toString()));
            if (pcrs != null) {
                unseal.addAll(List.of("-p", "pcr:" + pcrs));
            }
            byte[] secret = runner.run(unseal, null);
            flush();
            return secret;
        } finally {
            deleteRecursively(work);
        }
    }

    /** Clé primaire de stockage, recréée à l'identique à chaque usage ; modèle antérieur : sans {@code noda}. */
    private void createPrimary(Path context, boolean legacy) throws IOException {
        List<String> command = new ArrayList<>(List.of("tpm2_createprimary", "-Q", "-C", "o", "-g", "sha256", "-G",
                "ecc", "-c", context.toString()));
        if (!legacy) {
            command.addAll(List.of("-a", PRIMARY_ATTRIBUTES));
        }
        runner.run(command, null);
    }

    private void run(String... command) throws IOException {
        runner.run(List.of(command), null);
    }

    /** Vide les objets et sessions transitoires ; sans effet notable avec un gestionnaire de ressources. */
    private void flush() {
        for (String kind : List.of("-t", "-s")) {
            try {
                runner.run(List.of("tpm2_flushcontext", kind), null);
            } catch (IOException e) {
                // rien à vider, ou TPM injoignable : la commande suivante le dira
            }
        }
    }

    private Path workDir() throws IOException {
        Path parent = publicPart.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        return Files.createTempDirectory(parent, ".tpm-");
    }

    private static void deleteRecursively(Path dir) throws IOException {
        try (Stream<Path> paths = Files.walk(dir)) {
            for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    private static CompletableFuture<byte[]> readAsync(InputStream stream) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return stream.readAllBytes();
            } catch (IOException e) {
                return new byte[0];
            }
        });
    }

    /** Lance une commande tpm2-tools (60 s au plus). */
    public static byte[] exec(List<String> command, byte[] input) throws IOException {
        Process process;
        try {
            process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.PIPE).start();
        } catch (IOException e) {
            throw new IOException("Outils TPM absents (" + command.getFirst() + ") : installer tpm2-tools", e);
        }
        try (OutputStream in = process.getOutputStream()) {
            if (input != null) {
                in.write(input);
            }
        }
        byte[] output;
        byte[] errors;
        try (InputStream out = process.getInputStream(); InputStream err = process.getErrorStream()) {
            // Les deux flux sont lus en parallèle (un flux plein bloquerait l'autre) et en tâche de fond : l'attente
            // bornée ci-dessous s'applique ainsi même si la commande ne rend jamais la main (TPM bloqué).
            CompletableFuture<byte[]> stdout = readAsync(out);
            CompletableFuture<byte[]> stderr = readAsync(err);
            try {
                if (!process.waitFor(60, TimeUnit.SECONDS)) {
                    process.destroyForcibly(); // ferme ses flux : les lectures en cours se terminent
                    throw new IOException(command.getFirst() + " : pas de réponse du TPM");
                }
            } catch (InterruptedException e) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
                throw new IOException(command.getFirst() + " interrompu", e);
            }
            output = stdout.join();
            errors = stderr.join();
        }
        if (process.exitValue() != 0) {
            String message = new String(errors, StandardCharsets.UTF_8).strip();
            String[] lines = message.split("\n");
            // La ligne qui porte le code du TPM dit la cause ; la dernière n'est souvent que « Unable to run ».
            String cause = Arrays.stream(lines).filter(l -> l.contains("tpm:")).findFirst()
                    .orElse(lines[lines.length - 1]).strip();
            if (message.contains("lockout")) {
                cause += " (TPM en verrouillage anti-force brute : voir docs/reference/cles-tpm.md)";
            }
            throw new IOException(command.getFirst() + " a échoué : " + cause);
        }
        return output;
    }
}
