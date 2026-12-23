package com.imagunity.dicom.input;

/**
 * Instance sans destination dans la configuration centralisée : aucune route ne correspond, ou une box désignée n'est
 * pas encore appairée. L'instance est refusée avec ce message ; le PACS la garde en échec et pourra la renvoyer.
 *
 * <p>Exception dédiée : une autre erreur (bogue, bibliothèque) n'est pas confondue avec un refus ordinaire, et reste
 * signalée comme une erreur.
 */
public final class RouteRefusedException extends RuntimeException {

    public RouteRefusedException(String message) {
        super(message);
    }
}
