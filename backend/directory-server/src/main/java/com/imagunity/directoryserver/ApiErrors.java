package com.imagunity.directoryserver;

import com.imagunity.directoryserver.common.ConflictException;
import com.imagunity.directoryserver.common.InvalidDocumentException;
import com.imagunity.directoryserver.enrollment.EnrollmentService;
import com.imagunity.directoryserver.events.DirectoryEvents;
import java.util.NoSuchElementException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Refus de toute l'API, traduits en réponses HTTP avec leur motif. */
@RestControllerAdvice
class ApiErrors {

    @ExceptionHandler(NoSuchElementException.class)
    ProblemDetail notFound(NoSuchElementException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
    }

    @ExceptionHandler(InvalidDocumentException.class)
    ProblemDetail invalid(InvalidDocumentException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_CONTENT, e.getMessage());
    }

    @ExceptionHandler(ConflictException.class)
    ProblemDetail conflict(ConflictException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
    }

    @ExceptionHandler(EnrollmentService.TooManyException.class)
    ProblemDetail tooMany(EnrollmentService.TooManyException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.TOO_MANY_REQUESTS, e.getMessage());
    }

    @ExceptionHandler(DirectoryEvents.TooManyListeners.class)
    ProblemDetail busy(DirectoryEvents.TooManyListeners e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, e.getMessage());
    }
}
