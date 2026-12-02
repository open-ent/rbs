-- Rejouable (IF NOT EXISTS) : une reprise après échec partiel ne doit pas bloquer le démarrage du module.
-- Réservation groupée salle + matériel affecté (cf. docs/bundle-salle-materiel.md).
--
-- Option par salle, désactivée par défaut : quand elle est active, chaque réservation de la salle réserve
-- aussi, sur le même créneau, les matériels mobiles qui lui sont affectés (rbs.resource_assignment).
-- Ex. : la salle 12 a un vidéoprojecteur affecté et l'option active : réserver la salle 12 mardi 8 h-10 h
-- réserve aussi le vidéoprojecteur mardi 8 h-10 h.
ALTER TABLE rbs.resource ADD COLUMN IF NOT EXISTS bundle_equipment BOOLEAN NOT NULL DEFAULT false;

-- Réservation « fille » du matériel, rattachée à la réservation de la salle. Supprimer la réservation de la
-- salle supprime celles du matériel (ON DELETE CASCADE).
ALTER TABLE rbs.booking ADD COLUMN IF NOT EXISTS bundle_parent_id BIGINT REFERENCES rbs.booking(id) ON UPDATE CASCADE ON DELETE CASCADE;
CREATE INDEX IF NOT EXISTS booking_bundle_parent_idx ON rbs.booking(bundle_parent_id) WHERE bundle_parent_id IS NOT NULL;
