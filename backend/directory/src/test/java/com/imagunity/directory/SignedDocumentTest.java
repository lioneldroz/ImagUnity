package com.imagunity.directory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** Enveloppe signée : seuls le texte exact et la bonne clé la font accepter. */
class SignedDocumentTest {

    private static final HybridKeyPair KEYS = HybridKeyPair.generate();
    private static final SignedDocument DOCUMENT = SignedDocument.sign("{\"nom\":\"accentué\"}", KEYS);

    @Test
    void onlyTheExactTextAndTheRightKeyAreAccepted() {
        assertThat(DOCUMENT.isSignedBy(KEYS.publicKey())).isTrue();
        assertThat(DOCUMENT.isSignedBy(HybridKeyPair.generate().publicKey())).as("autre clé").isFalse();
        assertThat(new SignedDocument("{\"nom\": \"accentué\"}", DOCUMENT.signatures()).isSignedBy(KEYS.publicKey()))
                .as("une espace de plus").isFalse();
    }

    @Test
    void theExchangedFormKeepsTheSignedText() {
        SignedDocument back = SignedDocument.fromJson(DOCUMENT.toJson());

        assertThat(back).isEqualTo(DOCUMENT);
        assertThat(back.isSignedBy(KEYS.publicKey())).isTrue();
    }

    @Test
    void incompleteOrUnreadableDocumentsAreRefused() {
        assertThatThrownBy(() -> SignedDocument.fromJson("null"))
                .isInstanceOf(TrustException.class).hasMessage("Document signé vide");
        assertThatThrownBy(() -> SignedDocument.fromJson("pas du JSON"))
                .isInstanceOf(TrustException.class).hasMessageContaining("illisible");
        assertThatThrownBy(() -> SignedDocument.fromJson("{\"payload\":\"{}\"}"))
                .isInstanceOf(TrustException.class).hasMessageContaining("signatures");
        assertThatThrownBy(() -> SignedDocument.fromJson(DOCUMENT.toJson().replaceFirst("\\{", "{\"ajout\":1,")))
                .as("champ inconnu").isInstanceOf(TrustException.class);
    }
}
