package com.imagunity.directoryserver.enrollment;

import com.imagunity.directory.EnrollmentSubmission;
import com.imagunity.directoryserver.common.Deposits;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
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
        enrollments.submit(Deposits.read(request, EnrollmentSubmission.MAX_SIZE, "Demande d'enrôlement trop longue"));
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
}
