package dev.inboxbridge.web.admin;

import com.fasterxml.jackson.databind.JsonNode;
import dev.inboxbridge.security.RequireAdmin;
import dev.inboxbridge.service.admin.ReleaseCheckService;
import dev.inboxbridge.service.admin.ReleaseCheckService.Status;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

@Path("/api/admin/release-check")
@Produces(MediaType.APPLICATION_JSON)
@RequireAdmin
public class ReleaseCheckResource {
    @Inject
    ReleaseCheckService service;

    @GET
    public Status status() {
        return service.status();
    }

    @PUT
    @Consumes(MediaType.APPLICATION_JSON)
    public Status configure(JsonNode request) {
        if (request == null || !request.path("automatic").isBoolean()) throw new BadRequestException();
        return service.setAutomatic(request.get("automatic").booleanValue());
    }

    @POST
    public Status check() {
        return service.checkNow();
    }
}
