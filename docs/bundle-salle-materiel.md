# Cadrage : réserver une salle réserve aussi son matériel affecté

Statut : cadrage + implémentation locale (branche `local/rbs-bundle-salle-materiel`, non poussée).
Contexte : l'affectation salle ↔ matériel mobile (`rbs.resource_assignment`, migration 018) est purement
informative. Ce chantier ajoute, **en option par salle**, la réservation automatique du matériel affecté.

## Principe

Une salle peut avoir l'option « Réserver aussi le matériel affecté » (colonne `rbs.resource.bundle_equipment`,
**désactivée par défaut**, réservée aux salles : jamais pour du matériel mobile). Quand l'option est active,
chaque réservation de la salle crée, dans la **même transaction SQL**, une réservation « fille » par matériel
mobile affecté à la salle, sur le même créneau.

Exemple : la salle 12 a deux vidéoprojecteurs affectés et l'option active. Réserver la salle 12 le mardi de
8 h à 10 h réserve aussi les deux vidéoprojecteurs ce créneau-là.

## Modèle de données (migration 019)

- `rbs.resource.bundle_equipment BOOLEAN NOT NULL DEFAULT false`.
- `rbs.booking.bundle_parent_id BIGINT REFERENCES rbs.booking(id) ON DELETE CASCADE` : renseignée sur la
  réservation du matériel, pointe vers la réservation de la salle. Supprimer la réservation de la salle
  supprime ses réservations de matériel (cascade SQL).
- Aucune autre table. L'affectation (018) reste la source de vérité de « quel matériel va avec quelle salle ».

## Flux de création (BookingServiceSqlImpl::createBooking)

Dans la transaction existante (verrou de table déjà pris), après l'insertion de la réservation de salle :

1. une insertion par créneau crée une réservation fille par matériel mobile affecté, avec la même contrainte de
   capacité que toute réservation (`quantity` de la ressource moins les réservations en cours, statuts 1 et 2) ;
2. une garde (bloc `DO`) lève l'exception `rbs.bundle.equipment.unavailable : <noms>` si une réservation de salle
   créée dans cette transaction n'a pas obtenu TOUT son matériel. La transaction est alors annulée en entier :
   **tout ou rien**, la salle n'est pas réservée sans son matériel.
3. le contrôleur transforme cette exception en 409 `rbs.booking.bundle.equipment.unavailable` avec la liste des
   matériels indisponibles, pour que l'IHM écrive « La salle est libre, mais le matériel X est déjà réservé ».

La réponse (et les notifications) restent celles de la réservation de salle seule : les réservations filles ne
sont pas renvoyées, ne notifient personne et ne créent pas d'événement d'agenda (les modérateurs de la salle
sont déjà notifiés).

## Conflits croisés

- Matériel déjà pris sur le créneau (par une autre réservation, de salle ou directe) : la salle ne peut pas être
  réservée tant que l'option est active (409 ci-dessus). Pour passer outre, l'utilisateur réserve sans l'option :
  la réponsable ou le responsable de la salle désactive l'option, ou retire l'affectation.
- Salle déjà prise : comportement actuel inchangé (409 `rbs.booking.create.conflict`).
- Réservation directe d'un matériel : le créneau est bloqué pour la salle dès qu'une réservation fille existe
  (même contrôle de capacité), donc le blocage est bien croisé dans les deux sens.

## Droits et validation

- Réserver le matériel par la salle ne demande **aucun droit propre sur le matériel** : le droit de réserver la
  salle suffit. C'est un choix du responsable de la salle (il active l'option et fixe l'affectation), pas un
  contournement. La réservation directe du matériel garde ses droits habituels.
- La réservation fille **suit le statut de la réservation de salle** : en attente de validation tant que la
  salle l'est, validée avec elle, refusée ou suspendue avec elle (le matériel est alors libéré). Le modérateur
  du matériel n'est pas sollicité : la salle décide.
- La réservation fille ne se valide, ne se refuse et ne se modifie pas seule (le contrôleur ne l'accepte pas).
  Elle peut être **supprimée seule** par son propriétaire : « je n'ai pas besoin du vidéoprojecteur ».

## Modification, annulation, cascade

- Modifier la réservation de salle (dates, motif) reporte la modification sur les réservations filles dans la
  même transaction ; si un matériel n'est plus disponible sur le nouveau créneau, tout est annulé (409).
- Annuler (supprimer) la réservation de salle supprime les réservations filles (cascade).
- Valider / refuser / suspendre la salle reporte le statut sur les réservations filles.

## Non-régression et limites

- Sans option active ou sans matériel affecté : aucune instruction SQL supplémentaire n'est exécutée par
  `createBooking`, le comportement est celui d'avant.
- Hors périmètre de cette version : réservations **périodiques** (l'option ne s'applique pas ; l'IHM l'indique),
  import depuis l'emploi du temps (`createBookings`), matériel à plusieurs exemplaires réservés en quantité > 1
  (la réservation fille prend 1 exemplaire), ajout/retrait d'une affectation après coup (n'agit pas sur les
  réservations déjà faites).
