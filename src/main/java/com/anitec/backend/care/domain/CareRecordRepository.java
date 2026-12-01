package com.anitec.backend.care.domain;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Repository port for the CareRecord aggregate (report contract). */
public interface CareRecordRepository {

    CareRecord save(CareRecord record);

    Optional<CareRecord> findById(UUID careRecordId);

    Optional<CareRecord> findByIdForUpdate(UUID careRecordId);

    void saveEditSnapshot(CareRecord.EditSnapshot snapshot);

    record CareItem(UUID id, UUID attentionId, String content, UUID authorId, java.time.Instant createdAt) {
    }

    void insertCareItem(CareItem item);

    List<CareItem> findCareItems(UUID attentionId);

    record RecentCare(UUID attentionId, UUID animalId, UUID veterinarianId, String title,
                      java.time.LocalDate attentionDate, String content, java.time.Instant careCreatedAt) {
    }

    List<RecentCare> findRecentCareByOwner(UUID ownerId, long offset, int limit);

    boolean existsByAppointmentId(UUID appointmentId);
    Map<UUID, UUID> findAttentionIdsByAppointments(UUID veterinarianId, List<UUID> appointmentIds);

    List<CareRecord> findByAnimalIdOrderByAttentionDateDesc(UUID animalId);

    long countByAnimalId(UUID animalId);

    List<CareRecord> findByVeterinarianIdOrderByAttentionDateDesc(UUID veterinarianId);
}
