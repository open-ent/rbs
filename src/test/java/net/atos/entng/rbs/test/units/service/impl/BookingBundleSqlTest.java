package net.atos.entng.rbs.test.units.service.impl;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import net.atos.entng.rbs.models.Booking;
import net.atos.entng.rbs.models.Resource;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * Réservation groupée salle + matériel : contrôle des requêtes produites et du modèle. L'exécution réelle des
 * requêtes (création, garde, modification, statut, cascade) est rejouée contre PostgreSQL dans le scénario
 * documenté dans docs/bundle-salle-materiel.md.
 */
public class BookingBundleSqlTest {

    // BookingBundleSql est visible dans son paquet seulement : on l'appelle par réflexion pour ne pas élargir
    // sa visibilité pour les besoins du test.
    private static Object call(String method, Class<?>[] types, Object... args) throws Exception {
        Class<?> c = Class.forName("net.atos.entng.rbs.service.impl.BookingBundleSql");
        java.lang.reflect.Method m = c.getDeclaredMethod(method, types);
        m.setAccessible(true);
        return m.invoke(null, args);
    }

    @Test
    public void createChildrenReserveLeMaterielMobileAffecteEtDisponibleDeLaSalleAOption() throws Exception {
        JsonObject o = (JsonObject) call("createChildren", new Class<?>[]{Object.class, String.class, String.class, String.class},
                12L, "user-1", "2099-01-05 08:00:00", "2099-01-05 10:00:00");
        String q = o.getString("query");
        assertTrue(q.startsWith("INSERT INTO rbs.booking"));
        assertTrue("seule une salle à option active est concernée", q.contains("room.bundle_equipment IS TRUE"));
        assertTrue("matériel mobile uniquement", q.contains("e.is_mobile IS TRUE"));
        assertTrue("matériel indisponible exclu du lot", q.contains("e.is_available IS NOT FALSE"));
        assertTrue("la fille se rattache à la salle", q.contains("rb.id FROM") && q.contains("bundle_parent_id"));
        assertTrue("uniquement la réservation de CETTE transaction", q.contains("rb.created = NOW()"));
        assertTrue("jamais deux filles pour le même matériel", q.contains("NOT EXISTS"));
        assertTrue("contrôle de capacité du matériel", q.contains("COALESCE(e.quantity, 0)"));
        assertEquals(new JsonArray().add(12L).add("user-1").add("2099-01-05 08:00:00").add("2099-01-05 10:00:00"),
                o.getJsonArray("values"));
    }

    @Test
    public void laGardeLeveUneErreurIdentifiableAvecLesNomsDuMateriel() throws Exception {
        String g = (String) call("guardAllEquipmentBooked", new Class<?>[]{});
        assertTrue(g.startsWith("DO $$"));
        assertTrue(g.contains("RAISE EXCEPTION 'rbs.bundle.equipment.unavailable:%'"));
        assertTrue(g.contains("string_agg(DISTINCT e.name"));
    }

    @Test
    public void laModificationSuitLeMotifLesHorairesEtLeStatutDeLaSalle() throws Exception {
        JsonObject o = (JsonObject) call("updateChildren", new Class<?>[]{Object.class}, 5L);
        String q = o.getString("query");
        assertTrue(q.contains("start_date = p.start_date") && q.contains("end_date = p.end_date"));
        assertTrue(q.contains("status = p.status") && q.contains("booking_reason = p.booking_reason"));
        assertTrue("la fille ne se compte pas elle-même dans la capacité", q.contains("b.id != c.id"));
        assertEquals(new JsonArray().add(5L), o.getJsonArray("values"));
    }

    @Test
    public void laGardeDeModificationIgnoreUnIdentifiantNonNumerique() throws Exception {
        // Ex. : « abc » dans l'URL ne doit ni lever d'exception ni s'injecter dans le bloc DO.
        String g = (String) call("guardChildrenFollowed", new Class<?>[]{Object.class}, "5; DROP TABLE rbs.booking");
        assertEquals("SELECT 1", g);
    }

    @Test
    public void laGardeDeModificationRefuseUneFilleResteeSurLAncienCreneau() throws Exception {
        String g = (String) call("guardChildrenFollowed", new Class<?>[]{Object.class}, 5L);
        assertTrue(g.contains("p.id = 5"));
        assertTrue(g.contains("c.start_date <> p.start_date"));
        assertTrue(g.contains("rbs.bundle.equipment.unavailable"));
    }

    @Test
    public void leStatutDeLaSalleEstReporteSeulementSiLaSalleAPris() throws Exception {
        JsonObject o = (JsonObject) call("cascadeStatus", new Class<?>[]{Object.class, int.class, String.class}, 5L, 3, "mod-1");
        assertTrue("report seulement si le statut de la salle est bien celui décidé", o.getString("query").contains("p.status = ?"));
        assertEquals(new JsonArray().add(3).add("mod-1").add(5L).add(3), o.getJsonArray("values"));
    }

    @Test
    public void l_option_est_desactivee_par_defaut() {
        assertFalse(new Resource(new JsonObject()).isBundleEquipment());
        assertFalse("sans ressource connue", new Booking(new JsonObject(), null).isBundleEquipment());
        assertTrue(new Booking(new JsonObject(), new Resource(new JsonObject().put("bundle_equipment", true))).isBundleEquipment());
    }
}
