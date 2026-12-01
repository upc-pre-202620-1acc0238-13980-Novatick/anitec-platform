-- A stored appointment does not become invalid when its scheduled time passes.
-- Validate the stable chronology before removing the check tied to wall-clock time.
ALTER TABLE care_appointments
    ADD CONSTRAINT care_appointments_schedule_after_creation CHECK (scheduled_at > created_at);
ALTER TABLE care_appointments DROP CONSTRAINT care_appointments_scheduled_at_check;

-- Enforce future dates when scheduling, while permitting updates to historical rows.
CREATE FUNCTION care_require_future_schedule() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'UPDATE' THEN
        IF NEW.scheduled_at IS NOT DISTINCT FROM OLD.scheduled_at THEN
            RETURN NEW;
        END IF;
    END IF;
    IF NEW.scheduled_at <= CURRENT_TIMESTAMP THEN
        RAISE EXCEPTION 'Scheduled time must be in the future' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER care_require_future_schedule
BEFORE INSERT OR UPDATE OF scheduled_at ON care_appointments
FOR EACH ROW EXECUTE FUNCTION care_require_future_schedule();
