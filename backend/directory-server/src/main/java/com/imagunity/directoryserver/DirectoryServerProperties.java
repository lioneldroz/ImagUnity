package com.imagunity.directoryserver;

import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Réglages du service d'annuaire ({@code imagunity.directory.*}).
 *
 * @param organizationKey   clé publique de l'organisation ({@code .pub.json})
 * @param publisherUser     compte de dépôt du responsable
 * @param publisherPassword son mot de passe (en clair ou haché {@code {bcrypt}...}) ; vide : généré à chaque démarrage
 * @param generatedPasswordFile fichier où écrire le mot de passe généré, lisible du seul compte du service (jamais
 *                          dans les journaux)
 * @param restrictedRead    lecture réservée : listes de l'annuaire lisibles des seuls box actives, partenaires reconnus
 *                          et comptes (à activer une fois toutes les box à jour)
 * @param readerUser        compte de lecture (relais)
 * @param readerPassword    son mot de passe (en clair ou haché) ; vide : pas de compte de lecture
 * @param organizationCode  empreinte courte de la clé de l'organisation, vérifiée hors bande : le service refuse de
 *                          démarrer si la clé installée en a une autre
 * @param freshnessKey      clé de fraîcheur déléguée par le responsable (fichier produit par {@code fraicheur-deleguer}) ;
 *                          vide : pas de preuve de fraîcheur
 * @param freshnessDelegation délégation de cette clé
 * @param freshnessInterval âge maximal d'une preuve avant d'être signée de nouveau
 * @param partnerSyncInterval intervalle de lecture des annuaires des partenaires
 */
@ConfigurationProperties("imagunity.directory")
public record DirectoryServerProperties(Path organizationKey, @DefaultValue("responsable") String publisherUser,
                                        String publisherPassword,
                                        @DefaultValue("./mot-de-passe-depot.txt") Path generatedPasswordFile,
                                        @DefaultValue("false") boolean restrictedRead,
                                        @DefaultValue("lecteur") String readerUser, String readerPassword,
                                        String organizationCode, @DefaultValue("") String freshnessKey,
                                        @DefaultValue("") String freshnessDelegation,
                                        @DefaultValue("10m") Duration freshnessInterval,
                                        @DefaultValue("5m") Duration partnerSyncInterval) {
}
