package com.review.gateway.service;

import com.review.gateway.config.GatewayProperties;
import com.review.gateway.model.ReviewPromptNotification;
import com.review.gateway.model.enums.*;
import com.review.gateway.repository.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import java.time.Instant;
import java.util.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.assertj.core.api.Assertions.*;

class PromptNotificationDeliveryTest {
    ReviewPromptNotificationRepository repository = mock(ReviewPromptNotificationRepository.class);
    ReviewRepository reviews = mock(ReviewRepository.class);
    GitLabClient gitlab = mock(GitLabClient.class);
    ReviewPromptNotification row;
    PromptNotificationService service;
    @BeforeEach void setup() {
        var props = new GatewayProperties();
        props.getNotification().setMaxBatchSize(1);
        var tx = mock(PlatformTransactionManager.class);
        when(tx.getTransaction(any())).thenAnswer(i -> new SimpleTransactionStatus());
        service = new PromptNotificationService(repository, reviews, gitlab, props, mock(JdbcTemplate.class), tx, mock(TaskScheduler.class));
        row = new ReviewPromptNotification(null, 1L, 2L, "abcdef123", NotificationType.ERROR, "body", "key", NotificationStatus.UNCERTAIN);
        when(repository.claimable(any(), eq(1))).thenReturn(List.of(row));
        when(repository.lockById(null)).thenReturn(Optional.of(row));
        when(gitlab.fetchNotificationHead(1L,2L)).thenReturn(Optional.of("abcdef123"));
        when(gitlab.currentWriteUserId()).thenReturn(Optional.of(7L));
    }
    @Test void lostResponseReconcilesOwnMarkerWithoutPosting() {
        when(gitlab.listMergedNotes(1L,2L)).thenReturn(Optional.of(List.of(note(7L))));
        service.deliverPending();
        assertThat(row.getStatus()).isEqualTo(NotificationStatus.SENT);
        assertThat(row.getGitLabNoteId()).isEqualTo(99L);
        verify(gitlab, never()).createMergedNote(any(),any(),any());
    }
    @Test void markerFromAnotherAuthorDoesNotConfirmDelivery() {
        when(gitlab.listMergedNotes(1L,2L)).thenReturn(Optional.of(List.of(note(8L))));
        when(gitlab.createMergedNote(1L,2L,"body")).thenReturn(Optional.of(100L));
        service.deliverPending();
        assertThat(row.getGitLabNoteId()).isEqualTo(100L);
        verify(gitlab).createMergedNote(1L,2L,"body");
    }
    @Test void incompleteHistoryNeverResends() {
        when(gitlab.listMergedNotes(1L,2L)).thenReturn(Optional.empty());
        service.deliverPending();
        assertThat(row.getStatus()).isEqualTo(NotificationStatus.UNCERTAIN);
        verify(gitlab,never()).createMergedNote(any(),any(),any());
    }
    @Test void rateLimitPreservesRetryAfter() {
        when(gitlab.currentWriteUserId()).thenThrow(new NotificationRateLimitedException(180));
        Instant before = Instant.now();
        service.deliverPending();
        assertThat(row.getStatus()).isEqualTo(NotificationStatus.UNCERTAIN);
        assertThat(row.getNextAttemptAt()).isAfterOrEqualTo(before.plusSeconds(180));
        verify(gitlab,never()).createMergedNote(any(),any(),any());
    }
    @Test void expiredLeaseCannotConfirmReconciledNote() {
        when(gitlab.listMergedNotes(1L,2L)).thenAnswer(i -> {
            row.setLeaseExpiresAt(Instant.now().minusSeconds(1));
            return Optional.of(List.of(note(7L)));
        });
        service.deliverPending();
        assertThat(row.getStatus()).isEqualTo(NotificationStatus.SENDING);
        assertThat(row.getGitLabNoteId()).isNull();
        verify(gitlab,never()).createMergedNote(any(),any(),any());
    }
    @Test void nearExpiredLeaseIsRenewedForFullPostWindow() {
        when(gitlab.listMergedNotes(1L, 2L)).thenAnswer(invocation -> {
            row.setLeaseExpiresAt(Instant.now().plusSeconds(1));
            return Optional.of(List.of());
        });
        when(gitlab.createMergedNote(1L, 2L, "body")).thenAnswer(invocation -> {
            assertThat(row.getLeaseExpiresAt()).isAfter(Instant.now().plusSeconds(110));
            return Optional.of(100L);
        });
        service.deliverPending();
        assertThat(row.getStatus()).isEqualTo(NotificationStatus.SENT);
        verify(gitlab).createMergedNote(1L, 2L, "body");
    }

    @Test void expiredLeaseCannotBeRenewedForPosting() {
        when(gitlab.listMergedNotes(1L, 2L)).thenAnswer(invocation -> {
            row.setLeaseExpiresAt(Instant.now().minusSeconds(1));
            return Optional.of(List.of());
        });
        service.deliverPending();
        verify(gitlab, never()).createMergedNote(any(), any(), any());
    }

    @Test void changedHeadDoesNotEnqueueError() {
        when(gitlab.fetchNotificationHead(1L, 2L)).thenReturn(Optional.of("different"));
        service.writeError(1L, 2L, "abcdef123", "PROMPT_CONFIG_INVALID", "fingerprint", "body");
        verify(gitlab).fetchNotificationHead(1L, 2L);
        verifyNoInteractions(repository);
    }

    private GitLabClient.MergedNote note(Long author) {
        return new GitLabClient.MergedNote(99L,PromptNotificationService.marker("key"),new GitLabClient.Author(author,"bot",true));
    }
}
