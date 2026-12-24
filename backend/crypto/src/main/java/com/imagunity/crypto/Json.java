package com.imagunity.crypto;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** Lecture et écriture JSON des pièces signées et des fichiers de clés ; un champ inconnu est refusé. */
public final class Json {

    public static final JsonMapper MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private Json() {
    }

    public static String write(Object value) {
        return MAPPER.writeValueAsString(value);
    }

    public static <T> T read(String text, Class<T> type, String what) {
        try {
            T value = MAPPER.readValue(text, type);
            if (value == null) {
                throw new TrustException(what + " vide");
            }
            return value;
        } catch (JacksonException e) {
            throw new TrustException(what + " illisible : " + e.getOriginalMessage(), e);
        }
    }
}
