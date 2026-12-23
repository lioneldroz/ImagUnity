package com.imagunity.dicom.input;

import java.net.InetAddress;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Liste d'adresses ou de réseaux (notation CIDR, IPv4 ou IPv6) admis à se connecter à l'entrée DICOM. Lue une fois,
 * à la configuration ; adresses littérales seulement, sans jamais interroger le DNS.
 */
final class SourceFilter {

    /**
     * Adresse IPv4 en quatre nombres. Les formes abrégées qu'accepte Java ({@code 10.1} pour {@code 10.0.0.1}) sont
     * refusées : {@code 192.168.1/24}, dernier octet oublié, admettrait sinon {@code 192.168.0.0/24} sans le dire.
     */
    private static final Pattern IPV4 = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");

    /** Aucune restriction : toutes les adresses sont admises (l'AET appelant reste contrôlé). */
    static final SourceFilter ANY = new SourceFilter(List.of());

    private final List<Network> networks;

    private SourceFilter(List<Network> networks) {
        this.networks = networks;
    }

    /**
     * @param sources adresses ou réseaux ; vide : toutes les adresses sont admises
     * @throws IllegalArgumentException si l'une n'est pas une adresse IP ou un réseau CIDR
     */
    static SourceFilter of(Collection<String> sources) {
        return new SourceFilter(sources.stream().map(SourceFilter::parse).toList());
    }

    /** Vrai si la liste est vide ou si l'adresse appartient à l'un des réseaux. */
    boolean allows(InetAddress from) {
        return networks.isEmpty() || networks.stream().anyMatch(n -> n.contains(from));
    }

    /** Réseau lu : adresse et longueur du préfixe. */
    record Network(byte[] address, int prefix) {

        boolean contains(InetAddress candidate) {
            byte[] bytes = candidate.getAddress();
            if (bytes.length != address.length) {
                return false;
            }
            int full = prefix / 8;
            if (!Arrays.equals(bytes, 0, full, address, 0, full)) {
                return false;
            }
            int rest = prefix % 8;
            if (rest == 0) {
                return true;
            }
            int mask = 0xFF << (8 - rest) & 0xFF;
            return (bytes[full] & mask) == (address[full] & mask);
        }
    }

    /**
     * Lit « 192.168.10.0/24 », « 10.0.0.5 », « fd00::/8 » ou « ::ffff:10.0.0.5 » (adresse IPv4 écrite en IPv6).
     *
     * @throws IllegalArgumentException si ce n'est pas une adresse IP littérale, ou si le préfixe est invalide
     */
    static Network parse(String text) {
        String value = text.strip();
        int slash = value.indexOf('/');
        byte[] address = literal(slash < 0 ? value : value.substring(0, slash), text);
        int prefix;
        try {
            prefix = slash < 0 ? address.length * 8 : Integer.parseInt(value.substring(slash + 1));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Source DICOM invalide : " + text, e);
        }
        if (prefix < 0 || prefix > address.length * 8) {
            throw new IllegalArgumentException("Source DICOM invalide (préfixe) : " + text);
        }
        return new Network(address, prefix);
    }

    /** Octets d'une adresse IP littérale : IPv4 en quatre nombres, ou IPv6 ; jamais de recherche DNS. */
    private static byte[] literal(String host, String text) {
        if (!host.contains(":") && !IPV4.matcher(host).matches()) {
            throw new IllegalArgumentException("Source DICOM invalide (adresse IPv4 en quatre nombres, adresse IPv6 "
                    + "ou réseau CIDR attendu) : " + text);
        }
        try {
            return InetAddress.ofLiteral(host).getAddress();
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Source DICOM invalide : " + text, e);
        }
    }
}
