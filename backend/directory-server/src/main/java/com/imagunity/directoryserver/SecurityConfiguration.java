package com.imagunity.directoryserver;

import com.imagunity.directory.KeyFiles;
import com.imagunity.directoryserver.access.AdminHeaderFilter;
import com.imagunity.directoryserver.access.RestrictedReadFilter;
import com.imagunity.directoryserver.entries.PublishedBoxes;
import com.imagunity.directoryserver.federation.PartnerRelay;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Base64;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.www.BasicAuthenticationFilter;

/**
 * Droits et comptes.
 *
 * <p>Lecture libre par défaut : les entrées sont signées et ne contiennent que des clés publiques, des noms et des
 * adresses de transport. Lecture réservée sur option ({@link RestrictedReadFilter}). Dépôt réservé au compte du
 * responsable (HTTP Basic, sans session ; client en ligne de commande, d'où l'absence de jeton CSRF).
 */
@Configuration(proxyBeanMethods = false)
class SecurityConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(SecurityConfiguration.class);

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, DirectoryServerProperties properties,
            PublishedBoxes boxes, PartnerRelay partners, Clock clock) throws Exception {
        if (properties.restrictedRead()) {
            LOG.info("Lecture réservée : listes de l'annuaire lisibles des seuls box actives, partenaires et comptes");
        }
        return http
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.POST, "/directory/v1/entries").hasRole("PUBLISHER")
                        .requestMatchers(HttpMethod.POST, "/directory/v1/configurations").hasRole("PUBLISHER")
                        .requestMatchers(HttpMethod.POST, "/directory/v1/recognitions").hasRole("PUBLISHER")
                        .requestMatchers(HttpMethod.POST, "/directory/v1/test-requests").hasRole("PUBLISHER")
                        // Comptes rendus : signés par la box, vérifiés par le service ; sans compte.
                        .requestMatchers(HttpMethod.POST, "/directory/v1/configurations/reports").permitAll()
                        // Demandes d'enrôlement : déposées par les box (sans compte), lues par le responsable.
                        .requestMatchers(HttpMethod.POST, "/directory/v1/enrollment-requests").permitAll()
                        .requestMatchers(HttpMethod.GET, "/directory/v1/enrollment-requests").hasRole("PUBLISHER")
                        .requestMatchers(HttpMethod.GET, "/directory/v1/configurations/reports/*").hasRole("PUBLISHER")
                        .requestMatchers(HttpMethod.DELETE, "/directory/v1/enrollment-requests/*").hasRole("PUBLISHER")
                        .requestMatchers("/admin", "/admin/", "/admin/**").hasRole("PUBLISHER")
                        .requestMatchers(HttpMethod.GET, "/directory/v1/**", "/actuator/health",
                                "/actuator/health/**").permitAll()
                        .requestMatchers("/error").permitAll()
                        .anyRequest().denyAll())
                .httpBasic(basic -> basic.realmName("ImagUnity annuaire"))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(csrf -> csrf.disable())
                .addFilterAfter(new AdminHeaderFilter(), BasicAuthenticationFilter.class)
                .addFilterAfter(new RestrictedReadFilter(properties.restrictedRead(), boxes, partners, clock),
                        AdminHeaderFilter.class)
                .headers(headers -> headers.contentSecurityPolicy(csp -> csp.policyDirectives(
                        "default-src 'self'; frame-ancestors 'none'; form-action 'self'")))
                .build();
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return PasswordEncoderFactories.createDelegatingPasswordEncoder();
    }

    @Bean
    UserDetailsService publisher(DirectoryServerProperties properties, PasswordEncoder encoder) {
        String password = properties.publisherPassword();
        if (password == null || password.isBlank()) {
            byte[] bytes = new byte[18];
            new SecureRandom().nextBytes(bytes);
            password = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            Path file = properties.generatedPasswordFile();
            try {
                Files.createDirectories(file.toAbsolutePath().getParent());
                KeyFiles.replace(file, password + System.lineSeparator());
            } catch (IOException e) {
                throw new UncheckedIOException("Mot de passe de dépôt généré : écriture de " + file + " impossible", e);
            }
            LOG.warn("Aucun mot de passe de dépôt configuré (IMAGUNITY_DIRECTORY_PUBLISHER_PASSWORD) : mot de passe "
                    + "généré pour ce démarrage, compte « {} », écrit dans {} (lisible du seul compte du service)",
                    properties.publisherUser(), file.toAbsolutePath());
        }
        String stored = password.startsWith("{") ? password : encoder.encode(password);
        InMemoryUserDetailsManager users = new InMemoryUserDetailsManager(User.withUsername(properties.publisherUser())
                .password(stored).roles("PUBLISHER").build());
        String reader = properties.readerPassword();
        if (reader != null && !reader.isBlank()) {
            users.createUser(User.withUsername(properties.readerUser()).password(reader.startsWith("{") ? reader
                    : encoder.encode(reader)).roles("READER").build());
        }
        return users;
    }
}
