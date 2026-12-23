package com.imagunity.dicom.restore;

import com.imagunity.dicom.LogText;
import java.util.Objects;

/**
 * PACS de l'établissement vers lequel la box restitue des études reçues (destination d'une route entrante de la
 * configuration centralisée). Les espaces autour de l'hôte et des AET sont retirés :
 * deux écritures d'un même PACS désignent la même destination.
 *
 * @param host       adresse du PACS
 * @param port       port DICOM du PACS
 * @param calledAet  AET du PACS
 * @param callingAet AET sous lequel la box se présente (à autoriser dans le PACS)
 */
public record RestoreConfig(String host, int port, String calledAet, String callingAet) {

    public RestoreConfig {
        Objects.requireNonNull(host, "host");
        host = host.strip();
        if (host.isEmpty()) {
            throw new IllegalArgumentException("Adresse du PACS vide");
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Port DICOM du PACS invalide : " + port);
        }
        calledAet = requireAet(calledAet, "AET du PACS");
        callingAet = requireAet(callingAet, "AET de la box");
    }

    /**
     * AET selon la norme DICOM : 1 à 16 caractères ASCII imprimables, sans barre oblique inverse ; les espaces autour
     * ne comptent pas. Moins strict que les AET appelés de l'entrée de la box (configuration centrale), qui servent
     * aussi de noms de dossier : l'AET d'un PACS est choisi par l'établissement ({@code PACS.CHU} par exemple).
     *
     * @return l'AET sans les espaces qui l'entourent
     */
    private static String requireAet(String aet, String what) {
        String stripped = aet == null ? "" : aet.strip();
        if (stripped.isEmpty() || stripped.length() > 16
                || !stripped.chars().allMatch(c -> c >= 0x20 && c < 0x7F && c != '\\')) {
            throw new IllegalArgumentException(what + " invalide : « " + LogText.printable(aet)
                    + " » (1 à 16 caractères, sans « \\ » ni caractère de contrôle)");
        }
        return stripped;
    }
}
