package com.imagunity.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.imagunity.api.transfer.ConsoleEvents;
import com.imagunity.api.transfer.ConsoleProperties;
import com.imagunity.api.transfer.TransferController;
import com.imagunity.domain.transfer.Transfer;
import com.imagunity.orchestration.RetryRefusedException;
import com.imagunity.orchestration.SendOrchestrator;
import com.imagunity.transport.TransportException;
import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** Réponses HTTP des erreurs, telles que la console les lit. */
class ApiErrorsTest {

    private final SendOrchestrator sender = mock();
    private final MockMvc api = MockMvcBuilders.standaloneSetup(new TransferController(
                    new MemoryRepositories.Transfers(), new MemoryRepositories.Inbound(),
                    new MemoryRepositories.Peers(),
                    sender, mock(), new ConsoleEvents(), new ConsoleProperties(null), Clock.systemUTC()))
            .setControllerAdvice(new ApiErrors()).build();

    private void retryFailsWith(Exception cause, int status, String detail) throws Exception {
        when(sender.retry(any(), any())).thenReturn(CompletableFuture.failedFuture(cause));
        api.perform(post("/api/v1/transfers/{id}/retry", UUID.randomUUID())).andExpect(status().is(status))
                .andExpect(jsonPath("$.detail").value(detail));
    }

    @Test
    void theReasonIsInTheBody() throws Exception {
        UUID unknown = UUID.randomUUID();
        api.perform(get("/api/v1/transfers/{id}", unknown)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("Transfert inconnu : " + unknown));
        api.perform(get("/api/v1/transfers?limit=0")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("limit doit être compris entre 1 et 500"));
        retryFailsWith(new RetryRefusedException("paquets disparus"), 409, "paquets disparus");
        retryFailsWith(new TransportException("relais injoignable"), 502, "relais injoignable");
    }

    @Test
    void aBusyOrchestratorIsUnavailable() throws Exception {
        CompletableFuture<Transfer> late = mock();
        when(late.get(any(Long.class), any())).thenThrow(new TimeoutException());
        when(sender.retry(any(), any())).thenReturn(late);

        api.perform(post("/api/v1/transfers/{id}/retry", UUID.randomUUID()))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.detail").exists());
    }
}
