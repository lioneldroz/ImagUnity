package com.imagunity.domain.exam;

import java.io.IOException;

/** Un PACS de restitution est injoignable ou ne répond plus : l'étude peut être restituée plus tard, telle quelle. */
public class PacsUnavailableException extends IOException {

    private static final long serialVersionUID = 1L;

    private final String pacs;

    /** @param pacs le PACS en cause, à redonner à {@link StudyRestorer#reachable} */
    public PacsUnavailableException(String pacs, String message, Throwable cause) {
        super(message, cause);
        this.pacs = pacs;
    }

    public String pacs() {
        return pacs;
    }
}
