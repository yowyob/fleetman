package com.yowyob.fleet.infrastructure.adapters.outbound.persistence;

import com.yowyob.fleet.domain.model.AlertEvent;
import com.yowyob.fleet.domain.model.AlertRule;
import com.yowyob.fleet.domain.model.Notification;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.AlertEventEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.AlertRuleEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.entity.NotificationEntity;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.AlertEventR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.AlertRuleR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.NotificationR2dbcRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.PageRequest;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.LocalDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AlertAndNotificationPersistenceAdapterTest {

    private final UUID manager = UUID.randomUUID();

    // ── Alert events ──────────────────────────────────────────────────────

    private final AlertEventR2dbcRepository events = mock(AlertEventR2dbcRepository.class);
    private final AlertEventPersistenceAdapter eventAdapter = new AlertEventPersistenceAdapter(events);

    @Test
    void alertEvent_saveDefaultsAndUnknownEnums() {
        when(events.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        AlertEvent e = new AlertEvent(null, UUID.randomUUID(), "Rule", manager, AlertRule.TriggerType.BUDGET_THRESHOLD,
                AlertRule.ActionType.EMAIL, "Budget", "80%", UUID.randomUUID(), "BUDGET", null, null, null);
        StepVerifier.create(eventAdapter.save(e))
                .assertNext(out -> {
                    assertNotNull(out.getId());
                    assertEquals(AlertEvent.ReadStatus.UNREAD, out.getReadStatus());
                    assertNotNull(out.getSentAt());
                    assertEquals(AlertRule.ActionType.EMAIL, out.getActionType());
                })
                .verifyComplete();

        AlertEventEntity weird = new AlertEventEntity();
        weird.setId(UUID.randomUUID());
        weird.setManagerId(manager);
        weird.setTitle("t");
        weird.setTriggerType("LEGACY");
        weird.setActionType(null);
        weird.setReadStatus("SEEN");
        when(events.findById(weird.getId())).thenReturn(Mono.just(weird));
        StepVerifier.create(eventAdapter.findById(weird.getId()))
                .assertNext(out -> {
                    assertNull(out.getTriggerType());
                    assertEquals(AlertRule.ActionType.IN_APP_NOTIFICATION, out.getActionType());
                    assertEquals(AlertEvent.ReadStatus.UNREAD, out.getReadStatus());
                })
                .verifyComplete();

        when(events.findUnreadByManagerId(manager)).thenReturn(Flux.just(weird));
        when(events.findAllByManagerId(manager)).thenReturn(Flux.just(weird, weird));
        when(events.countUnreadByManagerId(manager)).thenReturn(Mono.just(1L));
        when(events.markAllAsReadByManagerId(manager)).thenReturn(Mono.just(2L));
        when(events.existsById(weird.getId())).thenReturn(Mono.just(true));
        when(events.deleteById(weird.getId())).thenReturn(Mono.empty());
        StepVerifier.create(eventAdapter.findUnreadByManagerId(manager)).expectNextCount(1).verifyComplete();
        StepVerifier.create(eventAdapter.findAllByManagerId(manager)).expectNextCount(2).verifyComplete();
        StepVerifier.create(eventAdapter.countUnreadByManagerId(manager)).expectNext(1L).verifyComplete();
        StepVerifier.create(eventAdapter.markAllAsReadByManagerId(manager)).expectNext(2L).verifyComplete();
        StepVerifier.create(eventAdapter.existsById(weird.getId())).expectNext(true).verifyComplete();
        StepVerifier.create(eventAdapter.deleteById(weird.getId())).verifyComplete();
    }

    // ── Alert rules ───────────────────────────────────────────────────────

    private final AlertRuleR2dbcRepository rules = mock(AlertRuleR2dbcRepository.class);
    private final AlertRulePersistenceAdapter ruleAdapter = new AlertRulePersistenceAdapter(rules);

    @Test
    void alertRule_saveFallbacksAndQueries() {
        when(rules.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        AlertRule r = new AlertRule(null, "Docs", null, manager, AlertRule.TriggerType.DOCUMENT_EXPIRY,
                AlertRule.ActionType.IN_APP_NOTIFICATION, AlertRule.TargetRole.ADMIN, true, false, "30", null, null);
        StepVerifier.create(ruleAdapter.save(r))
                .assertNext(out -> {
                    assertNotNull(out.getId());
                    assertEquals(AlertRule.TargetRole.ADMIN, out.getTargetRole());
                    assertEquals("30", out.getConditionValue());
                })
                .verifyComplete();
        ArgumentCaptor<AlertRuleEntity> c = ArgumentCaptor.forClass(AlertRuleEntity.class);
        verify(rules).save(c.capture());
        assertTrue(c.getValue().isNew());

        AlertRuleEntity weird = new AlertRuleEntity();
        weird.setId(UUID.randomUUID());
        weird.setName("Old");
        weird.setManagerId(manager);
        weird.setTriggerType("GONE");
        weird.setActionType("SMS");
        weird.setTargetRole("BOSS");
        when(rules.findById(weird.getId())).thenReturn(Mono.just(weird));
        StepVerifier.create(ruleAdapter.findById(weird.getId()))
                .assertNext(out -> {
                    assertEquals(AlertRule.TriggerType.INCIDENT_REPORTED, out.getTriggerType());
                    assertEquals(AlertRule.ActionType.IN_APP_NOTIFICATION, out.getActionType());
                    assertEquals(AlertRule.TargetRole.MANAGER, out.getTargetRole());
                    assertFalse(out.isActive());
                })
                .verifyComplete();

        when(rules.findAll()).thenReturn(Flux.just(weird));
        when(rules.findByManagerId(manager)).thenReturn(Flux.just(weird));
        when(rules.findActiveByManagerAndTrigger(manager, "FUEL_ANOMALY")).thenReturn(Flux.just(weird));
        when(rules.countSystemTemplatesByManager(manager)).thenReturn(Mono.just(6L));
        when(rules.existsById(weird.getId())).thenReturn(Mono.just(false));
        when(rules.deleteById(weird.getId())).thenReturn(Mono.empty());
        StepVerifier.create(ruleAdapter.findAll()).expectNextCount(1).verifyComplete();
        StepVerifier.create(ruleAdapter.findByManagerId(manager)).expectNextCount(1).verifyComplete();
        StepVerifier.create(ruleAdapter.findActiveByManagerAndTrigger(manager, AlertRule.TriggerType.FUEL_ANOMALY)).expectNextCount(1).verifyComplete();
        StepVerifier.create(ruleAdapter.countSystemTemplatesByManager(manager)).expectNext(6L).verifyComplete();
        StepVerifier.create(ruleAdapter.existsById(weird.getId())).expectNext(false).verifyComplete();
        StepVerifier.create(ruleAdapter.deleteById(weird.getId())).verifyComplete();
    }

    // ── Notification history ──────────────────────────────────────────────

    private final NotificationR2dbcRepository notifications = mock(NotificationR2dbcRepository.class);
    private final NotificationHistoryR2dbcAdapter history = new NotificationHistoryR2dbcAdapter(notifications);
    private final UUID user = UUID.randomUUID();

    private NotificationEntity entity() {
        return new NotificationEntity(UUID.randomUUID(), user, "Hello", "msg", "INFO", false, LocalDateTime.now(), "{}", false);
    }

    @Test
    void notifications_saveAsNewAndPaginate() {
        when(notifications.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        StepVerifier.create(history.save(new Notification(UUID.randomUUID(), user, "t", "m", "ALERT", false, null, "{}"))).verifyComplete();
        ArgumentCaptor<NotificationEntity> c = ArgumentCaptor.forClass(NotificationEntity.class);
        verify(notifications).save(c.capture());
        assertTrue(c.getValue().isNewEntity());
        assertNotNull(c.getValue().getCreatedAt());

        when(notifications.countByUserId(user)).thenReturn(Mono.just(0L));
        StepVerifier.create(history.getUserNotifications(user, 0, 10))
                .assertNext(p -> {
                    assertEquals(0, p.totalElements());
                    assertTrue(p.content().isEmpty());
                })
                .verifyComplete();

        when(notifications.countByUserId(user)).thenReturn(Mono.just(21L));
        when(notifications.findByUserIdOrderByCreatedAtDesc(user, PageRequest.of(2, 10))).thenReturn(Flux.just(entity()));
        StepVerifier.create(history.getUserNotifications(user, 2, 10))
                .assertNext(p -> {
                    assertEquals(3, p.totalPages());
                    assertEquals(2, p.currentPage());
                    assertEquals("Hello", p.content().get(0).title());
                })
                .verifyComplete();
    }

    @Test
    void notifications_markReadOnlyForOwner() {
        NotificationEntity e = entity();
        when(notifications.findByIdAndUserId(e.getId(), user)).thenReturn(Mono.just(e));
        when(notifications.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        StepVerifier.create(history.markAsRead(e.getId(), user)).assertNext(n -> assertTrue(n.isRead())).verifyComplete();
        assertFalse(e.isNewEntity());

        UUID other = UUID.randomUUID();
        when(notifications.findByIdAndUserId(e.getId(), other)).thenReturn(Mono.empty());
        StepVerifier.create(history.markAsRead(e.getId(), other)).expectError(ResponseStatusException.class).verify();

        when(notifications.markAllAsReadByUserId(user)).thenReturn(Mono.empty());
        when(notifications.countUnreadByUserId(user)).thenReturn(Mono.just(3L));
        StepVerifier.create(history.markAllAsRead(user)).expectNext(0L).verifyComplete();
        StepVerifier.create(history.countUnread(user)).expectNext(3L).verifyComplete();
    }
}
