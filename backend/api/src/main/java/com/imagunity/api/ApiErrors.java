package com.imagunity.api;

import com.imagunity.api.directory.DirectoryController;
import com.imagunity.api.directory.PairingController;
import com.imagunity.api.transfer.TransferController;
import com.imagunity.orchestration.RetryRefusedException;
import com.imagunity.transport.TransportException;
import java.util.NoSuchElementException;
import java.util.concurrent.TimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Erreurs de l'API de la console : le code HTTP, et la raison que la console affiche ({@link ProblemDetail}). */
@RestControllerAdvice(assignableTypes = {TransferController.class, DirectoryController.class, PairingController.class})
class ApiErrors {

    @ExceptionHandler(NoSuchElementException.class)
    ProblemDetail notFound(NoSuchElementException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ProblemDetail invalidRequest(IllegalArgumentException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
    }

    @ExceptionHandler(RetryRefusedException.class)
    ProblemDetail retryRefused(RetryRefusedException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, e.getMessage());
    }

    @ExceptionHandler(TransportException.class)
    ProblemDetail transportUnavailable(TransportException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_GATEWAY, e.getMessage());
    }

    @ExceptionHandler(TimeoutException.class)
    ProblemDetail busy(TimeoutException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE,
                "L'orchestrateur n'a pas répondu à temps ; la relance aura lieu dès qu'il sera libre");
    }
}
