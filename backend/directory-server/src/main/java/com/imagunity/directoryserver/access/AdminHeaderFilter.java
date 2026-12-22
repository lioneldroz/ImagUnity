package com.imagunity.directoryserver.access;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

/** Requêtes de l'interface qui modifient ou calculent : en-tête {@link #HEADER} exigé. */
public final class AdminHeaderFilter extends OncePerRequestFilter {

    /** En-tête exigé sur les requêtes de l'interface : un autre site ne peut pas le poser (anti-CSRF). */
    static final String HEADER = "X-ImagUnity-Admin";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        // Chemin décodé, comme pour le routage : « /admin/%61pi/… » ne doit pas échapper à la vérification.
        String path = new UrlPathHelper().getPathWithinApplication(request);
        if (path.startsWith("/admin/api/") && !"GET".equals(request.getMethod())
                && !"1".equals(request.getHeader(HEADER))) {
            response.sendError(403, "En-tête " + HEADER + " manquant");
            return;
        }
        chain.doFilter(request, response);
    }
}
