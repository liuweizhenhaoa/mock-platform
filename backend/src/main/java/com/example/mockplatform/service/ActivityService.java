package com.example.mockplatform.service;

import com.example.mockplatform.entity.ActivityEvent;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.ActivityEventRepository;
import com.example.mockplatform.repository.EnvironmentRepository;
import com.example.mockplatform.repository.ProjectRepository;
import com.example.mockplatform.security.AuditSupport;
import jakarta.persistence.criteria.Predicate;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Collaboration feed and webhook fan-out. Writes are always scoped to one project so the feed
 * can never leak rules across projects.
 */
@Service
public class ActivityService {

    /** Same cap as invocation-log export so audit downloads stay bounded. */
    public static final int EXPORT_LIMIT = 10_000;

    public static final String ACTION_CREATED = "CREATED";
    public static final String ACTION_UPDATED = "UPDATED";
    public static final String ACTION_ENABLED = "ENABLED";
    public static final String ACTION_DISABLED = "DISABLED";
    public static final String ACTION_EXPIRED = "EXPIRED";
    public static final String ACTION_DELETED = "DELETED";
    public static final String ACTION_RESTORED = "RESTORED";
    public static final String ACTION_ROLLED_BACK = "ROLLED_BACK";
    public static final String ACTION_REQUESTED_DISABLE = "REQUESTED_DISABLE";
    public static final String ACTION_EMERGENCY_STOP = "EMERGENCY_STOP";
    public static final String ACTION_EMERGENCY_RESTORED = "EMERGENCY_RESTORED";
    public static final String ACTION_ENV_MIGRATED = "ENV_MIGRATED";

    private final ActivityEventRepository eventRepository;
    private final EnvironmentRepository environmentRepository;
    private final ProjectRepository projectRepository;
    private final JsonSupport jsonSupport;
    private final ApplicationEventPublisher events;

    public ActivityService(ActivityEventRepository eventRepository,
                           EnvironmentRepository environmentRepository,
                           ProjectRepository projectRepository,
                           JsonSupport jsonSupport,
                           ApplicationEventPublisher events) {
        this.eventRepository = eventRepository;
        this.environmentRepository = environmentRepository;
        this.projectRepository = projectRepository;
        this.jsonSupport = jsonSupport;
        this.events = events;
    }

    @Transactional(readOnly = true)
    public Page<ActivityEvent> list(Long projectId, String environment, String actor,
                                    String action, String resourceType, int page, int size) {
        return list(projectId, environment, actor, action, resourceType, null, null, page, size);
    }

    @Transactional(readOnly = true)
    public Page<ActivityEvent> list(Long projectId, String environment, String actor,
                                    String action, String resourceType, Instant from, Instant to,
                                    int page, int size) {
        Pageable pageable = PageRequest.of(Math.max(0, page), Math.max(1, Math.min(size, 200)),
                Sort.by(Sort.Direction.DESC, "id"));
        return eventRepository.findAll(feedSpec(projectId, null, blankToNull(environment),
                normalizeActor(actor), blankToNull(action), normalizeResourceType(resourceType),
                from, to), pageable);
    }

    /**
     * Feed restricted to the environments the caller can see. System events without an environment
     * are not part of a member's scoped feed.
     */
    @Transactional(readOnly = true)
    public Page<ActivityEvent> listScoped(Long projectId, List<Long> environmentIds,
                                          String actor, String action, String resourceType,
                                          int page, int size) {
        return listScoped(projectId, environmentIds, actor, action, resourceType, null, null,
                page, size);
    }

    @Transactional(readOnly = true)
    public Page<ActivityEvent> listScoped(Long projectId, List<Long> environmentIds,
                                          String actor, String action, String resourceType,
                                          Instant from, Instant to, int page, int size) {
        Pageable pageable = PageRequest.of(Math.max(0, page), Math.max(1, Math.min(size, 200)),
                Sort.by(Sort.Direction.DESC, "id"));
        if (environmentIds == null || environmentIds.isEmpty()) {
            return Page.empty(pageable);
        }
        return eventRepository.findAll(feedSpec(projectId, environmentIds, null,
                normalizeActor(actor), blankToNull(action), normalizeResourceType(resourceType),
                from, to), pageable);
    }

    @Transactional(readOnly = true)
    public ActivityExport export(Long projectId, String environment, String actor, String action,
                                 String resourceType, Instant from, Instant to) {
        List<ActivityEvent> rows = eventRepository.findAll(feedSpec(projectId, null,
                blankToNull(environment), normalizeActor(actor), blankToNull(action),
                normalizeResourceType(resourceType), from, to),
                PageRequest.of(0, EXPORT_LIMIT + 1, Sort.by(Sort.Direction.DESC, "id")))
                .getContent();
        return toExport(rows);
    }

    @Transactional(readOnly = true)
    public ActivityExport exportScoped(Long projectId, List<Long> environmentIds, String actor,
                                       String action, String resourceType, Instant from,
                                       Instant to) {
        if (environmentIds == null || environmentIds.isEmpty()) {
            return new ActivityExport(List.of(), false);
        }
        List<ActivityEvent> rows = eventRepository.findAll(feedSpec(projectId, environmentIds,
                null, normalizeActor(actor), blankToNull(action), normalizeResourceType(resourceType),
                from, to), PageRequest.of(0, EXPORT_LIMIT + 1,
                Sort.by(Sort.Direction.DESC, "id"))).getContent();
        return toExport(rows);
    }

    /**
     * Builds only the predicates that are actually requested. Binding null filter values into a
     * JPQL query lets PostgreSQL fail type inference ("could not determine data type of parameter")
     * even though H2 and SQLite accept it.
     */
    private Specification<ActivityEvent> feedSpec(Long projectId, List<Long> environmentIds,
                                                  String environment, String actor, String action,
                                                  String resourceType, Instant from, Instant to) {
        return (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            predicates.add(cb.equal(root.get("projectId"), projectId));
            if (environmentIds != null) {
                predicates.add(root.get("environmentId").in(environmentIds));
            }
            if (environment != null) {
                predicates.add(cb.equal(root.get("environmentCode"), environment));
            }
            if (actor != null) {
                predicates.add(cb.equal(root.get("actor"), actor));
            }
            if (action != null) {
                predicates.add(cb.equal(root.get("action"), action));
            }
            if (resourceType != null) {
                predicates.add(cb.equal(root.get("resourceType"), resourceType));
            }
            if (from != null) {
                predicates.add(cb.greaterThanOrEqualTo(root.get("createdAt"), from));
            }
            if (to != null) {
                predicates.add(cb.lessThanOrEqualTo(root.get("createdAt"), to));
            }
            return cb.and(predicates.toArray(Predicate[]::new));
        };
    }

    private ActivityExport toExport(List<ActivityEvent> rows) {
        boolean truncated = rows.size() > EXPORT_LIMIT;
        return new ActivityExport(truncated ? rows.subList(0, EXPORT_LIMIT) : rows, truncated);
    }

    /** Bounded audit export; {@code truncated} reports that older events were left out. */
    public record ActivityExport(List<ActivityEvent> rows, boolean truncated) {
    }

    /**
     * Accepts the UI label as an alias so filtering by 本机用户 and by the stored local value
     * return the same events.
     */
    private String normalizeActor(String actor) {
        String value = blankToNull(actor);
        if (value != null && "本机用户".equals(value)) {
            return AuditSupport.LOCAL_ACTOR;
        }
        return value;
    }

    private String normalizeResourceType(String resourceType) {
        if (resourceType == null || resourceType.isBlank()) {
            return null;
        }
        String type = resourceType.trim().toUpperCase();
        if ("HTTP".equals(type)) return "HTTP_RULE";
        if ("METHOD".equals(type)) return "METHOD_RULE";
        if ("MQ".equals(type)) return "MQ_RULE";
        return type;
    }

    @Transactional
    public ActivityEvent record(Long projectId, Long environmentId, String action, String resourceType,
                                Long resourceId, String resourceName, String summary, Object detail) {
        return record(projectId, environmentId, AuditSupport.currentActor(), action, resourceType,
                resourceId, resourceName, summary, detail);
    }

    @Transactional
    public ActivityEvent record(Long projectId, Long environmentId, String actor, String action,
                                String resourceType, Long resourceId, String resourceName,
                                String summary, Object detail) {
        ActivityEvent event = new ActivityEvent();
        event.setProjectId(projectId);
        event.setEnvironmentId(environmentId);
        event.setEnvironmentCode(environmentCode(environmentId));
        event.setActor(actor == null || actor.isBlank() ? AuditSupport.LOCAL_ACTOR : actor);
        event.setAction(action);
        event.setResourceType(resourceType);
        event.setResourceId(resourceId);
        event.setResourceName(truncate(resourceName, 256));
        event.setSummary(truncate(summary, 1024));
        event.setDetail(detail == null ? null : jsonSupport.write(detail));
        ActivityEvent saved = eventRepository.save(event);
        publishWebhook(projectId, saved);
        return saved;
    }

    private void publishWebhook(Long projectId, ActivityEvent event) {
        Project project = projectRepository.findById(projectId).orElse(null);
        if (project == null || project.getWebhookUrl() == null || project.getWebhookUrl().isBlank()) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event", "rule-change");
        payload.put("eventId", event.getId());
        payload.put("projectId", projectId);
        payload.put("projectCode", project.getCode());
        payload.put("environment", event.getEnvironmentCode());
        payload.put("actor", event.getActor());
        payload.put("action", event.getAction());
        payload.put("resourceType", event.getResourceType());
        payload.put("resourceId", event.getResourceId());
        payload.put("resourceName", event.getResourceName());
        payload.put("summary", event.getSummary());
        payload.put("occurredAt", event.getCreatedAt() == null ? Instant.now().toString()
                : event.getCreatedAt().toString());
        events.publishEvent(new WebhookEvent(project.getWebhookUrl(), jsonSupport.write(payload)));
    }

    private String environmentCode(Long environmentId) {
        if (environmentId == null) {
            return null;
        }
        return environmentRepository.findById(environmentId)
                .map(Environment::getCode)
                .orElse(null);
    }

    private String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
