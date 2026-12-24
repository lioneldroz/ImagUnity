package com.imagunity.directory;

import com.imagunity.crypto.TrustException;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;

/**
 * Affiche l'empreinte de la clé publique d'un responsable, à comparer avec celle qu'il a dictée. Se lance depuis le jar
 * de la box, à l'installation : elle n'a pas besoin de l'outil du responsable pour cela.
 *
 * <pre>
 * java -cp imagunity-box.jar -Dloader.main=com.imagunity.directory.OrganizationFingerprint \
 *     org.springframework.boot.loader.launch.PropertiesLauncher organisation.pub.json
 * </pre>
 */
public final class OrganizationFingerprint {

    private OrganizationFingerprint() {
    }

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    /** Code de sortie (0 : succès, 1 : clé illisible, 2 : usage). */
    static int run(String[] args, PrintStream out, PrintStream err) {
        if (args.length != 1) {
            err.println("Usage : OrganizationFingerprint <clé publique du responsable (.pub.json)>");
            return 2;
        }
        try {
            out.println(describe(Path.of(args[0])));
            return 0;
        } catch (TrustException | IllegalArgumentException | IOException e) {
            err.println("Erreur : " + e);
            return 1;
        }
    }

    /** Organisation et empreinte courte de cette clé publique, en une ligne. */
    public static String describe(Path publicKey) throws IOException {
        OrganizationPublicKey key = OrganizationPublicKey.read(publicKey);
        return "Organisation « " + key.organization() + " » : " + key.key().shortCode();
    }
}
