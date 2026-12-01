package com.anitec.backend.care.infrastructure;

import com.anitec.backend.care.domain.CareRecord;
import com.anitec.backend.care.domain.CareRecordRepository;
import org.springframework.stereotype.Component;
import org.springframework.jdbc.core.JdbcTemplate;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.springframework.dao.DataIntegrityViolationException;
import org.hibernate.exception.ConstraintViolationException;
import com.anitec.backend.shared.domain.DomainException;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/** Infrastructure adapter for {@link CareRecordRepository}. */
@Component
public class CareRecordRepositoryImpl implements CareRecordRepository {

    private final CareRecordJpaRepository jpa;

    private final JdbcTemplate jdbc;

    public CareRecordRepositoryImpl(CareRecordJpaRepository jpa, JdbcTemplate jdbc) {
        this.jpa = jpa;
        this.jdbc = jdbc;
    }

    @Override
    public CareRecord save(CareRecord record) {
        try {
            // Flush here so this exact constraint can be translated before transaction commit.
            return jpa.saveAndFlush(CareRecordJpaEntity.fromDomain(record)).toDomain();
        } catch (DataIntegrityViolationException failure) {
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                if (cause instanceof ConstraintViolationException violation
                        && "uq_care_records_appointment".equals(violation.getConstraintName())) {
                    throw DomainException.conflict("ATTENTION_ALREADY_EXISTS",
                            "La cita ya tiene una atención clínica registrada");
                }
            }
            throw failure;
        }
    }

    @Override
    public Optional<CareRecord> findById(UUID careRecordId) {
        return jpa.findById(careRecordId).map(CareRecordJpaEntity::toDomain);
    }

    @Override
    public Optional<CareRecord> findByIdForUpdate(UUID careRecordId) {
        // Lock the parent only. Hibernate's eager collection joins must not participate in FOR UPDATE.
        var locked = jdbc.queryForList("SELECT id FROM care_records WHERE id = ? FOR UPDATE",
                UUID.class, careRecordId);
        return locked.isEmpty() ? Optional.empty() : findById(careRecordId);
    }

    @Override
    public void saveEditSnapshot(CareRecord.EditSnapshot snapshot) {
        jdbc.update("""
                INSERT INTO care_record_edit_history
                    (care_record_id, version, title, description, attention_date, edited_by, edited_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, snapshot.attentionId(), snapshot.version(), snapshot.title(), snapshot.description(),
                snapshot.date(), snapshot.editorId(), snapshot.editedAt().atOffset(ZoneOffset.UTC));
    }

    @Override
    public void insertCareItem(CareItem item) {
        jdbc.update("""
                INSERT INTO care_items (id, care_record_id, content, author_id, created_at)
                VALUES (?, ?, ?, ?, ?)
                """, item.id(), item.attentionId(), item.content(), item.authorId(),
                item.createdAt().atOffset(ZoneOffset.UTC));
    }

    @Override
    public List<CareItem> findCareItems(UUID attentionId) {
        return jdbc.query("""
                SELECT id, care_record_id, content, author_id, created_at
                FROM care_items WHERE care_record_id = ?
                ORDER BY created_at ASC, id ASC
                """, (row, index) -> new CareItem(row.getObject("id", UUID.class),
                row.getObject("care_record_id", UUID.class), row.getString("content"),
                row.getObject("author_id", UUID.class),
                row.getObject("created_at", OffsetDateTime.class).toInstant()), attentionId);
    }

    @Override
    public List<RecentCare> findRecentCareByOwner(UUID ownerId, long offset, int limit) {
        // One result per attention, using the newest independent care or the current legacy version.
        return jdbc.query("""
                SELECT r.id, r.animal_id, r.veterinarian_id, r.title, r.attention_date,
                       newest.content, newest.created_at
                FROM care_records r
                JOIN LATERAL (
                    (SELECT id, content, created_at FROM care_items
                     WHERE care_record_id = r.id ORDER BY created_at DESC, id DESC LIMIT 1)
                    UNION ALL
                    (SELECT id, content, created_at FROM care_instruction_versions
                     WHERE care_record_id = r.id ORDER BY created_at DESC, id DESC LIMIT 1)
                    ORDER BY created_at DESC, id DESC LIMIT 1
                ) newest ON true
                WHERE r.owner_id = ?
                ORDER BY newest.created_at DESC, r.id DESC
                LIMIT ? OFFSET ?
                """, (row, index) -> new RecentCare(row.getObject("id", UUID.class),
                row.getObject("animal_id", UUID.class), row.getObject("veterinarian_id", UUID.class),
                row.getString("title"), row.getObject("attention_date", LocalDate.class),
                row.getString("content"), row.getObject("created_at", OffsetDateTime.class).toInstant()),
                ownerId, limit, offset);
    }

    @Override
    public boolean existsByAppointmentId(UUID appointmentId) {
        return jpa.existsByAppointmentId(appointmentId);
    }

    @Override
    public Map<UUID, UUID> findAttentionIdsByAppointments(UUID veterinarianId, List<UUID> appointmentIds) {
        if (appointmentIds.isEmpty()) return Map.of();
        return jpa.findAppointmentAttentions(veterinarianId, appointmentIds).stream()
                .collect(Collectors.toMap(CareRecordJpaRepository.AppointmentAttention::getAppointmentId,
                        CareRecordJpaRepository.AppointmentAttention::getId));
    }

    @Override
    public List<CareRecord> findByAnimalIdOrderByAttentionDateDesc(UUID animalId) {
        return jpa.findByAnimalIdOrderByAttentionDateDesc(animalId).stream()
                .map(CareRecordJpaEntity::toDomain).toList();
    }

    @Override
    public long countByAnimalId(UUID animalId) {
        return jpa.countByAnimalId(animalId);
    }

    @Override
    public List<CareRecord> findByVeterinarianIdOrderByAttentionDateDesc(UUID veterinarianId) {
        return jpa.findByVeterinarianIdOrderByAttentionDateDesc(veterinarianId).stream()
                .map(CareRecordJpaEntity::toDomain).toList();
    }
}
