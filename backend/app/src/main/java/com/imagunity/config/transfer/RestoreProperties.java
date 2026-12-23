package com.imagunity.config.transfer;

import java.nio.file.Path;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;

/**
 * Réception des paquets des partenaires ({@code imagunity.restore.*}). Les PACS de restitution et l'AET de la box
 * viennent de la configuration centrale (routes entrantes) ; sans elle, rien n'est restitué.
 *
 * @param inboxDir           dossier de réception des paquets
 * @param maxInboundFileSize taille maximale d'un paquet accepté d'un partenaire
 * @param maxUnpackedSize    volume décompressé maximal d'un paquet (protection contre les bombes de décompression)
 */
@ConfigurationProperties("imagunity.restore")
public record RestoreProperties(
        @DefaultValue("./data/inbox") Path inboxDir,
        @DefaultValue("2GB") DataSize maxInboundFileSize,
        @DefaultValue("4GB") DataSize maxUnpackedSize) {
}
