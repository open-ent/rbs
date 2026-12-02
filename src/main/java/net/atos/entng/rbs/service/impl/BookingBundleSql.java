package net.atos.entng.rbs.service.impl;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

/**
 * Requêtes de la réservation groupée « salle + matériel affecté » (cf. docs/bundle-salle-materiel.md).
 *
 * <p>Le matériel concerné est celui affecté à la salle (rbs.resource_assignment), mobile
 * ({@code is_mobile}) et disponible ({@code is_available}) : un matériel marqué indisponible sort du lot
 * au lieu de bloquer toutes les réservations de la salle.</p>
 *
 * <p>Ex. : la salle 12 (option active) a les vidéoprojecteurs A et B. Réserver la salle 12 mardi 8 h-10 h insère
 * deux réservations « filles » (A et B, mêmes horaires, {@code bundle_parent_id} = réservation de la salle).</p>
 */
final class BookingBundleSql {

	/** Préfixe du message d'erreur levé quand le matériel manque ; repris par le contrôleur pour répondre 409. */
	static final String UNAVAILABLE_MARKER = "rbs.bundle.equipment.unavailable";

	private BookingBundleSql() {
	}

	/** Jointures communes : réservation de salle rb, la salle, son affectation et le matériel e du lot. */
	private static final String BUNDLE_JOINS =
			" FROM rbs.booking rb"
			+ " INNER JOIN rbs.resource room ON room.id = rb.resource_id AND room.bundle_equipment IS TRUE"
			+ " INNER JOIN rbs.resource_assignment ra ON (ra.resource_id_1 = room.id OR ra.resource_id_2 = room.id)"
			+ " INNER JOIN rbs.resource e ON e.id = (CASE WHEN ra.resource_id_1 = room.id THEN ra.resource_id_2 ELSE ra.resource_id_1 END)"
			+ " AND e.is_mobile IS TRUE AND e.is_available IS NOT FALSE";

	/**
	 * Crée, pour un créneau, une réservation fille par matériel du lot de la salle, sur la réservation de salle
	 * insérée dans la même transaction ({@code created = NOW()} : NOW() est figé pour toute la transaction).
	 * Même contrôle de capacité que toute réservation : un matériel déjà pris n'est pas inséré (la garde le
	 * détecte ensuite). La réservation fille reprend propriétaire, motif, statut et horaires de la salle.
	 */
	static JsonObject createChildren(Object roomId, String ownerId, String startSql, String endSql) {
		String query = "INSERT INTO rbs.booking (resource_id, owner, booking_reason, quantity, status, start_date, end_date, bundle_parent_id)"
				+ " SELECT e.id, rb.owner, rb.booking_reason, 1, rb.status, rb.start_date, rb.end_date, rb.id"
				+ BUNDLE_JOINS
				+ " WHERE rb.resource_id = ? AND rb.owner = ? AND rb.start_date = ? AND rb.end_date = ?"
				+ " AND rb.bundle_parent_id IS NULL AND rb.created = NOW()"
				+ " AND NOT EXISTS (SELECT 1 FROM rbs.booking c WHERE c.bundle_parent_id = rb.id AND c.resource_id = e.id)"
				+ " AND (COALESCE(e.quantity, 0) - COALESCE((SELECT SUM(COALESCE(b.quantity, 0)) FROM rbs.booking b"
				+ "  WHERE b.resource_id = e.id AND b.status IN (1, 2) AND b.start_date < rb.end_date AND b.end_date > rb.start_date"
				+ "  AND (b.is_periodic IS NOT TRUE OR b.parent_booking_id IS NOT NULL)), 0)) >= 1";
		return new JsonObject().put("query", query)
				.put("values", new JsonArray().add(roomId).add(ownerId).add(startSql).add(endSql));
	}

	/**
	 * Garde « tout ou rien » : lève {@value #UNAVAILABLE_MARKER}:noms si une réservation de salle créée dans
	 * cette transaction n'a pas obtenu tout son matériel, ce qui annule la transaction entière (la salle n'est
	 * jamais réservée sans son matériel). Sans effet pour les salles sans option ou sans matériel affecté.
	 */
	static String guardAllEquipmentBooked() {
		return "DO $$ DECLARE missing TEXT; BEGIN"
				+ " SELECT string_agg(DISTINCT e.name, ', ') INTO missing" + BUNDLE_JOINS
				+ " WHERE rb.bundle_parent_id IS NULL AND rb.created = NOW()"
				+ " AND NOT EXISTS (SELECT 1 FROM rbs.booking c WHERE c.bundle_parent_id = rb.id AND c.resource_id = e.id);"
				+ " IF missing IS NOT NULL THEN RAISE EXCEPTION '" + UNAVAILABLE_MARKER + ":%', missing; END IF;"
				+ " END $$";
	}

	/**
	 * Reporte sur les réservations filles de la réservation {@code bookingId} les horaires, le motif et le statut
	 * de la réservation de salle, avec le contrôle de capacité du matériel (hors la réservation fille elle-même).
	 */
	static JsonObject updateChildren(Object bookingId) {
		String query = "UPDATE rbs.booking c SET start_date = p.start_date, end_date = p.end_date,"
				+ " booking_reason = p.booking_reason, status = p.status, modified = NOW()"
				+ " FROM rbs.booking p, rbs.resource e"
				+ " WHERE p.id = ? AND c.bundle_parent_id = p.id AND e.id = c.resource_id"
				+ " AND (COALESCE(e.quantity, 0) - COALESCE((SELECT SUM(COALESCE(b.quantity, 0)) FROM rbs.booking b"
				+ "  WHERE b.resource_id = e.id AND b.id != c.id AND b.status IN (1, 2)"
				+ "  AND b.start_date < p.end_date AND b.end_date > p.start_date"
				+ "  AND (b.is_periodic IS NOT TRUE OR b.parent_booking_id IS NOT NULL)), 0)) >= c.quantity";
		return new JsonObject().put("query", query).put("values", new JsonArray().add(bookingId));
	}

	/**
	 * Garde de la modification : une réservation fille dont les horaires diffèrent encore de ceux de la salle n'a
	 * pas pu suivre (matériel pris sur le nouveau créneau) : on annule tout. Si la salle elle-même n'a pas été
	 * modifiée (conflit de salle), les filles sont inchangées donc alignées : rien n'est levé.
	 */
	static String guardChildrenFollowed(Object bookingId) {
		// Le bloc DO n'accepte pas de paramètre : l'identifiant y est écrit en clair, donc exigé numérique. Un
		// identifiant non numérique (ex. « abc » dans l'URL) ne doit pas lever d'exception ici : la modification
		// elle-même est refusée par sa requête paramétrée, la garde devient alors sans effet.
		final long id;
		try {
			id = Long.parseLong(String.valueOf(bookingId));
		} catch (NumberFormatException e) {
			return "SELECT 1";
		}
		return "DO $$ DECLARE missing TEXT; BEGIN"
				+ " SELECT string_agg(DISTINCT e.name, ', ') INTO missing"
				+ " FROM rbs.booking c INNER JOIN rbs.booking p ON p.id = c.bundle_parent_id INNER JOIN rbs.resource e ON e.id = c.resource_id"
				+ " WHERE p.id = " + id
				+ " AND (c.start_date <> p.start_date OR c.end_date <> p.end_date);"
				+ " IF missing IS NOT NULL THEN RAISE EXCEPTION '" + UNAVAILABLE_MARKER + ":%', missing; END IF;"
				+ " END $$";
	}

	/** Reporte sur les réservations filles le statut décidé (validée, refusée, suspendue) pour la salle. */
	static JsonObject cascadeStatus(Object bookingId, int newStatus, String moderatorId) {
		String query = "UPDATE rbs.booking c SET status = ?, moderator_id = COALESCE(?, c.moderator_id), modified = NOW()"
				+ " FROM rbs.booking p WHERE p.id = ? AND c.bundle_parent_id = p.id AND p.status = ?";
		return new JsonObject().put("query", query)
				.put("values", new JsonArray().add(newStatus).add(moderatorId).add(bookingId).add(newStatus));
	}
}
