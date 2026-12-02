package net.atos.entng.rbs.controllers;

import org.junit.Test;

import static org.junit.Assert.*;

public class BookingControllerBundleTest {

    @Test
    public void extraitLesNomsDuMessagePostgreSQL() {
        String msg = "ERROR: rbs.bundle.equipment.unavailable:Vidéoprojecteur A, Vidéoprojecteur B\n  Where: PL/pgSQL function inline_code_block line 1 at RAISE";
        assertEquals("Vidéoprojecteur A, Vidéoprojecteur B", BookingController.extractBundleEquipmentNames(msg));
    }

    @Test
    public void extraitUnNomSansSuite() {
        assertEquals("Chariot", BookingController.extractBundleEquipmentNames("rbs.bundle.equipment.unavailable:Chariot"));
    }

    @Test
    public void ignoreLesAutresErreurs() {
        assertNull(BookingController.extractBundleEquipmentNames("duplicate key value"));
        assertNull(BookingController.extractBundleEquipmentNames(null));
    }
}
