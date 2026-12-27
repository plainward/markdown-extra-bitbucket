package com.plainward.bitbucket.markdownx.rest;

import com.atlassian.bitbucket.auth.AuthenticationContext;
import com.atlassian.bitbucket.permission.Permission;
import com.atlassian.bitbucket.permission.PermissionService;
import com.atlassian.plugin.spring.scanner.annotation.imports.ComponentImport;
import com.plainward.bitbucket.markdownx.service.PlantUmlService;
import com.plainward.bitbucket.markdownx.service.SettingsService;

import javax.inject.Inject;
import javax.inject.Named;
import javax.ws.rs.*;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;
import java.util.HashMap;
import java.util.Map;

@Named
@Path("/plantuml")
public class PlantUmlRestController {

    private final PlantUmlService plantUmlService;
    private final SettingsService settingsService;
    private final AuthenticationContext authenticationContext;
    /** Not in Response.Status of the older JAX-RS. */
    private static final int TOO_MANY_REQUESTS = 429;

    private final PermissionService permissionService;

    @Inject
    public PlantUmlRestController(PlantUmlService plantUmlService,
                                  SettingsService settingsService,
                                  @ComponentImport AuthenticationContext authenticationContext,
                                  @ComponentImport PermissionService permissionService) {
        this.plantUmlService = plantUmlService;
        this.settingsService = settingsService;
        this.authenticationContext = authenticationContext;
        this.permissionService = permissionService;
    }

    /** Whether the server has room for PlantUML. For administrators only: it tells how much memory is free. */
    @GET
    @Path("/status")
    @Produces(MediaType.APPLICATION_JSON)
    public Response status() {
        if (!authenticationContext.isAuthenticated() || !permissionService.hasGlobalPermission(Permission.SYS_ADMIN)) {
            return Response.status(Response.Status.FORBIDDEN).build();
        }
        return Response.ok(plantUmlService.status()).build();
    }

    @POST
    @Path("/render")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response renderPlantUml(Map<String, String> request) {
        if (!authenticationContext.isAuthenticated()) {
            Map<String, String> error = new HashMap<>();
            error.put("error", "Authentication required");
            return Response.status(Response.Status.FORBIDDEN).entity(error).build();
        }

        if (!settingsService.isPlantUmlEnabled()) {
            Map<String, String> error = new HashMap<>();
            error.put("error", "PlantUML is turned off");
            return Response.status(Response.Status.FORBIDDEN).entity(error).build();
        }

        String source = request == null ? null : request.get("source");
        if (source == null || source.trim().isEmpty()) {
            Map<String, String> error = new HashMap<>();
            error.put("error", "Missing 'source' field");
            return Response.status(Response.Status.BAD_REQUEST).entity(error).build();
        }

        try {
            String svg = plantUmlService.renderSvg(authenticationContext.getCurrentUser().getName(), source,
                    settingsService::isPlantUmlEnabled, settingsService.getDrawingSeconds());
            Map<String, String> result = new HashMap<>();
            result.put("svg", svg);
            return Response.ok(result).build();
        } catch (PlantUmlService.PlantUmlBusyException e) {
            Map<String, String> error = new HashMap<>();
            error.put("error", e.getMessage());
            return Response.status(Response.Status.SERVICE_UNAVAILABLE).entity(error).build();
        } catch (PlantUmlService.PlantUmlLimitException e) {
            Map<String, String> error = new HashMap<>();
            error.put("error", e.getMessage());
            return Response.status(TOO_MANY_REQUESTS).entity(error).build();
        } catch (PlantUmlService.PlantUmlRenderException e) {
            Map<String, String> error = new HashMap<>();
            error.put("error", e.getMessage());
            return Response.status(Response.Status.BAD_REQUEST).entity(error).build();
        }
    }
}
