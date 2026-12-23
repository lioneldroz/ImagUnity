package com.imagunity.scenarios;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

/** Le PACS de l'établissement, qui dépose ses examens en DICOMweb STOW-RS dans sa box. */
final class StowClient {

    static final String USER = "pacs";
    static final String PASSWORD = "dicomweb-scenario";
    /** Compte admis au dépôt. */
    static final String ACCOUNT = USER + ":" + PASSWORD;
    static final String MULTIPART = "multipart/related; type=\"application/dicom\"; boundary=limite-scenario";

    private final URI url;

    StowClient(URI url) {
        this.url = url;
    }

    /** Le PACS dépose l'étude en DICOMweb STOW-RS ({@code POST /dicomweb/<aet>/studies}). */
    HttpResponse<String> stow(String aet, Studies.Study study) {
        return stow(aet, study, ACCOUNT);
    }

    HttpResponse<String> stow(String aet, Studies.Study study, String account) {
        return stowRaw("/dicomweb/" + aet + "/studies", MULTIPART, multipart(study), account);
    }

    /** Corps STOW-RS : une partie {@code application/dicom} par instance. */
    static byte[] multipart(Studies.Study study) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (var instance : study.instances()) {
            body.writeBytes("--limite-scenario\r\nContent-Type: application/dicom\r\n\r\n"
                    .getBytes(StandardCharsets.US_ASCII));
            body.writeBytes(Studies.part10(instance));
            body.writeBytes("\r\n".getBytes(StandardCharsets.US_ASCII));
        }
        body.writeBytes("--limite-scenario--\r\n".getBytes(StandardCharsets.US_ASCII));
        return body.toByteArray();
    }

    /** Requête STOW-RS quelconque (chemin, type de contenu et corps choisis par le scénario). */
    HttpResponse<String> stowRaw(String path, String contentType, byte[] body, String account) {
        HttpRequest.Builder request = HttpRequest.newBuilder(url.resolve(path))
                .header("Content-Type", contentType)
                .header("Accept", "application/dicom+json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (account != null) {
            request.header("Authorization", Http.basic(account));
        }
        return Http.send(request);
    }
}
