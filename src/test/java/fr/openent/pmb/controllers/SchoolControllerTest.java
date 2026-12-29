package fr.openent.pmb.controllers;

import fr.openent.pmb.services.SchoolService;
import fr.wseduc.webutils.Either;
import io.vertx.core.Handler;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.entcore.common.user.DefaultFunctions;
import org.entcore.common.user.UserInfos;
import org.entcore.common.user.UserUtils;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Régression du 29/12/2026 : PUT /pmb/schools/1/connection échouait avec
 * « IllegalStateException: Request has already been read » car le corps de la requête
 * était lu APRÈS l'appel asynchrone à la base (SchoolService.list), c'est-à-dire une fois la
 * requête terminée. Le test reproduit le comportement de Vert.x : lire le corps d'une requête
 * déjà terminée lève l'exception.
 */
public class SchoolControllerTest {

    private static final String SCHOOL_ID = "1";
    private static final String STRUCTURE = "0263f043-564a-421f-9641-49652a3c2dd8";

    /** Requête simulée qui se comporte comme Vert.x : un corps ne peut plus être lu une fois la requête terminée. */
    private static class RequeteSimulee {
        final HttpServerRequest request = mock(HttpServerRequest.class);
        final AtomicBoolean terminee = new AtomicBoolean(false);
        final AtomicReference<Handler<Buffer>> gestionnaireDeCorps = new AtomicReference<>();

        @SuppressWarnings("unchecked")
        RequeteSimulee() {
            when(request.getParam("schoolId")).thenReturn(SCHOOL_ID);
            when(request.response()).thenReturn(mock(HttpServerResponse.class, org.mockito.Mockito.RETURNS_SELF));
            when(request.bodyHandler(any())).thenAnswer(invocation -> {
                if (terminee.get()) {
                    throw new IllegalStateException("Request has already been read");
                }
                gestionnaireDeCorps.set(invocation.getArgument(0));
                return request;
            });
        }

        /** Livre le corps au gestionnaire enregistré, comme le fait Vert.x à l'arrivée des données. */
        void livrerLeCorps(JsonObject corps) {
            Handler<Buffer> gestionnaire = gestionnaireDeCorps.get();
            if (gestionnaire != null) {
                gestionnaire.handle(Buffer.buffer(corps.encode()));
            }
        }
    }

    private static UserInfos administrateurLocal() {
        UserInfos user = new UserInfos();
        user.setUserId("admin-local");
        user.setStructures(Collections.singletonList(STRUCTURE));
        user.setFunctions(new HashMap<>());
        return user;
    }

    private static UserInfos superAdministrateur() {
        UserInfos user = new UserInfos();
        user.setUserId("super-admin");
        user.setFunctions(new HashMap<String, UserInfos.Function>() {{
            put(DefaultFunctions.SUPER_ADMIN, new UserInfos.Function());
        }});
        return user;
    }

    private static JsonArray etablissements(String idneo) {
        return new JsonArray().add(new JsonObject().put("id", Integer.parseInt(SCHOOL_ID)).put("idneo", idneo));
    }

    @SuppressWarnings("unchecked")
    private static void simulerSession(MockedStatic<UserUtils> userUtils, UserInfos user) {
        userUtils.when(() -> UserUtils.getUserInfos(any(), any(HttpServerRequest.class), any(Handler.class)))
                .thenAnswer(invocation -> {
                    ((Handler<UserInfos>) invocation.getArgument(2)).handle(user);
                    return null;
                });
    }

    @Test
    @SuppressWarnings("unchecked")
    public void administrateurLocalDeSonEtablissementPeutMettreAJourLaConnexionApresUnAppelBaseLong() {
        SchoolService service = mock(SchoolService.class);
        List<Handler<Either<String, JsonArray>>> appelsBase = new ArrayList<>();
        org.mockito.Mockito.doAnswer(invocation -> {
            appelsBase.add(invocation.getArgument(0)); // la base répond plus tard
            return null;
        }).when(service).list(any());
        RequeteSimulee requete = new RequeteSimulee();
        JsonObject connexion = new JsonObject().put("host", "pmb.exemple.fr");

        try (MockedStatic<UserUtils> userUtils = mockStatic(UserUtils.class)) {
            simulerSession(userUtils, administrateurLocal());

            new SchoolController(service).updateConnection(requete.request);

            requete.livrerLeCorps(connexion); // le corps arrive pendant la requête
            requete.terminee.set(true);       // la requête se termine avant la réponse de la base
            // La base répond : avant le correctif, lire le corps ici levait IllegalStateException.
            appelsBase.forEach(h -> h.handle(new Either.Right<>(etablissements(STRUCTURE))));
        }

        ArgumentCaptor<JsonObject> corps = ArgumentCaptor.forClass(JsonObject.class);
        verify(service).updateConnection(eq(SCHOOL_ID), corps.capture(), any());
        assertNotNull(corps.getValue());
        org.junit.Assert.assertEquals("pmb.exemple.fr", corps.getValue().getString("host"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void administrateurLocalNePeutPasModifierLaConnexionDUnAutreEtablissement() {
        SchoolService service = mock(SchoolService.class);
        org.mockito.Mockito.doAnswer(invocation -> {
            ((Handler<Either<String, JsonArray>>) invocation.getArgument(0))
                    .handle(new Either.Right<>(etablissements("autre-structure")));
            return null;
        }).when(service).list(any());
        RequeteSimulee requete = new RequeteSimulee();

        try (MockedStatic<UserUtils> userUtils = mockStatic(UserUtils.class)) {
            simulerSession(userUtils, administrateurLocal());

            new SchoolController(service).updateConnection(requete.request);
            requete.livrerLeCorps(new JsonObject().put("host", "pmb.exemple.fr"));
        }

        verify(service, never()).updateConnection(anyString(), any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void superAdministrateurMetAJourLaConnexionMemeSiLaSessionRepondApresLaFinDeLaRequete() {
        SchoolService service = mock(SchoolService.class);
        RequeteSimulee requete = new RequeteSimulee();
        JsonObject connexion = new JsonObject().put("host", "pmb.exemple.fr");
        AtomicReference<Handler<UserInfos>> reponseSession = new AtomicReference<>();

        try (MockedStatic<UserUtils> userUtils = mockStatic(UserUtils.class)) {
            userUtils.when(() -> UserUtils.getUserInfos(any(), any(HttpServerRequest.class), any(Handler.class)))
                    .thenAnswer(invocation -> {
                        reponseSession.set(invocation.getArgument(2)); // la session répond plus tard
                        return null;
                    });

            new SchoolController(service).updateConnection(requete.request);

            requete.livrerLeCorps(connexion);
            requete.terminee.set(true);
            if (reponseSession.get() != null) {
                reponseSession.get().handle(superAdministrateur());
            }
        }

        verify(service).updateConnection(eq(SCHOOL_ID), any(JsonObject.class), any());
    }
}
