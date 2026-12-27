package com.plainward.bitbucket.markdownx.rest;

import com.atlassian.bitbucket.auth.AuthenticationContext;
import com.atlassian.bitbucket.permission.Permission;
import com.atlassian.bitbucket.permission.PermissionService;
import com.atlassian.bitbucket.user.ApplicationUser;
import com.plainward.bitbucket.markdownx.service.PlantUmlService;
import com.plainward.bitbucket.markdownx.service.SettingsService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import javax.ws.rs.core.Response;
import java.util.Map;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.*;

class RestControllerTest {

    private static final Map<String, String> DIAGRAM = Map.of("source", "A -> B");
    private static final Map<String, Object> UPDATE = Map.of("plantumlEnabled", false);

    private final AuthenticationContext auth = mock(AuthenticationContext.class);
    private final PermissionService permissions = mock(PermissionService.class);
    private final PlantUmlService renderer = mock(PlantUmlService.class);
    private final SettingsService settings = mock(SettingsService.class);
    private final PlantUmlRestController plant = new PlantUmlRestController(renderer, settings, auth, permissions);
    private final SettingsRestController config = new SettingsRestController(settings, auth, permissions);
    private final Response.ResponseBuilder builder = mock(Response.ResponseBuilder.class, RETURNS_SELF);
    private final Response result = mock(Response.class);
    private MockedStatic<Response> responses;

    @BeforeEach
    void setUp() {
        // Bitbucket supplies the JAX-RS runtime. Only its API is on the test classpath.
        responses = mockStatic(Response.class);
        responses.when(() -> Response.status(any(Response.Status.class))).thenReturn(builder);
        responses.when(() -> Response.status(anyInt())).thenReturn(builder);
        responses.when(() -> Response.ok(any())).thenReturn(builder);
        when(builder.build()).thenReturn(result);
    }

    @AfterEach
    void tearDown() {
        responses.close();
    }

    @Test
    void busyRendererReturns503() throws Exception {
        ApplicationUser user = mock(ApplicationUser.class);
        when(user.getName()).thenReturn("alice");
        when(auth.getCurrentUser()).thenReturn(user);
        when(auth.isAuthenticated()).thenReturn(true);
        when(settings.isPlantUmlEnabled()).thenReturn(true);
        when(settings.getDrawingSeconds()).thenReturn(60);
        when(renderer.renderSvg(eq("alice"), eq("A -> B"), any(BooleanSupplier.class), eq(60)))
                .thenThrow(new PlantUmlService.PlantUmlBusyException("busy"));

        assertSame(result, plant.renderPlantUml(DIAGRAM));
        responses.verify(() -> Response.status(Response.Status.SERVICE_UNAVAILABLE));
        verify(builder).entity(Map.of("error", "busy"));
    }

    @Test
    void anonymousUsersCanReadSettingsButCannotRender() {
        Map<String, Object> values = Map.of("mermaidEnabled", false, "plantumlEnabled", true,
                "mathEnabled", true, "mermaidTheme", "dark");
        when(settings.getSettings()).thenReturn(values);
        when(settings.isPlantUmlEnabled()).thenReturn(true);

        assertSame(result, config.getSettings());
        responses.verify(() -> Response.ok(values));
        assertSame(result, plant.renderPlantUml(DIAGRAM));
        responses.verify(() -> Response.status(Response.Status.FORBIDDEN));
        verify(builder).entity(Map.of("error", "Authentication required"));
        verifyNoInteractions(renderer);
    }

    @Test
    void disabledRendererRejectsSignedInUsers() {
        when(auth.isAuthenticated()).thenReturn(true);
        when(settings.isPlantUmlEnabled()).thenReturn(false);
        assertSame(result, plant.renderPlantUml(DIAGRAM));
        responses.verify(() -> Response.status(Response.Status.FORBIDDEN));
        verify(builder).entity(Map.of("error", "PlantUML is turned off"));
        verifyNoInteractions(renderer);
    }

    @Test
    void anonymousUsersCannotReadMemoryOrChangeSettings() {
        when(permissions.hasGlobalPermission(Permission.SYS_ADMIN)).thenReturn(true);
        assertAdminActionsForbidden();
    }

    @Test
    void ordinaryUsersCannotReadMemoryOrChangeSettings() {
        when(auth.isAuthenticated()).thenReturn(true);
        assertAdminActionsForbidden();
    }

    private void assertAdminActionsForbidden() {
        assertSame(result, plant.status());
        assertSame(result, config.saveSettings(UPDATE));
        responses.verify(() -> Response.status(Response.Status.FORBIDDEN), times(2));
        verifyNoInteractions(renderer, settings);
    }

    @Test
    void systemAdminsCanReadMemoryAndChangeSettings() {
        when(auth.isAuthenticated()).thenReturn(true);
        when(permissions.hasGlobalPermission(Permission.SYS_ADMIN)).thenReturn(true);
        Map<String, Object> memory = Map.of("freeMb", 2500L, "neededMb", 3000L, "enough", false);
        when(renderer.status()).thenReturn(memory);

        assertSame(result, plant.status());
        responses.verify(() -> Response.ok(memory));
        assertSame(result, config.saveSettings(UPDATE));
        verify(settings).saveSettings(UPDATE);
        responses.verify(() -> Response.ok(Map.of("status", "saved")));
    }

    @Test
    void usedUpDrawingTimeReturns429() throws Exception {
        ApplicationUser user = mock(ApplicationUser.class);
        when(user.getName()).thenReturn("alice");
        when(auth.getCurrentUser()).thenReturn(user);
        when(auth.isAuthenticated()).thenReturn(true);
        when(settings.isPlantUmlEnabled()).thenReturn(true);
        when(settings.getDrawingSeconds()).thenReturn(60);
        when(renderer.renderSvg(eq("alice"), eq("A -> B"), any(BooleanSupplier.class), eq(60)))
                .thenThrow(new PlantUmlService.PlantUmlLimitException("later"));
        assertSame(result, plant.renderPlantUml(DIAGRAM));
        responses.verify(() -> Response.status(429));
        verify(builder).entity(Map.of("error", "later"));
    }

    @Test
    void aWrongDrawingTimeIsNotSaved() {
        when(auth.isAuthenticated()).thenReturn(true);
        when(permissions.hasGlobalPermission(Permission.SYS_ADMIN)).thenReturn(true);
        assertSame(result, config.saveSettings(Map.of(SettingsService.DRAWING_SECONDS, 5)));
        responses.verify(() -> Response.status(Response.Status.BAD_REQUEST));
        verifyNoInteractions(settings);
    }
}
