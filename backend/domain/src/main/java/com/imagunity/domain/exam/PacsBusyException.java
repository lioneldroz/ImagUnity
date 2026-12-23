package com.imagunity.domain.exam;

import java.io.IOException;
import java.util.concurrent.CompletionStage;

/**
 * Un PACS de restitution reçoit déjà une autre étude : rien n'a été envoyé, l'étude est à présenter de nouveau dès que
 * le PACS se libère. Ce n'est pas une panne.
 */
public class PacsBusyException extends IOException {

    private static final long serialVersionUID = 1L;

    private final String pacs;
    private final transient CompletionStage<Void> free;

    /**
     * @param pacs le PACS occupé
     * @param free se termine quand il se libère
     */
    public PacsBusyException(String pacs, CompletionStage<Void> free) {
        super("PACS " + pacs + " occupé par une autre étude");
        this.pacs = pacs;
        this.free = free;
    }

    public String pacs() {
        return pacs;
    }

    public CompletionStage<Void> free() {
        return free;
    }
}
