package com.imagunity.relay.access;

import com.imagunity.relay.common.RelayException;
import jakarta.servlet.http.HttpServletRequest;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.http.HttpStatus;

/**
 * Limites de débit des requêtes ({@link RateLimitProperties}) : dépôts par box, plus bas pour les box des partenaires ;
 * une adresse (en IPv6, un réseau /64) qui envoie trop de requêtes mal signées est refusée avant toute vérification de
 * signature (coûteuse).
 */
public final class RequestLimits {

    private final RateLimiter limiter;
    private final RateLimitProperties limits;

    public RequestLimits(RateLimiter limiter, RateLimitProperties limits) {
        this.limiter = limiter;
        this.limits = limits;
    }

    /** @throws RelayException 429 si cette adresse a envoyé trop de requêtes mal signées */
    void checkFailures(HttpServletRequest request) {
        long wait = limiter.peek(failures(request), limits.failedPerMinute());
        if (wait > 0) {
            throw new RelayException(HttpStatus.TOO_MANY_REQUESTS, "Trop de requêtes mal signées depuis cette adresse",
                    wait);
        }
    }

    /** Compte une requête mal signée de cette adresse. */
    void failed(HttpServletRequest request) {
        limiter.acquire(failures(request), limits.failedPerMinute());
    }

    private static String failures(HttpServletRequest request) {
        return "echecs:" + network(request.getRemoteAddr());
    }

    /**
     * Origine d'une requête : l'adresse en IPv4 ; en IPv6 son réseau /64, dont un seul abonné peut employer toutes les
     * adresses.
     */
    private static String network(String address) {
        try {
            return switch (InetAddress.ofLiteral(address)) {
                case Inet6Address v6 -> HexFormat.of().formatHex(v6.getAddress(), 0, 8) + "/64";
                case InetAddress v4 -> v4.getHostAddress();
            };
        } catch (IllegalArgumentException e) {
            return address;
        }
    }

    /**
     * Compte un dépôt de cette box.
     *
     * @param local vrai pour une box de l'organisation, faux pour celle d'un partenaire
     * @throws RelayException 429 si elle en fait trop
     */
    void deposit(UUID boxId, boolean local) {
        long wait = limiter.acquire("box:" + boxId, local ? limits.depositsPerMinute()
                : limits.partnerDepositsPerMinute());
        if (wait > 0) {
            throw new RelayException(HttpStatus.TOO_MANY_REQUESTS, "Trop de requêtes de cette box : nouvel essai dans "
                    + wait + " s", wait);
        }
    }
}
