/*
 * Copyright © Région Nord Pas de Calais-Picardie,  Département 91, Région Aquitaine-Limousin-Poitou-Charentes, 2016.
 *
 * This file is part of OPEN ENT NG. OPEN ENT NG is a versatile ENT Project based on the JVM and ENT Core Project.
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation (version 3 of the License).
 *
 * For the sake of explanation, any module that communicate over native
 * Web protocols, such as HTTP, with OPEN ENT NG is outside the scope of this
 * license and could be license under its own terms. This is merely considered
 * normal use of OPEN ENT NG, and does not fall under the heading of "covered work".
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package net.atos.entng.rbs.service.impl;

import fr.wseduc.webutils.Either;
import fr.wseduc.webutils.Either.Right;
import fr.wseduc.webutils.http.Binding;
import fr.wseduc.webutils.http.HttpMethod;
import fr.wseduc.webutils.security.ActionType;
import io.vertx.core.Future;
import io.vertx.core.eventbus.Message;
import io.vertx.core.Promise;
import net.atos.entng.rbs.controllers.BookingController;
import net.atos.entng.rbs.core.constants.Field;
import net.atos.entng.rbs.filters.TypeAndResourceAppendPolicy;
import net.atos.entng.rbs.helpers.FutureHelper;
import net.atos.entng.rbs.model.ExportBooking;
import net.atos.entng.rbs.model.ExportRequest;
import net.atos.entng.rbs.models.Slots;
import net.atos.entng.rbs.service.BookingService;
import org.entcore.common.service.impl.SqlCrudService;
import org.entcore.common.sql.Sql;
import org.entcore.common.sql.SqlResult;
import org.entcore.common.sql.SqlStatementsBuilder;
import org.entcore.common.user.UserInfos;
import org.entcore.common.utils.DateUtils;
import org.entcore.common.utils.StringUtils;
import io.vertx.core.Handler;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.core.logging.Logger;
import io.vertx.core.logging.LoggerFactory;

import java.text.ParseException;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.time.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import net.atos.entng.rbs.models.Booking;
import net.atos.entng.rbs.models.Slot;
import net.atos.entng.rbs.models.Slot.SlotIterable;
import static net.atos.entng.rbs.BookingStatus.*;
import static net.atos.entng.rbs.BookingUtils.*;
import static org.entcore.common.sql.Sql.parseId;
import static org.entcore.common.sql.SqlResult.*;

public class BookingServiceSqlImpl extends SqlCrudService implements BookingService {

	private final static String LOCK_BOOKING_QUERY = "LOCK TABLE rbs.booking IN SHARE ROW EXCLUSIVE MODE;";
	private final static String UPSERT_USER_QUERY = "SELECT rbs.merge_users(?,?)";
	public final static String DATE_FORMAT = "DD/MM/YY HH24:MI";
	private static final Logger log = LoggerFactory.getLogger(BookingServiceSqlImpl.class);
	private static DateTimeFormatter sqlFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ENGLISH)
			.withZone(ZoneOffset.UTC);

	public BookingServiceSqlImpl() {
		super("rbs", "booking");
	}

	static String toSQLTimestamp(Long timestamp) {
		return timestamp == null ? null : sqlFormatter.format(Instant.ofEpochSecond(timestamp));
	}

	/**
	 * Iterates through an array of bookings to save them
	 * The index of the resource ids must be the same as the corresponding booking
	 * @param resourceIds {@link List<Integer>} the array of resource ids
	 * @param bookings {@link List<Booking>} the array of bookings
	 * @param user {@link UserInfos} the user
	 * @return {@link Future<JsonArray>} an array of saved bookings
	 */
	@Override
	public Future<JsonArray> createBookings(final List<Integer> resourceIds, final List<Booking> bookings, final UserInfos user) {
		Promise<JsonArray> promise = Promise.promise();

		List<Future<JsonArray>> bookingsFuture = new ArrayList<>();

		for (Booking booking : bookings) {
			JsonArray bookingSlotsArray = booking.getJson().getJsonArray(Field.SLOTS, new JsonArray());

			booking.setSlots(new Slots(bookingSlotsArray));
			Promise<JsonArray> bookingPromise = Promise.promise();
			String bookingResourceId = resourceIds.get(bookings.indexOf(booking)).toString();
			createBooking(bookingResourceId, booking, user, FutureHelper.handlerJsonArray(bookingPromise));
			bookingsFuture.add(bookingPromise.future());
		}

		FutureHelper.all(bookingsFuture)
				.onSuccess((res) -> {
					JsonArray savedBookings = new JsonArray();
					// Réservation refusée (créneau déjà pris) : résultat vide, simplement absente de la
					// réponse — l'appelant compare aux ressources demandées pour signaler le conflit.
					// Ex. salle 201 déjà prise : getValue(0) levait une exception et le bus ne répondait plus.
					bookingsFuture.stream()
							.map((Future::result))
							.filter((savedBooking) -> savedBooking != null && !savedBooking.isEmpty())
							.forEach((savedBooking) -> savedBookings.add(savedBooking.getValue(0)));

					promise.complete(savedBookings);
				})
				.onFailure((err) -> {
					String message = String.format("[Rbs@%s::createBookings]: an error has occurred while saving bookings: %s",
							this.getClass().getSimpleName(), err.getMessage());
					log.error(message);
					promise.fail(err.getMessage());
				});

		return promise.future();
	}

	@Override
	public void createBooking(final String resourceId, final Booking booking, final UserInfos user, final Handler<Either<String, JsonArray>> handler) {
		SqlStatementsBuilder statementsBuilder = new SqlStatementsBuilder();
		// Upsert current user
		statementsBuilder.prepared(UPSERT_USER_QUERY, new JsonArray().add(user.getUserId()).add(user.getUsername()));

		// Lock query to avoid race condition
		statementsBuilder.raw(LOCK_BOOKING_QUERY);

		final int nbSlots = booking.getSlots().size();

		// Mécanisme de priorité : si l'utilisateur courant peut lui-même valider sur cette
		// ressource (cf. appendCanValidateCondition), sa nouvelle réservation ne doit pas être
		// bloquée par une simple demande encore en attente (CREATED) d'un autre utilisateur —
		// cette demande est refusée automatiquement (même comportement que la validation
		// manuelle d'une réservation concurrente, cf. processBooking). Exécuté AVANT les inserts
		// ci-dessous, dans la même transaction, pour que getCreationBooking() (dont le blocage de
		// conflit ignore déjà les REFUSED) ne voie plus ces demandes comme un obstacle.
		booking.getSlots().forEach(slot -> {
			JsonObject refuseStatement = getRefuseConcurrentCreatedBookings(resourceId, slot, user);
			statementsBuilder.prepared(refuseStatement.getString("query"), refuseStatement.getJsonArray("values"));
		});

		booking.getSlots().forEach(slot-> {
			JsonObject statement = getCreationBooking(resourceId, booking, slot, user);
			statementsBuilder.prepared(statement.getString("query"), statement.getJsonArray("values"));
		});

		// Réservation groupée salle + matériel affecté (cf. docs/bundle-salle-materiel.md) : seulement si la
		// salle a l'option active. Une réservation fille par matériel et par créneau, puis une garde qui annule
		// toute la transaction si un matériel manque (tout ou rien). Ces statements viennent APRÈS les créations :
		// l'indexation des résultats ci-dessous (refus, créations) n'est pas modifiée.
		final boolean bundle = booking.isBundleEquipment();
		if (bundle) {
			booking.getSlots().forEach(slot -> {
				JsonObject children = BookingBundleSql.createChildren(parseId(resourceId), user.getUserId(),
						toSQLTimestamp(slot.getStartUTC()), toSQLTimestamp(slot.getEndUTC()));
				statementsBuilder.prepared(children.getString("query"), children.getJsonArray("values"));
			});
			statementsBuilder.raw(BookingBundleSql.guardAllEquipmentBooked());
		}

		// Send queries to eventbus
		Sql.getInstance().transaction(statementsBuilder.build(), event -> {
			Either<String, JsonArray> result = SqlResult.validResults(event);
			if (result.isLeft()) {
				String message = "[RBS@BookingServiceSqlImpl::createBooking] An error has occured during statements transaction";
				log.error(message, result.left().getValue());
				handler.handle(new Either.Left<>(result.left().getValue()));
			} else {
				JsonArray statementsResults = result.right().getValue();
				// Removing the first (upsert current user) and second statements (lock query)
				statementsResults.remove(0);
				statementsResults.remove(0);

				// Les nbSlots premiers statements restants sont les refus automatiques (0 à
				// plusieurs lignes chacun), les nbSlots suivants sont les créations elles-mêmes
				// (0 ou 1 ligne chacun, cf. contrôle de capacité de getCreationBooking). Le contrôleur
				// (getBookingCreationResponse) fait `renderJson(..., bookings.getJsonObject(0))` en
				// s'attendant à LA réservation créée en 1er élément — les créations doivent donc
				// rester devant les refus dans le tableau final, quel que soit l'ordre d'exécution
				// SQL (refus avant créations, nécessaire pour libérer la capacité avant le contrôle).
				JsonArray refusedRows = new JsonArray();
				JsonArray createdRows = new JsonArray();
				// Au-delà des 2 x nbSlots premiers résultats : réservations filles du matériel et garde,
				// volontairement absentes de la réponse (et donc des notifications).
				for (int i = 0; i < Math.min(statementsResults.size(), 2 * nbSlots); i++) {
					JsonArray statementRows = statementsResults.getJsonArray(i);
					JsonArray target = (i < nbSlots) ? refusedRows : createdRows;
					for (int j = 0; j < statementRows.size(); j++) {
						target.add(statementRows.getJsonObject(j));
					}
				}

				JsonArray bookings = new JsonArray();
				bookings.addAll(createdRows);
				bookings.addAll(refusedRows);
				handler.handle(new Either.Right<>(bookings));
			}
		});


	}

	/**
	 * Condition SQL "l'utilisateur courant peut lui-même valider une réservation sur cette
	 * ressource" — même définition que le filtre TypeAndResourceAppendPolicy (partage
	 * "processBooking" **ou** "rbs.booking.publish" sur le type ou la ressource, administrateur
	 * local de l'établissement, ou propriétaire du type/de la ressource). "processBooking"
	 * (Valideur) reste un superset : il autorise en plus à valider les demandes des autres.
	 * "rbs.booking.publish" (BookingController::canAutoValidate) est le nouveau droit fin, qui ne
	 * fait qu'auto-valider les réservations DU titulaire lui-même. Suppose un FROM portant les
	 * alias `r` (rbs.resource) et `t2` (rbs.resource_type, joint sur r.type_id = t2.id) dans la
	 * requête appelante. Ajoute les valeurs correspondantes à `values`, dans l'ordre d'apparition.
	 */
	private String appendCanValidateCondition(JsonArray values, UserInfos user) {
		List<String> groupsAndUserIds = new ArrayList<>();
		groupsAndUserIds.add(user.getUserId());
		if (user.getGroupsIds() != null) {
			groupsAndUserIds.addAll(user.getGroupsIds());
		}
		List<String> localAdminScope = getLocalAdminScope(user);

		StringBuilder canValidate = new StringBuilder();
		canValidate.append("(EXISTS (SELECT 1 FROM rbs.resource_type_shares ts WHERE ts.resource_id = r.type_id")
				.append(" AND ts.member_id IN ").append(Sql.listPrepared(groupsAndUserIds.toArray()))
				.append(" AND ts.action IN ('net-atos-entng-rbs-controllers-BookingController|processBooking',")
				.append(" 'net-atos-entng-rbs-controllers-BookingController|canAutoValidate'))");
		values.addAll(new JsonArray(groupsAndUserIds));

		canValidate.append(" OR EXISTS (SELECT 1 FROM rbs.resource_shares rs WHERE rs.resource_id = r.id")
				.append(" AND rs.member_id IN ").append(Sql.listPrepared(groupsAndUserIds.toArray()))
				.append(" AND rs.action IN ('net-atos-entng-rbs-controllers-BookingController|processBooking',")
				.append(" 'net-atos-entng-rbs-controllers-BookingController|canAutoValidate'))");
		values.addAll(new JsonArray(groupsAndUserIds));

		if (localAdminScope != null && !localAdminScope.isEmpty()) {
			canValidate.append(" OR t2.school_id IN ").append(Sql.listPrepared(localAdminScope.toArray()));
			values.addAll(new JsonArray(localAdminScope));
		}
		canValidate.append(" OR t2.owner = ? OR r.owner = ?)");
		values.add(user.getUserId()).add(user.getUserId());
		return canValidate.toString();
	}

	private JsonObject getCreationBooking(final String resourceId, final Booking booking, final Slot slot, final UserInfos user) {


		Object rId = parseId(resourceId);

		// Insert query
		StringBuilder query = new StringBuilder();
		JsonArray values = new JsonArray();

		query.append("INSERT INTO rbs.booking")
				.append("(resource_id, owner, booking_reason, quantity, status, start_date, end_date)")
				.append(" SELECT  ?, ?, ?, ?,");
		values.add(rId).add(user.getUserId()).add(booking.getBookingReason()).add(booking.getBookingQuantity());

		// Si la validation est activée, la réservation part en attente ("created") — SAUF si le
		// demandeur peut lui-même la valider : elle est alors directement "validated", sans
		// passer par une modération que le même utilisateur pourrait de toute façon accorder
		// lui-même (cf. appendCanValidateCondition).
		query.append(" (SELECT CASE WHEN (r.validation IS true) AND NOT ").append(appendCanValidateCondition(values, user))
				.append(" THEN ? ELSE ? END")
				.append(" FROM rbs.resource AS r INNER JOIN rbs.resource_type AS t2 ON r.type_id = t2.id")
				.append(" WHERE r.id = ?),");
		values.add(CREATED.status()).add(VALIDATED.status()).add(rId);

		// Unix timestamps are converted into postgresql timestamps.
		query.append(" ?, ?");
		values.add(toSQLTimestamp(slot.getStartUTC()))
				.add(toSQLTimestamp(slot.getEndUTC()));

		// Capacity check: insert only if resource has room
		query.append(" WHERE (")
				.append("  (SELECT COALESCE(r.quantity, 0) FROM rbs.resource r WHERE r.id = ?) -")
				.append("  COALESCE((")
				.append("   SELECT SUM(CASE WHEN (b.is_periodic IS NOT TRUE OR b.parent_booking_id IS NOT NULL)")
				.append("   THEN COALESCE(b.quantity, 0) ELSE 0 END)")
				.append("   FROM rbs.booking b")
				.append("   WHERE b.resource_id = ?")
				.append("     AND b.status IN (1, 2)")
				.append("     AND b.start_date < ?")
				.append("     AND b.end_date > ?")
				.append("     AND (b.is_periodic IS NOT TRUE OR b.parent_booking_id IS NOT NULL)")
				.append("  ), 0)")
				.append(") >= ?");
		values.add(rId)
				.add(rId)
				.add(toSQLTimestamp(slot.getEndUTC()))
				.add(toSQLTimestamp(slot.getStartUTC()))
				.add(booking.getBookingQuantity());

		// Returning result — resource_id inclus : permet à l'appelant (pont EDT/diary) de savoir
		// PRÉCISÉMENT quelles ressources demandées ont vraiment été réservées, en comparant à la
		// liste demandée (une ressource absente de la réponse = bloquée par le contrôle de capacité).
		// booking_reason inclus : repris par le pont RBS->calendar (BookingController
		// ::notifyStructureCalendarIfValidated) pour titrer l'événement créé dans l'agenda
		// d'établissement avec le motif réel plutôt que seulement le nom de la ressource.
		query.append(" RETURNING id, resource_id, quantity, status, booking_reason, to_char(start_date, '").append(DATE_FORMAT)
				.append("') AS start_date, to_char(end_date, '").append(DATE_FORMAT).append("') AS end_date");

		return new JsonObject().put("query", query).put("values", values);
	}

	/**
	 * Refuse automatiquement toute demande encore en attente (CREATED, jamais VALIDATED — écraser
	 * une réservation déjà confirmée reste réservé à processBooking) qui chevauche le créneau
	 * demandé sur cette ressource, SEULEMENT si l'utilisateur courant peut lui-même valider une
	 * réservation sur cette ressource (même condition que getCreationBooking, cf.
	 * appendCanValidateCondition — sinon un simple enseignant pourrait faire refuser les demandes
	 * des autres en créant la sienne). Exécutée avant l'insert de getCreationBooking, dans la même
	 * transaction, pour que celui-ci ne soit plus bloqué par ces demandes désormais REFUSED.
	 */
	private JsonObject getRefuseConcurrentCreatedBookings(final String resourceId, final Slot slot, final UserInfos user) {
		Object rId = parseId(resourceId);
		StringBuilder query = new StringBuilder();
		JsonArray values = new JsonArray();

		// appendCanValidateCondition suppose un FROM portant les alias r (rbs.resource) et t2
		// (rbs.resource_type, joint sur r.type_id = t2.id) — d'où le FROM ci-dessous, requis par
		// la syntaxe UPDATE ... FROM de PostgreSQL pour joindre b (rbs.booking) à r/t2.
		JsonArray canValidateValues = new JsonArray();
		String canValidateCondition = appendCanValidateCondition(canValidateValues, user);

		query.append("UPDATE rbs.booking b SET status = ?, modified = NOW()")
				.append(" FROM rbs.resource AS r INNER JOIN rbs.resource_type AS t2 ON r.type_id = t2.id")
				.append(" WHERE r.id = b.resource_id AND b.resource_id = ? AND b.status = ?")
				.append(" AND b.start_date < ? AND b.end_date > ?")
				.append(" AND r.id = ? AND ").append(canValidateCondition);
		values.add(REFUSED.status()).add(rId).add(CREATED.status())
				.add(toSQLTimestamp(slot.getEndUTC()))
				.add(toSQLTimestamp(slot.getStartUTC()))
				.add(rId);
		values.addAll(canValidateValues);

		query.append(" RETURNING b.id, b.resource_id, b.owner, b.status, to_char(b.start_date, '").append(DATE_FORMAT)
				.append("') AS start_date, to_char(b.end_date, '").append(DATE_FORMAT).append("') AS end_date");
		// Vérifié en dev le 2026-09-21 : la notification BOOKING-REFUSED est bien émise vers le
		// propriétaire de la demande auto-refusée (collection timeline.entcore, pas timeline.ong).

		return new JsonObject().put("query", query).put("values", values);
	}

	/**
	 * @throws IllegalArgumentException, IndexOutOfBoundsException
	 */
	@Override
	public void createPeriodicBooking(final String resourceId, Booking booking, final UserInfos user,
			final Handler<Either<String, JsonArray>> handler) {

		SqlStatementsBuilder statementsBuilder = new SqlStatementsBuilder();
		statementsBuilder.prepared(UPSERT_USER_QUERY,
				new JsonArray().add(user.getUserId()).add(user.getUsername()));

		// Acquire lock to prevent race conditions
		statementsBuilder.raw(LOCK_BOOKING_QUERY);

		Slots slots = booking.getSlots();
		for (Slot slot : slots) {
			StringBuilder query = new StringBuilder();
			JsonArray values = new JsonArray();

			Object rId = parseId(resourceId);
			final long endDate = booking.getPeriodicEndDateAsUTCSeconds();
			final int occurrences = booking.getOccurrences(0);

			// Compute all occurrences (first slot + subsequent)
			List<Slot> allChildSlots = new ArrayList<>();
			allChildSlots.add(slot);
			for (Slot childSlot : new SlotIterable(booking, slot)) {
				allChildSlots.add(childSlot);
			}
			final long lastSlotEndDate = allChildSlots.stream()
					.mapToLong(Slot::getEndUTC)
					.max()
					.orElse(slot.getEndUTC());

			// slot_conflicts: capacity check across all occurrences
			query.append("WITH slot_conflicts AS (")
					.append(" SELECT 1 FROM (VALUES ");
			boolean firstItem = true;
			for (Slot childSlot : allChildSlots) {
				if (!firstItem) query.append(", ");
				query.append("(?::timestamp, ?::timestamp)");
				values.add(toSQLTimestamp(childSlot.getStartUTC()))
						.add(toSQLTimestamp(childSlot.getEndUTC()));
				firstItem = false;
			}
			query.append(") AS s(rstart, rend)")
					.append(" WHERE (")
					.append("  SELECT COALESCE(SUM(")
					.append("   CASE WHEN (b.is_periodic IS NOT TRUE OR b.parent_booking_id IS NOT NULL)")
					.append("   THEN COALESCE(b.quantity, 0) ELSE 0 END), 0)")
					.append("  FROM rbs.booking b")
					.append("  WHERE b.resource_id = ?")
					.append("    AND b.status IN (1, 2)")
					.append("    AND b.start_date < s.rend")
					.append("    AND b.end_date > s.rstart")
					.append("    AND (b.is_periodic IS NOT TRUE OR b.parent_booking_id IS NOT NULL)")
					.append(" ) + ? > (SELECT r.quantity FROM rbs.resource r WHERE r.id = ?)")
					.append(" LIMIT 1),");
			values.add(rId)
					.add(booking.getBookingQuantity())
					.add(rId);

			// parent_booking: insert parent if no conflict
			query.append(" parent_booking AS (")
					.append(" INSERT INTO rbs.booking (resource_id, owner, booking_reason, quantity, start_date, end_date,")
					.append(" is_periodic, periodicity, occurrences, days)")
					.append(" SELECT ?, ?, ?, ?, ?, ?, true, ?, ?,")
					.append(" B'").append(booking.getSelectedDaysBitString()).append("'")
					.append(" WHERE NOT EXISTS (SELECT 1 FROM slot_conflicts)")
					.append(" RETURNING id)");
			values.add(rId)
					.add(user.getUserId())
					.add(booking.getBookingReason())
					.add(booking.getBookingQuantity())
					.add(toSQLTimestamp(slot.getStartUTC()))
					.add(endDate > 0L ? toSQLTimestamp(endDate) : toSQLTimestamp(lastSlotEndDate))
					.add(booking.getPeriodicity())
					.add(occurrences != 0 ? occurrences : null);

			final JsonArray canValidateValues = new JsonArray();
			// Insert children (0 rows if conflict)
			query.append(" INSERT INTO rbs.booking")
					.append(" (resource_id, owner, booking_reason, quantity, start_date, end_date,")
					.append(" parent_booking_id, status, refusal_reason)")
					.append(" SELECT ?, ?, ?, ?, s.rstart, s.rend, pb.id,")
					.append(" (SELECT CASE WHEN (r.validation IS true) AND NOT ").append(appendCanValidateCondition(canValidateValues, user))
					.append(" THEN ? ELSE ? END")
					.append("  FROM rbs.resource AS r INNER JOIN rbs.resource_type AS t2 ON r.type_id = t2.id WHERE r.id = ?), NULL")
					.append(" FROM (VALUES ");
			values.add(rId)
					.add(user.getUserId())
					.add(booking.getBookingReason())
					.add(booking.getBookingQuantity())
					.addAll(canValidateValues)
						.add(CREATED.status()).add(VALIDATED.status()).add(rId);

			firstItem = true;
			for (Slot childSlot : allChildSlots) {
				if (!firstItem) query.append(", ");
				query.append("(?::timestamp, ?::timestamp)");
				values.add(toSQLTimestamp(childSlot.getStartUTC()))
						.add(toSQLTimestamp(childSlot.getEndUTC()));
				firstItem = false;
			}
			query.append(") AS s(rstart, rend)")
					.append(" CROSS JOIN parent_booking pb")
					.append(" RETURNING id, status, parent_booking_id");

			statementsBuilder.prepared(query.toString(), values);
		}
		// validResultHandler(2): skip UPSERT(0) and LOCK(1), return CTE result(2)
		Sql.getInstance().transaction(statementsBuilder.build(), validResultHandler(2, handler));
	}

	@Override
	public void updateBooking(final String resourceId, final Booking booking,
			final Handler<Either<String, JsonObject>> handler) {

		SqlStatementsBuilder statementsBuilder = new SqlStatementsBuilder();
		Object rId = parseId(resourceId);
		Object bId = parseId(booking.getBookingId());
		Slot slot = booking.getSlots().get(0);
		// Lock query to avoid race condition
		statementsBuilder.raw(LOCK_BOOKING_QUERY);

		JsonArray values = new JsonArray();
		StringBuilder query = new StringBuilder();
		query.append("UPDATE rbs.booking").append(" SET modified = NOW()")
				.append(", booking_reason = ?")
				.append(", quantity = ?")
				.append(", start_date = ?")
				.append(", end_date = ?" );
		values.add(booking.getBookingReason());
		values.add(booking.getBookingQuantity());
		values.add(toSQLTimestamp(slot.getStartUTC()));
		values.add(toSQLTimestamp(slot.getEndUTC()));

		// If validation is activated, the booking status is updated to "created" (the
		// booking must be validated anew).
		// Otherwise, it is updated to "validated".
		query.append(", status = (SELECT CASE ").append(" WHEN (t.validation IS true) THEN ?").append(" ELSE ?")
				.append(" END").append(" FROM rbs.resource_type AS t")
				.append(" INNER JOIN rbs.resource AS r ON r.type_id = t.id")
				.append(" INNER JOIN rbs.booking AS b on b.resource_id = r.id").append(" WHERE b.id = ?)");
		values.add(CREATED.status()).add(VALIDATED.status()).add(bId);

		// Une réservation de matériel « fille » d'une réservation de salle suit la salle : elle ne se modifie
		// pas seule (cf. docs/bundle-salle-materiel.md).
		query.append(" WHERE id = ?").append(" AND resource_id = ?").append(" AND bundle_parent_id IS NULL");
		values.add(bId).add(rId);

		// Capacity check: update only if resource has room (excluding self)
		query.append(" AND (")
				.append("  (SELECT COALESCE(r.quantity, 0) FROM rbs.resource r WHERE r.id = ?) -")
				.append("  COALESCE((")
				.append("   SELECT SUM(CASE WHEN (b.is_periodic IS NOT TRUE OR b.parent_booking_id IS NOT NULL)")
				.append("   THEN COALESCE(b.quantity, 0) ELSE 0 END)")
				.append("   FROM rbs.booking b")
				.append("   WHERE b.resource_id = ?")
				.append("     AND b.status IN (1, 2)")
				.append("     AND b.start_date < ?")
				.append("     AND b.end_date > ?")
				.append("     AND (b.is_periodic IS NOT TRUE OR b.parent_booking_id IS NOT NULL)")
				.append("     AND b.id != ?")
				.append("  ), 0)")
				.append(") >= ?")
				.append(" RETURNING *");
		values.add(rId)
				.add(rId)
				.add(toSQLTimestamp(slot.getEndUTC()))
				.add(toSQLTimestamp(slot.getStartUTC()))
				.add(bId)
				.add(booking.getBookingQuantity());

		statementsBuilder.prepared(query.toString(), values);

		// Les réservations de matériel rattachées à cette réservation de salle suivent ses horaires, son motif
		// et son statut ; si un matériel n'est plus libre sur le nouveau créneau, la garde annule tout. Placé
		// après la modification : l'index 1 lu par validUniqueResultHandler ne change pas. Sans matériel
		// rattaché, l'UPDATE ne touche aucune ligne et la garde ne lève rien.
		JsonObject children = BookingBundleSql.updateChildren(bId);
		statementsBuilder.prepared(children.getString("query"), children.getJsonArray("values"));
		statementsBuilder.raw(BookingBundleSql.guardChildrenFollowed(bId));

		// Send queries to eventbus
		Sql.getInstance().transaction(statementsBuilder.build(), validUniqueResultHandler(1, handler));
	}

	@Override
	public void updatePeriodicBooking(final String resourceId, final Booking booking, final UserInfos user,
			final Handler<Either<String, JsonArray>> handler) {

		final long endDate = booking.getPeriodicEndDateAsUTCSeconds();
		final int occurrences = booking.getOccurrences(0);
		final Slot slot = booking.getSlots().get(0);
		SqlStatementsBuilder statementsBuilder = new SqlStatementsBuilder();
		Object rId = parseId(resourceId);
		Object bId = parseId(booking.getBookingId());

		// 1. Lock query to avoid race condition
		statementsBuilder.raw(LOCK_BOOKING_QUERY);

		// Compute all occurrences (first slot + subsequent)
		List<Slot> allChildSlots = new ArrayList<>();
		allChildSlots.add(slot);
		for (Slot childSlot : new SlotIterable(booking, slot)) {
			allChildSlots.add(childSlot);
		}
		final long lastSlotEndDate = allChildSlots.stream()
				.mapToLong(Slot::getEndUTC)
				.max()
				.orElse(slot.getEndUTC());

		// Atomic CTE: conflict check → parent update → delete old children → insert new children
		StringBuilder cteQuery = new StringBuilder();
		JsonArray cteValues = new JsonArray();

		// slot_conflicts: capacity check (excludes own children being replaced)
		cteQuery.append("WITH slot_conflicts AS (")
				.append(" SELECT 1 FROM (VALUES ");
		boolean firstItem = true;
		for (Slot childSlot : allChildSlots) {
			if (!firstItem) cteQuery.append(", ");
			cteQuery.append("(?::timestamp, ?::timestamp)");
			cteValues.add(toSQLTimestamp(childSlot.getStartUTC()))
					.add(toSQLTimestamp(childSlot.getEndUTC()));
			firstItem = false;
		}
		cteQuery.append(") AS s(rstart, rend)")
				.append(" WHERE (")
				.append("  SELECT COALESCE(SUM(")
				.append("   CASE WHEN (b.is_periodic IS NOT TRUE OR b.parent_booking_id IS NOT NULL)")
				.append("   THEN COALESCE(b.quantity, 0) ELSE 0 END), 0)")
				.append("  FROM rbs.booking b")
				.append("  WHERE b.resource_id = ?")
				.append("    AND b.status IN (1, 2)")
				.append("    AND b.start_date < s.rend")
				.append("    AND b.end_date > s.rstart")
				.append("    AND (b.is_periodic IS NOT TRUE OR b.parent_booking_id IS NOT NULL)")
				.append("    AND (b.parent_booking_id IS NULL OR b.parent_booking_id != ?)")
				.append(" ) + ? > (SELECT r.quantity FROM rbs.resource r WHERE r.id = ?)")
				.append(" LIMIT 1),");
		cteValues.add(rId)
				.add(bId)
				.add(booking.getBookingQuantity())
				.add(rId);

		// parent_update: update parent if no conflict
		cteQuery.append(" parent_update AS (")
				.append(" UPDATE rbs.booking")
				.append(" SET booking_reason = ?, quantity = ?, start_date = ?, end_date = ?,");
		cteValues.add(booking.getBookingReason())
				.add(booking.getBookingQuantity())
				.add(toSQLTimestamp(slot.getStartUTC()))
				.add(endDate > 0L ? toSQLTimestamp(endDate) : toSQLTimestamp(lastSlotEndDate));

		cteQuery.append(" periodicity = ?, occurrences = ?, modified = NOW(),");
		cteValues.add(booking.getPeriodicity()).add(occurrences != 0 ? occurrences : null);

		// NB: bit string type cannot be used in a prepared statement
		cteQuery.append(" days = B'").append(booking.getSelectedDaysBitString()).append("'")
				.append(" WHERE resource_id = ? AND id = ? AND is_periodic = true")
				.append(" AND NOT EXISTS (SELECT 1 FROM slot_conflicts)")
				.append(" RETURNING id),");
		cteValues.add(rId).add(bId);

		// child_delete: remove old children if parent was updated
		cteQuery.append(" child_delete AS (")
				.append(" DELETE FROM rbs.booking")
				.append(" WHERE parent_booking_id IN (SELECT id FROM parent_update))");

		final JsonArray canValidateValues = new JsonArray();
		// Insert new children
		cteQuery.append(" INSERT INTO rbs.booking")
				.append(" (resource_id, owner, booking_reason, quantity, start_date, end_date,")
				.append(" parent_booking_id, status, refusal_reason)")
				.append(" SELECT ?, ?, ?, ?, s.rstart, s.rend, pu.id,")
				.append(" (SELECT CASE WHEN (r.validation IS true) AND NOT ").append(appendCanValidateCondition(canValidateValues, user))
				.append(" THEN ? ELSE ? END")
				.append("  FROM rbs.resource AS r INNER JOIN rbs.resource_type AS t2 ON r.type_id = t2.id WHERE r.id = ?), NULL")
				.append(" FROM (VALUES ");
		cteValues.add(rId)
				.add(user.getUserId())
				.add(booking.getBookingReason())
				.add(booking.getBookingQuantity())
				.addAll(canValidateValues)
					.add(CREATED.status()).add(VALIDATED.status()).add(rId);

		firstItem = true;
		for (Slot childSlot : allChildSlots) {
			if (!firstItem) cteQuery.append(", ");
			cteQuery.append("(?::timestamp, ?::timestamp)");
			cteValues.add(toSQLTimestamp(childSlot.getStartUTC()))
					.add(toSQLTimestamp(childSlot.getEndUTC()));
			firstItem = false;
		}
		cteQuery.append(") AS s(rstart, rend)")
				.append(" CROSS JOIN parent_update pu")
				.append(" RETURNING id, status");

		statementsBuilder.prepared(cteQuery.toString(), cteValues);

		// Send queries to event bus
		Sql.getInstance().transaction(statementsBuilder.build(), validResultHandler(1, handler));
	}

	@Override
	public void deleteFuturePeriodicBooking(String bookingId, Date startDate, Handler<Either<String, JsonArray>> handler) {
		SqlStatementsBuilder statementsBuilder = new SqlStatementsBuilder();
		Object bId = parseId(bookingId);

		// 1. Lock query to avoid race condition
		statementsBuilder.raw(LOCK_BOOKING_QUERY);
		// 2. Delete child bookings
		StringBuilder deleteQuery = new StringBuilder();
		JsonArray deleteValues = new JsonArray();
		deleteQuery.append("DELETE FROM rbs.booking")
				.append(" WHERE parent_booking_id = ?")
				.append(" AND start_date >= to_timestamp(?)");
		deleteValues.add(bId);
		deleteValues.add(startDate.getTime() / 1000);


		// 3. Update parent booking with last end date slot
		StringBuilder parentQuery = new StringBuilder();
		JsonArray parentValues = new JsonArray();
		parentQuery.append("UPDATE rbs.booking")
				.append(" SET end_date = (SELECT CASE WHEN MAX(end_date) IS NULL THEN (SELECT end_date FROM rbs.booking WHERE id = ?) ELSE MAX(end_date) END FROM rbs.booking WHERE parent_booking_id = ?)")
				.append(" , modified = NOW()")
				.append(" WHERE id = ?");
		parentValues.add(bId);
		parentValues.add(bId);
		parentValues.add(bId);
		// 4. Purge parent bookings
		StringBuilder deleteParentQuery = new StringBuilder();
		deleteParentQuery.append("DELETE FROM rbs.booking B1")
				.append(" WHERE B1.is_periodic = true")
				.append(" AND NOT EXISTS (SELECT * FROM rbs.booking B2 WHERE B2.parent_booking_id = B1.id)");

		// Add queries to SqlStatementsBuilder
		statementsBuilder.prepared(deleteQuery.toString(), deleteValues);
		statementsBuilder.prepared(parentQuery.toString(), parentValues);
		statementsBuilder.raw(deleteParentQuery.toString());

		// Send queries to event bus
		Sql.getInstance().transaction(statementsBuilder.build(), validResultHandler(2, handler));
	}

	@Override
	public void getBookingsForExport(final ExportRequest exportRequest, final Handler<Either<String, List<ExportBooking>>> handler) {
		final String startDate = exportRequest.getStartDate();
		final String endDate = exportRequest.getEndDate();
		final UserInfos user = exportRequest.getUserInfos();
		final List<String> groupsAndUserIds = getUserIdAndGroupIds(user);

		StringBuilder query = new StringBuilder();
		JsonArray values = new JsonArray();

		// find all booking without periodic booking parents
		query.append("SELECT b.").append(ExportBooking.BOOKING_ID);
		query.append(", b.").append(ExportBooking.BOOKING_OWNER_ID);
		query.append(", b.").append(ExportBooking.BOOKING_START_DATE);
		query.append(", b.").append(ExportBooking.BOOKING_END_DATE);
		query.append(", b.").append(ExportBooking.BOOKING_REASON);
		query.append(", b.").append(ExportBooking.BOOKING_MODERATOR_ID);
		query.append(", b.").append(ExportBooking.RESOURCE_ID);
		query.append(", b.").append(ExportBooking.QUANTITY);
		query.append(", t.").append(ExportBooking.SCHOOL_ID);
		query.append(", t.id AS ").append(ExportBooking.RESOURCE_TYPE_ID);
		query.append(", t.color AS ").append(ExportBooking.RESOURCE_TYPE_COLOR);
		query.append(", r.name AS ").append(ExportBooking.RESOURCE_NAME);
		query.append(", r.color AS ").append(ExportBooking.RESOURCE_COLOR);
		query.append(", u.username AS ").append(ExportBooking.BOOKING_OWNER_NAME);
		query.append(", m.username AS ").append(ExportBooking.BOOKING_MODERATOR_NAME);
		query.append(" FROM rbs.booking AS b")
				.append(" LEFT JOIN rbs.resource AS r ON r.id = b.resource_id")
				.append(" LEFT JOIN rbs.resource_type AS t ON r.type_id = t.id")
				.append(" LEFT JOIN rbs.resource_type_shares AS rs ON rs.resource_id = r.type_id")
				.append(" LEFT JOIN rbs.users AS u ON u.id = b.owner")
				.append(" LEFT JOIN rbs.users AS m on b.moderator_id = m.id")
				.append(" WHERE b.status = ?") // only validated
				.append(" AND ((b.is_periodic=FALSE AND b.start_date::date >= ?::date AND b.end_date::date < (?::date + interval '1 day')) ")
				.append(" OR (b.occurrences IS NULL AND b.start_date::date >= ?::date AND b.end_date::date < (?::date + interval '1 day'))")
				// this part is for reservations across 2 weeks
				.append(" OR (b.is_periodic=FALSE AND b.start_date::date <= ?::date AND b.end_date::date > (?::date + interval '1 day'))")
				.append(" OR (b.is_periodic=FALSE AND b.start_date::date >= ?::date AND b.start_date::date < ?::date)")
				.append(" OR (b.is_periodic=FALSE AND b.end_date::date >= (?::date + interval '1 day') AND b.end_date::date < (?::date + interval '1 day')))")
				.append(" AND (rs.member_id IN ")
				//
				.append(Sql.listPrepared(groupsAndUserIds.toArray()))
				.append(" OR t.owner = ?");
		values.add(VALIDATED.status());
		values.add(startDate);
		values.add(endDate);
		values.add(startDate);
		values.add(endDate);
		values.add(startDate);
		values.add(endDate);
		values.add(startDate);
		values.add(endDate);
		values.add(startDate);
		values.add(endDate);

		for (String groupOruser : groupsAndUserIds) {
			values.add(groupOruser);
		}
		values.add(user.getUserId());

		// A local administrator of a given school can see all resources of the school's types, even if he is not owner or manager of these types or resources
		List<String> scope = getLocalAdminScope(user);
		if (scope != null && !scope.isEmpty()) {
			query.append(" OR t.school_id IN ").append(Sql.listPrepared(scope.toArray()));
			for (String schoolId : scope) {
				values.add(schoolId);
			}
		}

		// Add user restriction on resources if any
		final List<Long> resourceIds = exportRequest.getResourceIds();
		if (!resourceIds.isEmpty()) {
			query.append(") AND (r.id IN ")
					.append(Sql.listPrepared(resourceIds.toArray()));
			for (Long resourceId : resourceIds) {
				values.add(resourceId);
			}
		}

		query.append(") GROUP BY t.id, b.id, r.id, u.username, m.username ORDER BY b.start_date, b.end_date");

		Sql.getInstance().prepared(query.toString(), values, event -> {
			final Either<String, JsonArray> ei = validResult(event);
			if (ei.isRight()) {
				final List<ExportBooking> exportBookings = new ArrayList<>();
				final JsonArray jsonBookingResult = ei.right().getValue();
				for (final Object o : jsonBookingResult) {
					if (!(o instanceof JsonObject)) {
						continue;
					} else {
						// keep-it without understanding business rule here...
						final JsonObject jo = (JsonObject) o;
						Number parentBookingId = jo.getInteger("parent_booking_id");
						if (parentBookingId != null) {
							exportBookings.add(new ExportBooking(jo));
						} else if (jo.getInteger("occurrences") == null) {
							if (isSearchOverlapBookingDates(jo, startDate, endDate)) {
								exportBookings.add(new ExportBooking(jo));
							}
						} else {
							exportBookings.add(new ExportBooking(jo));
						}
					}
				}
				handler.handle(new Right<>(exportBookings));
			} else {
				String value = ei.left().getValue();
				handler.handle(new Either.Left<>(value));
			}
		});
	}

	private boolean searchDatesOverlapBookingDates(Date searchStartDate, Date searchEndDate, Date bookingStartDate, Date bookingEndDate) {
		return DateUtils.isBetween(searchStartDate, bookingStartDate, bookingEndDate) ||
				DateUtils.isBetween(searchEndDate, bookingStartDate, bookingEndDate) ||
				(DateUtils.isBetween(bookingStartDate, searchStartDate, searchEndDate) &&
						DateUtils.isBetween(bookingEndDate, searchStartDate, searchEndDate));
	}


	@Override
	public void processBooking(final String resourceId, final String bookingId, final int newStatus,
			final JsonObject data, final UserInfos user, final Handler<Either<String, JsonArray>> handler) {

		SqlStatementsBuilder statementsBuilder = new SqlStatementsBuilder();
		Object rId = parseId(resourceId);
		Object bId = parseId(bookingId);

		// 1. Upsert current user
		statementsBuilder.prepared(UPSERT_USER_QUERY, new JsonArray().add(user.getUserId()).add(user.getUsername()));

		// 2. Lock query to avoid race condition
		statementsBuilder.raw(LOCK_BOOKING_QUERY);

		// 3. Query to validate or refuse booking
		StringBuilder sb = new StringBuilder();
		JsonArray processValues = new JsonArray();
		for (String attr : data.fieldNames()) {
			sb.append(attr).append(" = ?, ");
			processValues.add(data.getValue(attr));
		}

		StringBuilder processQuery = new StringBuilder();
		// Le matériel réservé avec une salle (bundle_parent_id) suit la décision prise sur la salle : il ne se
		// valide ni ne se refuse seul (cf. docs/bundle-salle-materiel.md).
		processQuery.append("UPDATE rbs.booking").append(" SET ").append(sb).append("modified = NOW() ")
				.append("WHERE id = ?").append(" AND resource_id = ? AND bundle_parent_id IS NULL ");
		processValues.add(bId).add(rId);

		// Availability check: only when validating — prevent approving a conflicting booking
		if (newStatus == VALIDATED.status()) {
			processQuery.append(" AND (")
					.append("  SELECT COALESCE(r.quantity, 0) - COALESCE(SUM(")
					.append("   CASE WHEN (b2.is_periodic IS NOT TRUE OR b2.parent_booking_id IS NOT NULL)")
					.append("   THEN COALESCE(b2.quantity, 0) ELSE 0 END), 0)")
					.append("  FROM rbs.resource r")
					.append("  LEFT JOIN rbs.booking b2 ON b2.resource_id = r.id")
					.append("    AND b2.id != ?")
					.append("    AND b2.status = 2")
					.append("    AND b2.start_date < (SELECT b3.end_date FROM rbs.booking b3 WHERE b3.id = ?)")
					.append("    AND b2.end_date > (SELECT b3.start_date FROM rbs.booking b3 WHERE b3.id = ?)")
					.append("    AND (b2.is_periodic IS NOT TRUE OR b2.parent_booking_id IS NOT NULL)")
				.append("  WHERE r.id = ?")
				.append("  GROUP BY r.id, r.quantity")
				.append(") >= (SELECT b4.quantity FROM rbs.booking b4 WHERE b4.id = ?)");
			processValues.add(bId).add(bId).add(bId).add(rId).add(bId);
		}

		// booking_reason inclus pour la même raison que createBooking (cf. commentaire là-bas).
		StringBuilder returningClause = new StringBuilder(" RETURNING id, status, owner, booking_reason, ")
				.append(" to_char(start_date AT TIME ZONE 'UTC' AT TIME ZONE 'EUROPE/PARIS', '").append(DATE_FORMAT).append("') AS start_date,")
				.append(" to_char(end_date AT TIME ZONE 'UTC' AT TIME ZONE 'EUROPE/PARIS', '").append(DATE_FORMAT).append("') AS end_date");

		processQuery.append(returningClause);
		statementsBuilder.prepared(processQuery.toString(), processValues);

		// 4. Valider une réservation refuse automatiquement les autres demandes encore en attente
		// (CREATED) qui chevauchent le même créneau sur la même ressource — mécanisme de priorité
		// (ex. la direction valide sa propre demande, les demandes concurrentes des enseignants
		// tombent). Le contrôleur (BookingController::processBooking) attend déjà ce 4e statement
		// pour notifier ces réservations ("concurrentBookings", results.size() >= 4) — jamais
		// implémenté côté service jusqu'ici. Uniquement quand on VALIDE (pas quand on refuse/
		// suspend une réservation, qui ne doit rien changer d'autre).
		if (newStatus == VALIDATED.status()) {
			StringBuilder concurrentQuery = new StringBuilder();
			JsonArray concurrentValues = new JsonArray();
			concurrentQuery.append("UPDATE rbs.booking b2 SET status = ?, modified = NOW() ")
					.append("WHERE b2.resource_id = ? AND b2.id <> ? AND b2.status = ? ")
					.append("AND b2.start_date < (SELECT end_date FROM rbs.booking WHERE id = ?) ")
					.append("AND b2.end_date > (SELECT start_date FROM rbs.booking WHERE id = ?) ")
					.append(returningClause.toString().replace("start_date AT TIME ZONE", "b2.start_date AT TIME ZONE")
							.replace("end_date AT TIME ZONE", "b2.end_date AT TIME ZONE"));
			concurrentValues.add(REFUSED.status()).add(rId).add(bId).add(CREATED.status()).add(bId).add(bId);
			statementsBuilder.prepared(concurrentQuery.toString(), concurrentValues);
		}

		// 5. Le statut décidé pour la salle est reporté sur son matériel réservé avec elle (ex. salle refusée :
		// les vidéoprojecteurs sont libérés). Dernier statement : le contrôleur lit les index 2 (réservation)
		// et 3 (réservations concurrentes) ; ce statement n'a pas de RETURNING donc ne produit aucune ligne.
		JsonObject cascade = BookingBundleSql.cascadeStatus(bId, newStatus, user.getUserId());
		statementsBuilder.prepared(cascade.getString("query"), cascade.getJsonArray("values"));

		// Send queries to event bus
		Sql.getInstance().transaction(statementsBuilder.build(), validResultsHandler(handler));
	}

	@Override
	public void listUserBookings(final UserInfos user, final Handler<Either<String, JsonArray>> handler) {
		StringBuilder query = new StringBuilder();
		query.append("SELECT b.*, u.username AS owner_name, m.username AS moderator_name")
				.append(" FROM rbs.booking AS b").append(" INNER JOIN rbs.users AS u ON b.owner = u.id")
				.append(" LEFT JOIN rbs.users AS m on b.moderator_id = m.id").append(" WHERE b.owner = ?")
				.append(" ORDER BY b.start_date, b.end_date");

		JsonArray values = new JsonArray().add(user.getUserId());

		Sql.getInstance().prepared(query.toString(), values, validResultHandler(handler));
	}

	@Override
	public void listAllBookings(final UserInfos user, final List<String> groupsAndUserIds,
			final Handler<Either<String, JsonArray>> handler) {
		StringBuilder query = new StringBuilder();
		JsonArray values = new JsonArray();

		query.append("SELECT b.*, u.username AS owner_name, m.username AS moderator_name")
				.append(" FROM rbs.booking AS b").append(" LEFT JOIN rbs.resource AS r ON r.id = b.resource_id")
				.append(" LEFT JOIN rbs.resource_type AS t ON r.type_id = t.id")
				.append(" LEFT JOIN rbs.resource_type_shares AS rs ON rs.resource_id = r.type_id")
				.append(" LEFT JOIN rbs.users AS u ON u.id = b.owner")
				.append(" LEFT JOIN rbs.users AS m on b.moderator_id = m.id").append(" WHERE rs.member_id IN ")
				.append(Sql.listPrepared(groupsAndUserIds.toArray())).append(" OR t.owner = ?");
		for (String groupOruser : groupsAndUserIds) {
			values.add(groupOruser);
		}
		values.add(user.getUserId());

		// A local administrator of a given school can see all resources of the school's
		// types, even if he is not owner or manager of these types or resources
		List<String> scope = getLocalAdminScope(user);
		if (scope != null && !scope.isEmpty()) {
			query.append(" OR t.school_id IN ").append(Sql.listPrepared(scope.toArray()));
			for (String schoolId : scope) {
				values.add(schoolId);
			}
		}

		query.append(" GROUP BY b.id, u.username, m.username ORDER BY b.start_date, b.end_date");

		Sql.getInstance().prepared(query.toString(), values, validResultHandler(handler));
	}

	private String listBaseQuery(boolean withShares, String afterWhere){
		final StringBuilder baseQuery = new StringBuilder();
		baseQuery.append("SELECT b.*, u.username AS owner_name, m.username AS moderator_name FROM rbs.booking AS b ")
				.append(" LEFT JOIN rbs.resource AS r ON r.id = b.resource_id ")
				.append(" LEFT JOIN rbs.resource_type AS t ON r.type_id = t.id ")
				.append(withShares ? " LEFT JOIN rbs.resource_type_shares AS rs ON rs.resource_id = r.type_id " : "")
				.append(" LEFT JOIN rbs.users AS u ON u.id = b.owner ")
				.append(" LEFT JOIN rbs.users AS m on b.moderator_id = m.id ")
				.append(" WHERE ((b.is_periodic=FALSE AND b.start_date::date >= ?::date AND b.end_date::date < ?::date) ")
				.append(" OR (b.occurrences IS NULL AND b.start_date::date >= ?::date AND b.end_date::date < ?::date) ")
				// this part is for reservations across 2 weeks
				.append(" OR (b.is_periodic=FALSE AND b.start_date::date <= ?::date AND b.end_date::date > ?::date) ")
				.append(" OR (b.is_periodic=FALSE AND b.start_date::date >= ?::date AND b.start_date::date < ?::date) ")
				.append(" OR (b.is_periodic=FALSE AND b.end_date::date >= ?::date AND b.end_date::date < ?::date)) ")
				.append(afterWhere)
				.append(" GROUP BY b.id, u.username, m.username ");
		return baseQuery.toString();
	}

	@Override
	public void listAllBookingsByDates(final UserInfos user, final List<String> groupsAndUserIds,
			final String startDate, final String endDate, final Handler<Either<String, JsonArray>> handler) {
		//=== base values
		final JsonArray baseValue = new JsonArray();
		baseValue.add(startDate);
		baseValue.add(endDate);
		baseValue.add(startDate);
		baseValue.add(endDate);
		baseValue.add(startDate);
		baseValue.add(endDate);
		baseValue.add(startDate);
		baseValue.add(endDate);
		baseValue.add(startDate);
		baseValue.add(endDate);
		// A local administrator of a given school can see all resources of the school's
		// types, even if he is not owner or manager of these types or resources
		final List<String> scope = getLocalAdminScope(user);
		final boolean isLocalAdmin = scope != null && !scope.isEmpty();
		//===query find all booking without periodic booking
		final StringBuilder query = new StringBuilder();
		query.append("SELECT * FROM ( ");
		query.append(listBaseQuery(true, " AND rs.member_id IN " + Sql.listPrepared(groupsAndUserIds.toArray())));
		query.append(" UNION ").append(listBaseQuery(false, " AND t.owner = ? "));
		if(isLocalAdmin){
			query.append(" UNION ").append(listBaseQuery(false," AND t.school_id IN " + Sql.listPrepared(scope.toArray())));
		}
		query.append(" ) AS tmp ORDER BY tmp.start_date, tmp.end_date ");
		//===values
		final JsonArray values = new JsonArray();
		// by member
		values.addAll(baseValue);
		for (String groupOruser : groupsAndUserIds) {
			values.add(groupOruser);
		}
		// by owner
		values.addAll(baseValue).add(user.getUserId());
		// by school
		if (isLocalAdmin) {
			values.addAll(baseValue);
			for (String schoolId : scope) {
				values.add(schoolId);
			}
		}

		Sql.getInstance().prepared(query.toString(), values, new Handler<Message<JsonObject>>() {
			@Override
			public void handle(Message<JsonObject> event) {
				final Either<String, JsonArray> ei = validResult(event);
				if (ei.isRight()) {
					final Set<Number> setIdsPeriodicBooking = new HashSet<Number>();
					final JsonArray jsonBookingResult = ei.right().getValue();
					final JsonArray jsonAllBookingResult = new JsonArray();
					for (final Object o : jsonBookingResult) {
						if (!(o instanceof JsonObject)) {
							continue;
						} else {
							final JsonObject jo = (JsonObject) o;
							if (jo.getLong("parent_booking_id") != null) {
								setIdsPeriodicBooking.add(jo.getLong("parent_booking_id"));
								jsonAllBookingResult.add(jo);
							} else if (jo.getValue("occurrences") == null) {
								try {
									final Date currentStartDate = DateUtils
											.parseTimestampWithoutTimezone(jo.getString("start_date"));
									final Date currentEndDate = DateUtils
											.parseTimestampWithoutTimezone(jo.getString("end_date"));
									final List<String> startSearched = StringUtils.split(startDate, "-");
									final Date dateStartSearched = DateUtils.create(
											Integer.parseInt(startSearched.get(0)),
											Integer.parseInt(startSearched.get(1)) - 1,
											Integer.parseInt(startSearched.get(2)));
									final List<String> endSearched = StringUtils.split(endDate, "-");
									final Date dateEndSearched = DateUtils.create(Integer.parseInt(endSearched.get(0)),
											Integer.parseInt(endSearched.get(1)) - 1,
											Integer.parseInt(endSearched.get(2)));
									if (DateUtils.isBetween(dateStartSearched, currentStartDate, currentEndDate)
											|| DateUtils.isBetween(dateEndSearched, currentStartDate, currentEndDate)
											|| (DateUtils.isBetween(currentStartDate, dateStartSearched,
													dateEndSearched)
													&& DateUtils.isBetween(currentEndDate, dateStartSearched,
															dateEndSearched))) {
										jsonAllBookingResult.add(jo);
									}
								} catch (ParseException e) {
									log.error("Can't parse date form RBS DB", e);
								}
							} else {
								jsonAllBookingResult.add(jo);
							}
						}
					}
					if (!setIdsPeriodicBooking.isEmpty()) {
						// find periodicBooking according to ids of sons
						final StringBuilder queryPeriodicBooking = new StringBuilder();
						queryPeriodicBooking
								.append("SELECT b.*, u.username AS owner_name, m.username AS moderator_name")
								.append(" FROM rbs.booking AS b").append(" LEFT JOIN rbs.users AS u ON u.id = b.owner")
								.append(" LEFT JOIN rbs.users AS m on b.moderator_id = m.id").append(" WHERE b.id IN ")
								.append(Sql.listPrepared(setIdsPeriodicBooking.toArray()));
						final JsonArray values = new JsonArray(
								new ArrayList<>(setIdsPeriodicBooking));

						Sql.getInstance().prepared(queryPeriodicBooking.toString(), values,
								event1 -> {
									final Either<String, JsonArray> ei1 = validResult(event1);
									if (ei1.isRight()) {
										final JsonArray jsonBookingPeriodicResult = ei1.right().getValue();

										if (jsonBookingPeriodicResult.size() != 0) {
											for (final Object o : jsonBookingPeriodicResult) {
												jsonAllBookingResult.add(o);
											}
										}
										handler.handle(new Right<>(jsonAllBookingResult));
									} else {
										handler.handle(ei1);
									}
								});
					} else {
						handler.handle(ei);
					}
				} else {
					handler.handle(ei);
				}
			}
		});
	}

	private boolean isSearchOverlapBookingDates(JsonObject booking, String startDate, String endDate) {
		boolean overlapBookingDates = false;
		try {
			final Date currentStartDate = DateUtils.parseTimestampWithoutTimezone(booking.getString("start_date"));
			final Date currentEndDate = DateUtils.parseTimestampWithoutTimezone(booking.getString("end_date"));
			final List<String> startSearched = StringUtils.split(startDate, "-");
			final Date dateStartSearched = DateUtils.create(Integer.parseInt(startSearched.get(0)),
					Integer.parseInt(startSearched.get(1)) - 1, Integer.parseInt(startSearched.get(2)));
			final List<String> endSearched = StringUtils.split(endDate, "-");
			final Date dateEndSearched = DateUtils.create(Integer.parseInt(endSearched.get(0)),
					Integer.parseInt(endSearched.get(1)) - 1, Integer.parseInt(endSearched.get(2)) + 1);
			overlapBookingDates = searchDatesOverlapBookingDates(dateStartSearched, dateEndSearched, currentStartDate, currentEndDate);

		} catch (ParseException e) {
			log.error("Can't parse date form RBS DB", e);
		}
		return overlapBookingDates;
	}

	@Override
	public void listFullSlotsBooking(final String bookingId, final Handler<Either<String, JsonArray>> handler) {
		StringBuilder query = new StringBuilder();
		JsonArray values = new JsonArray();

		// find all booking without periodic booking
		query.append("SELECT b.*, u.username AS owner_name, m.username AS moderator_name")
				.append(" FROM rbs.booking AS b").append(" LEFT JOIN rbs.users AS u ON u.id = b.owner")
				.append(" LEFT JOIN rbs.users AS m on b.moderator_id = m.id").append(" WHERE b.parent_booking_id=?");
		values.add(parseId(bookingId));

		query.append(" ORDER BY b.start_date, b.end_date");

		Sql.getInstance().prepared(query.toString(), values, validResultHandler(handler));
	}

	@Override
	public void listBookingsByResource(final String resourceId, final Handler<Either<String, JsonArray>> handler) {
		listBookingsByResource(resourceId, null, null, handler);
	}

	@Override
	public void listBookingsByResource(final String resourceId, final String startAt, final String endAt,
			final Handler<Either<String, JsonArray>> handler) {
		StringBuilder query = new StringBuilder();
		JsonArray values = new JsonArray();

		query.append("SELECT b.*, u.username AS owner_name, m.username AS moderator_name")
				.append(" FROM rbs.booking AS b").append(" INNER JOIN rbs.users AS u ON b.owner = u.id")
				.append(" LEFT JOIN rbs.users AS m on b.moderator_id = m.id").append(" WHERE b.resource_id = ?");
		values.add(parseId(resourceId));

		// Filtre optionnel par période (vue de disponibilité, cf. BookingController) : chevauchement
		// classique, mêmes bornes que getCreationBooking (start < fin demandée ET end > début demandé).
		// Bornes reçues en heure de Paris, réservations stockées en UTC : conversion avant comparaison.
		// Ex. 16:15-17:00 le 16/11 (hiver) → 15:15-16:00 UTC ; sans elle, la salle paraissait libre.
		if (!StringUtils.isEmpty(startAt) && !StringUtils.isEmpty(endAt)) {
			query.append(" AND b.start_date < (?::timestamp AT TIME ZONE 'Europe/Paris' AT TIME ZONE 'UTC')")
					.append(" AND b.end_date > (?::timestamp AT TIME ZONE 'Europe/Paris' AT TIME ZONE 'UTC')");
			values.add(endAt).add(startAt);
		}

		query.append(" ORDER BY b.start_date, b.end_date");

		Sql.getInstance().prepared(query.toString(), values, validResultHandler(handler));
	}

	/**
	 * Réservation qui occupe vraiment la ressource, même règle que le conflit de création
	 * (getCreationBooking) : non refusée, et pas la réservation « mère » d'une série périodique.
	 */
	private static final String BLOCKING_BOOKING = " AND b.status <> ? AND NOT (b.is_periodic = true AND b.parent_booking_id IS NULL)";

	@Override
	public void listBlockingBookings(final List<Integer> resourceIds, final String startAt, final String endAt,
			final Handler<Either<String, JsonArray>> handler) {
		if (resourceIds == null || resourceIds.isEmpty()) {
			handler.handle(new Either.Right<>(new JsonArray()));
			return;
		}
		// Bornes en heure de Paris (comme booking-conflicts), réservations stockées en UTC ; début et
		// fin renvoyés en heure de Paris pour que l'appelant reconnaisse ses propres réservations.
		// Ex. ressources [12, 15], lundi 16/11 10:00-11:00 →
		// [{id: 4093, resource_id: 12, start_local: "2026-11-16T10:00:00", end_local: "2026-11-16T11:00:00"}].
		String query = "SELECT b.id, b.resource_id"
				+ ", to_char(b.start_date AT TIME ZONE 'UTC' AT TIME ZONE 'Europe/Paris', 'YYYY-MM-DD\"T\"HH24:MI:SS') AS start_local"
				+ ", to_char(b.end_date AT TIME ZONE 'UTC' AT TIME ZONE 'Europe/Paris', 'YYYY-MM-DD\"T\"HH24:MI:SS') AS end_local"
				+ " FROM rbs.booking AS b"
				+ " WHERE b.resource_id IN " + Sql.listPrepared(resourceIds.toArray())
				+ " AND b.start_date < (?::timestamp AT TIME ZONE 'Europe/Paris' AT TIME ZONE 'UTC')"
				+ " AND b.end_date > (?::timestamp AT TIME ZONE 'Europe/Paris' AT TIME ZONE 'UTC')"
				+ BLOCKING_BOOKING;
		JsonArray values = new JsonArray();
		resourceIds.forEach(values::add);
		values.add(endAt).add(startAt).add(REFUSED.status());
		Sql.getInstance().prepared(query, values, validResultHandler(handler));
	}

	@Override
	public void listUnprocessedBookings(final List<String> groupsAndUserIds, final UserInfos user,
			final Handler<Either<String, JsonArray>> handler) {

		// Query
		StringBuilder query = new StringBuilder();
		JsonArray values = new JsonArray();

		query.append("SELECT DISTINCT b.*, u.username AS owner_name").append(" FROM rbs.booking AS b")
				.append(" INNER JOIN rbs.users AS u ON b.owner = u.id")
				.append(" INNER JOIN rbs.resource AS r ON b.resource_id = r.id")
				.append(" INNER JOIN rbs.resource_type AS t ON t.id = r.type_id")
				.append(" LEFT JOIN rbs.resource_type_shares AS ts ON t.id = ts.resource_id")
				.append(" LEFT JOIN rbs.resource_shares AS rs ON r.id = rs.resource_id");

		// Get child bookings with status "created" and parent bookings that have at
		// least one child booking with status "created"
		query.append(" WHERE (b.status = ?").append(" OR (b.is_periodic = ? AND EXISTS(")
				.append(" SELECT 1 FROM rbs.booking AS c").append(" WHERE c.parent_booking_id = b.id")
				.append(" AND c.status = ?)))");
		values.add(CREATED.status()).add(true).add(CREATED.status());

		// Restrict results to bookings visible by current user
		query.append(" AND (ts.member_id IN ").append(Sql.listPrepared(groupsAndUserIds.toArray()));
		for (String groupOruser : groupsAndUserIds) {
			values.add(groupOruser);
		}

		query.append(" OR rs.member_id IN ").append(Sql.listPrepared(groupsAndUserIds.toArray()));
		for (String groupOruser : groupsAndUserIds) {
			values.add(groupOruser);
		}

		query.append(" OR t.owner = ?");
		values.add(user.getUserId());

		query.append(" OR r.owner = ?)");
		values.add(user.getUserId());

		query.append(" ORDER BY b.start_date, b.end_date;");

		// Send query to event bus
		Sql.getInstance().prepared(query.toString(), values, validResultHandler(handler));
	}

	/**
	 * Get ids of groups and users that are moderators. user.getUserId() is
	 * excluded, because the booking owner does not need to be notified.
	 */
	@Override
	public void getModeratorsIds(final String bookingId, final UserInfos user,
			final Handler<Either<String, JsonArray>> handler) {

		StringBuilder query = new StringBuilder();
		JsonArray values = new JsonArray();
		Object bId = parseId(bookingId);

		// Resource owner is a moderator
		query.append("SELECT DISTINCT m.user_id, m.group_id FROM rbs.booking AS b")
				.append(" INNER JOIN rbs.resource AS r on r.id = b.resource_id")
				.append(" INNER JOIN rbs.members AS m on r.owner = m.id").append(" WHERE b.id = ? AND r.owner != ?");
		values.add(bId).add(user.getUserId());

		// Type owner is a moderator
		query.append(" UNION").append(" SELECT DISTINCT m.user_id, m.group_id FROM rbs.booking AS b")
				.append(" INNER JOIN rbs.resource AS r on r.id = b.resource_id")
				.append(" INNER JOIN rbs.resource_type AS t on t.id = r.type_id")
				.append(" INNER JOIN rbs.members AS m on t.owner = m.id ").append(" WHERE b.id = ? AND t.owner != ?");
		values.add(bId).add(user.getUserId());

		// Users with resource right "processBooking" are moderators
		query.append(" UNION").append(" SELECT DISTINCT m.user_id, m.group_id FROM rbs.booking AS b")
				.append(" INNER JOIN rbs.resource AS r on r.id = b.resource_id")
				.append(" INNER JOIN rbs.resource_shares AS rs ON r.id = rs.resource_id")
				.append(" INNER JOIN rbs.members AS m on rs.member_id = m.id")
				.append(" WHERE b.id = ? AND rs.member_id != ?")
				.append(" AND rs.action = 'net-atos-entng-rbs-controllers-BookingController|processBooking'");
		values.add(bId).add(user.getUserId());

		query.append(" UNION").append(" SELECT DISTINCT m.user_id, m.group_id FROM rbs.booking AS b")
				.append(" INNER JOIN rbs.resource AS r on r.id = b.resource_id")
				.append(" INNER JOIN rbs.resource_type AS t on t.id = r.type_id")
				.append(" INNER JOIN rbs.resource_type_shares AS ts ON t.id = ts.resource_id")
				.append(" INNER JOIN rbs.members AS m on ts.member_id = m.id")
				.append(" WHERE b.id = ? AND ts.member_id != ?")
				.append(" AND ts.action = 'net-atos-entng-rbs-controllers-BookingController|processBooking'");
		values.add(bId).add(user.getUserId());

		Sql.getInstance().prepared(query.toString(), values, validResultHandler(handler));
	}

	@Override
	public void getResourceName(final String bookingId, final Handler<Either<String, JsonObject>> handler) {
		this.getResourceName(bookingId, handler, false);
	}

	@Override
	public void getBookingWithResourceName(final String bookingId, final Handler<Either<String, JsonObject>> handler) {
		this.getResourceName(bookingId, handler, true);
	}

	private void getResourceName(final String bookingId, final Handler<Either<String, JsonObject>> handler,
			boolean withBooking) {
		StringBuilder query = new StringBuilder("SELECT r.name AS resource_name, t.school_id AS structure_id");
		if (withBooking) {
			query.append(", b.owner, b.is_periodic,").append("to_char(b.start_date, '").append(DATE_FORMAT)
					.append("') as start_date,").append("to_char(b.end_date, '").append(DATE_FORMAT)
					.append("') as end_date").append(", b.parent_booking_id");
		}
		query.append(" FROM rbs.resource AS r").append(" INNER JOIN rbs.booking AS b on r.id = b.resource_id")
				.append(" INNER JOIN rbs.resource_type AS t on r.type_id = t.id")
				.append(" WHERE b.id = ?");

		Sql.getInstance().prepared(query.toString(),
				new JsonArray().add(parseId(bookingId)),
				validUniqueResultHandler(handler));
	}

	@Override
	public void getParentBooking(final String bookingId, final Handler<Either<String, JsonObject>> handler) {
		StringBuilder query = new StringBuilder();

		query.append("SELECT DISTINCT p.id, r.name as resource_name, ").append("to_char(p.start_date, '")
				.append(DATE_FORMAT).append("') as start_date,").append("to_char(p.end_date, '").append(DATE_FORMAT)
				.append("') as end_date").append(" FROM rbs.booking AS b")
				.append(" INNER JOIN rbs.booking AS p ON b.parent_booking_id = p.id")
				.append(" INNER JOIN rbs.resource AS r ON b.resource_id = r.id").append(" WHERE b.id = ?");

		Sql.getInstance().prepared(query.toString(),
				new JsonArray().add(parseId(bookingId)),
				validUniqueResultHandler(handler));
	}

	public void getBooking(final String bookingId, final Handler<Either<String, JsonObject>> handler) {
		this.retrieve(bookingId, handler);
	}

	public Future<JsonObject> getBooking(final String bookingId) {
		Promise<JsonObject> promise = Promise.promise();
		retrieve(bookingId, FutureHelper.handlerJsonObject(promise));
		return promise.future();
	}

	public Future<JsonObject> deleteBooking(String id, UserInfos user) {
		Promise<JsonObject> promise = Promise.promise();
		delete(id, user, FutureHelper.handlerJsonObject(promise));
		return promise.future();
	}

	/**
	 * Iterates through an array of bookings to save them
	 * The index of the resource ids must be the same as the corresponding booking
	 * @param bookingIds {@link List<Integer>} the array of resource ids
	 * @param user {@link UserInfos} the user
	 * @return {@link Future<JsonObject>} an array of saved bookings
	 */
	@Override
	public Future<List<JsonObject>> checkRightsAndDeleteBookings(final List<Integer> bookingIds, final UserInfos user) {
		Promise<List<JsonObject>> promise = Promise.promise();

		List<Future<JsonObject>> bookingsFuture = new ArrayList<>();

		for (Integer bookingId : bookingIds) {
			String bookingStringId = String.valueOf(bookingId);
			bookingsFuture.add(checkRightsAndDeleteBooking(bookingStringId, user));
		}

		FutureHelper.all(bookingsFuture)
			.onSuccess((res) -> promise.complete(bookingsFuture.stream().map(Future::result).collect(Collectors.toList())))
			.onFailure((err) -> {
				String message = String.format("[Rbs@%s::createBookings]: an error has occurred while saving bookings: %s",
						this.getClass().getSimpleName(), err.getMessage());
				log.error(message);
				promise.fail(err.getMessage());
			});


		return promise.future();
	}


	/**
	 * This methods checks if the user has the right to delete the booking and if so deletes it
	 * All cases lead to completed promises in order for checkRightsAndDeleteBookings() to gather all the booking deletion info
	 * and send it back to Calendar Module using event bus response.
	 * Example of completed promise :
	 * {
	 *     "id": "000",
	 *     "status": "error",
	 *     "message": "Unauthorized"
	 * }
	 * @param bookingStringId {@link String} the id of the booking
	 * @param user {@link UserInfos} the user
	 * @return {@link Future<JsonObject>} (see example above)
	 */
	Future<JsonObject> checkRightsAndDeleteBooking(String bookingStringId, UserInfos user) {
		Promise<JsonObject> promise = Promise.promise();
		this.getBooking(bookingStringId)
				.compose(booking -> {
					String resourceId = booking.getLong(Field.RESOURCE_ID).toString();
					String method = BookingController.class.getName() + "|deleteBooking";
					Binding binding = new Binding(HttpMethod.DELETE, Pattern.compile(""), method, ActionType.RESOURCE);
					return new TypeAndResourceAppendPolicy().authorize(resourceId, bookingStringId, binding, user);
				})
				.onSuccess(hasRight -> {
					if (Boolean.TRUE.equals(hasRight)) {
						this.deleteBooking(bookingStringId, user)
								.onSuccess(res -> {
									promise.complete(new JsonObject()
											.put(Field.ID, bookingStringId)
											.put(Field.STATUS, Field.OK)
											.put(Field.MESSAGE, "Successfully deleted")
									);
								})
								.onFailure(err -> {
									promise.complete(new JsonObject()
											.put(Field.ID, bookingStringId)
											.put(Field.STATUS, Field.ERROR)
											.put(Field.MESSAGE, err.getMessage())
									);
								});
					} else {
						promise.complete(new JsonObject()
								.put(Field.ID, bookingStringId)
								.put(Field.STATUS, Field.ERROR)
								.put(Field.MESSAGE, Field.UNAUTHORIZED)
						);
					}
				})
				.onFailure(error -> {
					String message = String.format("[Rbs@%s::checkRightsAndDeleteBooking]: an error has occurred while deleting booking: %s",
							this.getClass().getSimpleName(), error.getMessage());
					log.error(message);
					promise.complete(new JsonObject()
							.put(Field.ID, bookingStringId)
							.put(Field.STATUS, Field.ERROR)
							.put(Field.MESSAGE, error.getMessage())
					);
				});

		return promise.future();
	}

}
