package com.imagunity.directoryserver;

import com.imagunity.directory.EnrollmentSubmission;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Demandes d'enrôlement.
 *
 * <pre>
 * POST /directory/v1/enrollment-requests   dépôt par une box (sans compte) : 202 enregistrée, 409 box déjà active,
 *                                          422 demande invalide, 429 trop de demandes en attente
 * GET  /directory/v1/enrollment-requests   demandes en attente (compte du responsable)
 * DELETE /directory/v1/enrollment-requests/{boxId}  refus d'une demande (compte du responsable) : 204, 404
 * </pre>
 */
@RestController
class EnrollmentController {

    private final EnrollmentService enrollments;

    EnrollmentController(EnrollmentService enrollments) {
        this.enrollments = enrollments;
    }

    @PostMapping(path = "/directory/v1/enrollment-requests", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Void> submit(HttpServletRequest request) throws IOException {
        // Lu avec une limite, avant tout traitement : ce dépôt est ouvert à toutes les box, sans compte.
        byte[] body = request.getInputStream().readNBytes(EnrollmentSubmission.MAX_SIZE + 1);
        if (body.length > EnrollmentSubmission.MAX_SIZE) {
            throw new PublicationService.InvalidEntryException("Demande d'enrôlement trop longue");
        }
        enrollments.submit(new String(body, StandardCharsets.UTF_8));
        return ResponseEntity.accepted().build();
    }

    @GetMapping("/directory/v1/enrollment-requests")
    List<EnrollmentService.Pending> pending() {
        return enrollments.pending();
    }

    @DeleteMapping("/directory/v1/enrollment-requests/{boxId}")
    ResponseEntity<Void> refuse(@PathVariable UUID boxId) {
        enrollments.refuse(boxId);
        return ResponseEntity.noContent().build();
    }

    @ExceptionHandler(NoSuchElementException.class)
    ProblemDetail notFound(NoSuchElementException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
    }

    @ExceptionHandler(PublicationService.InvalidEntryException.class)
    ProblemDetail invalid(PublicationService.InvalidEntryException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_CONTENT, e.getMessage());
    }

    @ExceptionHandler(PublicationService.ConflictException.class)
    ProblemDetail conflict(PublicationService.ConflictException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
    }

    @ExceptionHandler(EnrollmentService.TooManyException.class)
    ProblemDetail tooMany(EnrollmentService.TooManyException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.TOO_MANY_REQUESTS, e.getMessage());
    }
}
