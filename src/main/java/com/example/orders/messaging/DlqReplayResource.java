package com.example.orders.messaging;

import com.example.orders.common.http.QueryParams;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

import java.util.Map;

/** Operação administrativa de replay de mensagens em DLQ. */
@Path("/api/admin/dlq/replay")
@Produces(MediaType.APPLICATION_JSON)
@RolesAllowed("admin")
@Tag(name = "Administração", description = "Operações administrativas (DLQ, etc.)")
public class DlqReplayResource {

    private final DlqReplayService replayService;

    public DlqReplayResource(DlqReplayService replayService) {
        this.replayService = replayService;
    }

    @POST
    @Operation(summary = "Republica registros ainda não reenviados de uma DLQ para o tópico original")
    public Map<String, Object> replay(@QueryParam("sourceTopic") String sourceTopic,
                                      @QueryParam("limit") String limit) {
        String topic = sourceTopic == null || sourceTopic.isBlank() ? "order-events-dlq" : sourceTopic.trim();
        int replayed = replayService.replay(topic, QueryParams.intValue(limit, 10, "limit"));
        return Map.of("sourceTopic", topic, "replayed", replayed);
    }
}
