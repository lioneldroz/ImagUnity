package com.imagunity.config;

import org.springframework.context.SmartLifecycle;

/** Ordre de démarrage de la box ({@link Lifecycle}) ; elle s'arrête dans l'ordre inverse. */
public final class Phases {

    /** Orchestration : avant l'entrée DICOM, qui peut lui signaler des études reprises. */
    public static final int ORCHESTRATION = SmartLifecycle.DEFAULT_PHASE - 100;

    /** Vue locale de l'annuaire : chargée avant l'orchestration et le rattrapage des messages. */
    public static final int DIRECTORY_CACHE = ORCHESTRATION - 1;

    /** Lecture de l'annuaire et poignée de main, qui s'abonne au transport après l'appairage. */
    public static final int DIRECTORY = ORCHESTRATION + 1;

    /** Transport : une fois tous ses écouteurs abonnés, sans quoi un message serait acquitté sans avoir été vu. */
    public static final int TRANSPORT = DIRECTORY + 1;

    /** Entrée DICOM : la dernière ouverte, la première fermée. */
    public static final int DICOM_INPUT = SmartLifecycle.DEFAULT_PHASE;

    private Phases() {
    }
}
