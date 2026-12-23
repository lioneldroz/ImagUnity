package com.imagunity.dicom.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Lecture d'un en-tête {@code Content-Type}. */
class ContentTypeTest {

    @Test
    void theMediaTypeIgnoresCaseAndParameters() {
        assertThat(new ContentType("Application/DICOM ; transfer-syntax=*").is("application/dicom")).isTrue();
        assertThat(new ContentType("application/dicom+json").is("application/dicom")).isFalse();
        assertThat(new ContentType("").is("application/dicom")).isFalse();
        assertThat(new ContentType(null).is("application/dicom")).isFalse();
    }

    @Test
    void parametersAreFoundWithoutTheirQuotes() {
        String type = "multipart/related; type=\"application/dicom\"; boundary=abc";
        assertThat(new ContentType(type).parameter("TYPE")).isEqualTo("application/dicom");
        assertThat(new ContentType(type).parameter("boundary")).isEqualTo("abc");
        assertThat(new ContentType(type).parameter("start")).isNull();
        assertThat(new ContentType(null).parameter("boundary")).isNull();
        assertThat(new ContentType("a; b=\"").parameter("b")).isEqualTo("\"");
    }

    @Test
    void quotedParameterValuesAreNotSplit() {
        // Un paramètre entre guillemets peut contenir « ; » et « = » : il ne doit pas passer pour type ou boundary.
        String type = "multipart/related; start-info=\"x;type=text/plain;boundary=faux\"; "
                + "type=\"application/dicom\"; boundary=\"vrai\"";
        assertThat(new ContentType(type).parameter("type")).isEqualTo("application/dicom");
        assertThat(new ContentType(type).parameter("boundary")).isEqualTo("vrai");
        assertThat(new ContentType(type).parameter("start-info")).isEqualTo("x;type=text/plain;boundary=faux");
        assertThat(new ContentType("multipart/related; start=\"a\\\"b\"").parameter("start"))
                .as("guillemet échappé").isEqualTo("a\"b");
    }
}
