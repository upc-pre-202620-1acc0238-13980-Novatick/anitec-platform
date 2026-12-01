package com.anitec.backend.care.infrastructure;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

/** Spring Data repository for {@code care_records}. */
public interface CareRecordJpaRepository extends JpaRepository<CareRecordJpaEntity, UUID> {

    boolean existsByAppointmentId(UUID appointmentId);

    interface AppointmentAttention {
        UUID getAppointmentId();
        UUID getId();
    }

    @Query("""
            select c.appointmentId as appointmentId, c.id as id
            from CareRecordJpaEntity c, AppointmentJpaEntity a
            where c.appointmentId = a.id and a.id in :ids
                and c.veterinarianId = :veterinarianId
                and c.animalId = a.animalId and c.ownerId = a.ownerId
            """)
    List<AppointmentAttention> findAppointmentAttentions(@Param("veterinarianId") UUID veterinarianId,
                                                         @Param("ids") List<UUID> ids);

    List<CareRecordJpaEntity> findByAnimalIdOrderByAttentionDateDesc(UUID animalId);

    long countByAnimalId(UUID animalId);

    List<CareRecordJpaEntity> findByVeterinarianIdOrderByAttentionDateDesc(UUID veterinarianId);
}
