package com.anitec.backend.care.application;

import com.anitec.backend.care.domain.AppointmentRepository;
import com.anitec.backend.care.domain.CareRecord;
import com.anitec.backend.care.domain.CareRecordRepository;
import com.anitec.backend.care.domain.VeterinaryAppointment;
import com.anitec.backend.identity.application.IdentityQueries;
import com.anitec.backend.linking.application.LinkingQueryService;
import com.anitec.backend.livestock.application.LivestockQueries;
import com.anitec.backend.shared.domain.DomainException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Veterinary Care read model (report class CareQueries): agenda, animal
 * history and instructions. Name/animal enrichment goes through the public
 * query APIs of Identity and Livestock (context map section 5.2).
 */
@Service
@Transactional(readOnly = true)
public class CareQueries {

    private final AppointmentRepository appointments;
    private final CareRecordRepository records;
    private final IdentityQueries identityQueries;
    private final LivestockQueries livestockQueries;
    private final LinkingQueryService linkingQueries;

    public CareQueries(AppointmentRepository appointments, CareRecordRepository records,
                       IdentityQueries identityQueries, LivestockQueries livestockQueries,
                       LinkingQueryService linkingQueries) {
        this.appointments = appointments;
        this.records = records;
        this.identityQueries = identityQueries;
        this.livestockQueries = livestockQueries;
        this.linkingQueries = linkingQueries;
    }

    // ------------------------------------------------------------- records

    public record AttentionSummary(UUID id, String title, String vetName, LocalDate date, String summary) {
    }

    public record TreatmentView(String description, LocalDate date, UUID id, String name) {
    }

    public record VaccinationView(String name, LocalDate date, UUID id, String observations) {
    }

    public record InstructionView(String content, String authorName, Instant updatedAt) {
    }

    public record AttentionDetail(
            UUID id, UUID animalId, String title, String description, LocalDate attentionDate,
            UUID veterinarianId, String vetName, List<TreatmentView> treatments,
            List<VaccinationView> vaccinations, InstructionView instructions, long version) {
    }

    public enum CareItemSource { INDEPENDENT, LEGACY }

    public record CareItemView(UUID id, UUID attentionId, String content, UUID authorId, String authorName,
                               Instant createdAt, CareItemSource source) {
    }

    public record RecentCareView(UUID attentionId, UUID animalId, String animalName, UUID veterinarianId,
                                 String vetName, String title, LocalDate attentionDate, Instant careCreatedAt,
                                 String summary) {
    }

    public record RecentCarePage(List<RecentCareView> content, int page, int size, boolean hasNext) {
    }

    public record AppointmentView(UUID id, UUID animalId, String animalName, UUID farmerId,
                                  String farmerName, String type, Instant scheduledAt, String status,
                                  String reason, UUID attentionId) {
    }

    public record FarmerAppointmentView(UUID id, UUID animalId, String animalName, String animalCode,
                                        String farmerName, String vetName, String type, Instant scheduledAt,
                                        String status, String reason) {
    }

    // ------------------------------------------------------------- queries

    public List<AttentionSummary> recentForAnimal(UUID animalId, int limit) {
        return toSummaries(records.findByAnimalIdOrderByAttentionDateDesc(animalId).stream()
                .limit(limit).toList());
    }

    public long countForAnimal(UUID animalId) {
        return records.countByAnimalId(animalId);
    }

    /** US13: full history with treatments, vaccinations and current instructions. */
    public List<AttentionDetail> medicalHistory(UUID animalId) {
        List<CareRecord> found = records.findByAnimalIdOrderByAttentionDateDesc(animalId);
        Map<UUID, String> vets = identityQueries.displayNames(
                found.stream().map(CareRecord::getVeterinarianId).toList());
        return found.stream().map(record -> toDetail(record, vets)).toList();
    }

    public AttentionDetail getAttention(UUID attentionId) {
        CareRecord record = records.findById(attentionId)
                .orElseThrow(() -> DomainException.notFound("Atención no encontrada"));
        return attentionDetail(record);
    }

    public AttentionDetail attentionDetail(CareRecord record) {
        Map<UUID, String> vets = identityQueries.displayNames(List.of(record.getVeterinarianId()));
        return toDetail(record, vets);
    }

    public CareItemView careItem(CareRecordRepository.CareItem item) {
        return careItemView(item, identityQueries.displayNames(List.of(item.authorId())), CareItemSource.INDEPENDENT);
    }

    public List<CareItemView> careItems(CareRecord record) {
        var items = records.findCareItems(record.getId());
        var legacy = record.currentInstructions();
        var authors = new ArrayList<>(items.stream().map(CareRecordRepository.CareItem::authorId).toList());
        legacy.ifPresent(version -> authors.add(version.getAuthorId()));
        var names = identityQueries.displayNames(authors);
        var result = new ArrayList<>(items.stream()
                .map(item -> careItemView(item, names, CareItemSource.INDEPENDENT)).toList());
        legacy.ifPresent(version -> result.add(careItemView(
                new CareRecordRepository.CareItem(version.getId(), record.getId(), version.getContent(),
                        version.getAuthorId(), version.getCreatedAt()), names, CareItemSource.LEGACY)));
        return result.stream()
                .sorted(Comparator.comparing(CareItemView::createdAt).thenComparing(item -> item.id().toString()))
                .toList();
    }

    private CareItemView careItemView(CareRecordRepository.CareItem item, Map<UUID, String> names,
                                      CareItemSource source) {
        return new CareItemView(item.id(), item.attentionId(), item.content(), item.authorId(),
                names.get(item.authorId()), item.createdAt(), source);
    }

    public RecentCarePage recentCare(UUID owner, int page, int size) {
        if (page < 0 || size < 1 || size > 50) {
            throw DomainException.badRequest("VALIDATION_ERROR", "page debe ser >= 0 y size debe estar entre 1 y 50");
        }
        var found = records.findRecentCareByOwner(owner, (long) page * size, size + 1);
        var visible = found.stream().limit(size).toList();
        var vets = identityQueries.displayNames(visible.stream()
                .map(CareRecordRepository.RecentCare::veterinarianId).toList());
        Map<UUID, String> animalNames = new HashMap<>();
        var content = visible.stream().map(row -> {
            String animalName = animalNames.computeIfAbsent(row.animalId(), id -> livestockQueries.findAnimal(id)
                    .filter(animal -> owner.equals(animal.getOwnerId()))
                    .map(animal -> animal.getName() == null || animal.getName().isBlank()
                            ? animal.codeValue() : animal.getName()).orElse(null));
            return new RecentCareView(row.attentionId(), row.animalId(), animalName, row.veterinarianId(),
                    vets.getOrDefault(row.veterinarianId(), "Veterinario"), row.title(), row.attentionDate(),
                    row.careCreatedAt(), summarize(row.content()));
        }).toList();
        return new RecentCarePage(content, page, size, found.size() > size);
    }

    /** Returns the attention when its owner is inside the caller's scope (403 otherwise). */
    public CareRecord requireAttentionInScope(UUID attentionId, Collection<UUID> ownerScope) {
        CareRecord record = records.findById(attentionId)
                .orElseThrow(() -> DomainException.notFound("Atención no encontrada"));
        if (ownerScope == null || !ownerScope.contains(record.getOwnerId())) {
            throw DomainException.forbidden("No tiene autorización sobre esta atención");
        }
        return record;
    }

    /** US21: current instructions of an attention already authorized by the caller scope. */
    public InstructionView instructionsFor(CareRecord record) {
        return record.currentInstructions()
                .map(version -> {
                    String author = identityQueries.displayNames(List.of(version.getAuthorId()))
                            .get(version.getAuthorId());
                    return new InstructionView(version.getContent(), author, version.getCreatedAt());
                })
                .orElse(null);
    }

    /** US08: agenda of the veterinarian for the requested period, ordered by date. */
    public List<AppointmentView> agenda(UUID veterinarianId, Instant from, Instant to) {
        var activeFarmerIds = linkingQueries.activeFarmerIds(veterinarianId);
        List<VeterinaryAppointment> found =
                appointments.findByVeterinarianAndRange(veterinarianId, from, to).stream()
                        .filter(appointment -> activeFarmerIds.contains(appointment.getOwnerId()))
                        .toList();
        Map<UUID, String> farmers = identityQueries.displayNames(
                found.stream().map(VeterinaryAppointment::getOwnerId).toList());
        var attentionIds = records.findAttentionIdsByAppointments(veterinarianId, found.stream()
                .filter(appointment -> appointment.getStatus() == VeterinaryAppointment.Status.COMPLETADA)
                .map(VeterinaryAppointment::getId).toList());
        return found.stream()
                .map(appointment -> new AppointmentView(
                        appointment.getId(),
                        appointment.getAnimalId(),
                        livestockQueries.findAnimal(appointment.getAnimalId())
                                .map(animal -> animal.getName() == null
                                        ? animal.codeValue() : animal.getName()).orElse(null),
                        appointment.getOwnerId(),
                        farmers.getOrDefault(appointment.getOwnerId(), "Ganadero"),
                        appointment.getType().name(),
                        appointment.getScheduledAt(),
                        appointment.getStatus().name(),
                        appointment.getReason(), attentionIds.get(appointment.getId())))
                .toList();
    }

    public VeterinaryAppointment requireVisit(UUID appointmentId) {
        return appointments.findById(appointmentId)
                .orElseThrow(() -> DomainException.notFound("Cita no encontrada"));
    }

    /** Owner identity comes exclusively from the authenticated farmer, never request parameters. */
    public List<FarmerAppointmentView> upcomingForFarmer(UUID farmerId, Instant now) {
        var farmIds = livestockQueries.farmsOf(farmerId).stream()
                .map(com.anitec.backend.livestock.domain.Farm::getId).collect(Collectors.toSet());
        if (farmIds.isEmpty()) return List.of();

        List<VeterinaryAppointment> found = appointments.findUpcomingByOwner(farmerId, now);
        var animals = found.stream().map(VeterinaryAppointment::getAnimalId).distinct()
                .map(livestockQueries::findAnimal).flatMap(java.util.Optional::stream)
                .filter(animal -> farmerId.equals(animal.getOwnerId()) && farmIds.contains(animal.getFarmId()))
                .collect(Collectors.toMap(com.anitec.backend.livestock.domain.Animal::getId, Function.identity()));
        var visible = found.stream().filter(appointment -> animals.containsKey(appointment.getAnimalId())).toList();
        var identityIds = visible.stream().map(VeterinaryAppointment::getVeterinarianId)
                .collect(Collectors.toSet());
        identityIds.add(farmerId);
        var names = identityQueries.displayNames(identityIds);
        return visible.stream().map(appointment -> {
            var animal = animals.get(appointment.getAnimalId());
            return new FarmerAppointmentView(appointment.getId(), animal.getId(),
                    animal.getName() == null ? animal.codeValue() : animal.getName(), animal.codeValue(),
                    names.getOrDefault(farmerId, "Ganadero"),
                    names.getOrDefault(appointment.getVeterinarianId(), "Veterinario"),
                    appointment.getType().name(), appointment.getScheduledAt(),
                    appointment.getStatus().name(), appointment.getReason());
        }).toList();
    }

    // ------------------------------------------------------------- helpers

    private List<AttentionSummary> toSummaries(List<CareRecord> found) {
        Map<UUID, String> vets = identityQueries.displayNames(
                found.stream().map(CareRecord::getVeterinarianId).toList());
        return found.stream()
                .map(record -> new AttentionSummary(record.getId(), record.getTitle(),
                        vets.getOrDefault(record.getVeterinarianId(), "Veterinario"),
                        record.getAttentionDate(), summarize(record.getDescription())))
                .toList();
    }

    private AttentionDetail toDetail(CareRecord record, Map<UUID, String> names) {
        InstructionView instructions = record.currentInstructions()
                .map(version -> new InstructionView(version.getContent(),
                        identityQueries.displayNames(List.of(version.getAuthorId()))
                                .get(version.getAuthorId()),
                        version.getCreatedAt()))
                .orElse(null);
        return new AttentionDetail(
                record.getId(), record.getAnimalId(), record.getTitle(), record.getDescription(),
                record.getAttentionDate(), record.getVeterinarianId(),
                names.getOrDefault(record.getVeterinarianId(), "Veterinario"),
                record.getTreatments().stream()
                        .map(t -> new TreatmentView(t.getDescription(), t.getAppliedDate(), t.getId(), t.getName())).toList(),
                record.getVaccinations().stream()
                        .map(v -> new VaccinationView(v.getName(), v.getAppliedDate(), v.getId(), v.getObservations())).toList(),
                instructions, record.getVersion());
    }

    private String summarize(String description) {
        if (description == null) {
            return null;
        }
        return description.length() <= 120 ? description : description.substring(0, 117) + "...";
    }
}
