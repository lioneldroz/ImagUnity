package com.imagunity.directoryserver.common;

import com.imagunity.directory.SignedDocument;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/** Lecture des documents déposés, et réponse à un dépôt accepté. */
public final class Deposits {

    private Deposits() {
    }

    /**
     * Corps de la requête, lu avec une limite avant tout traitement : pour les dépôts ouverts aux box, sans compte.
     *
     * @param tooLong motif du refus au-delà de la limite
     * @throws InvalidDocumentException s'il est plus long que {@code max} octets
     */
    public static String read(HttpServletRequest request, int max, String tooLong) throws IOException {
        byte[] body = request.getInputStream().readNBytes(max + 1);
        if (body.length > max) {
            throw new InvalidDocumentException(tooLong);
        }
        return new String(body, StandardCharsets.UTF_8);
    }

    /** @throws InvalidDocumentException si ce texte n'est pas un document signé */
    public static SignedDocument document(String body) {
        try {
            return SignedDocument.fromJson(body);
        } catch (RuntimeException e) {
            throw new InvalidDocumentException("Document signé illisible : " + e.getMessage());
        }
    }

    /** 201 pour un nouveau document, 200 s'il était déjà là. */
    public static ResponseEntity<Void> answer(boolean created) {
        return ResponseEntity.status(created ? HttpStatus.CREATED : HttpStatus.OK).build();
    }

    public static ResponseEntity<Void> answer(Outcome outcome) {
        return answer(outcome == Outcome.PUBLISHED);
    }
}
