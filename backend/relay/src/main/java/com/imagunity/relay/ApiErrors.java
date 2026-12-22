package com.imagunity.relay;

import com.imagunity.protocol.ProtocolException;
import com.imagunity.relay.common.RelayException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Refus de toute l'API, traduits en réponses HTTP avec leur motif. */
@RestControllerAdvice
class ApiErrors {

    @ExceptionHandler(RelayException.class)
    ResponseEntity<ProblemDetail> refused(RelayException e) {
        ResponseEntity.BodyBuilder response = ResponseEntity.status(e.status());
        if (e.retryAfter() > 0) {
            response.header(HttpHeaders.RETRY_AFTER, Long.toString(e.retryAfter()));
        }
        return response.body(ProblemDetail.forStatusAndDetail(e.status(), e.getMessage()));
    }

    @ExceptionHandler(ProtocolException.class)
    ResponseEntity<ProblemDetail> malformed(ProtocolException e) {
        return ResponseEntity.badRequest().body(ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST,
                e.getMessage()));
    }
}
