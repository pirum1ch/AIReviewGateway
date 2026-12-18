package com.review.gateway.repository;

import com.review.gateway.AbstractPostgresIntegrationTest;
import com.review.gateway.model.Review;
import com.review.gateway.model.ReviewPromptNotification;
import com.review.gateway.model.enums.NotificationStatus;
import com.review.gateway.model.enums.NotificationType;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReviewPromptNotificationRepositoryIntegrationTest extends AbstractPostgresIntegrationTest {
    @Autowired ReviewPromptNotificationRepository repository;
    @Autowired TestEntityManager em;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactionManager;
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    @org.springframework.transaction.annotation.Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    void competingClaimTransactionSkipsLockedNotification() {
        var row = new ReviewPromptNotification(null, 991L, 992L, "head", NotificationType.ERROR,
                "safe", "concurrent-claim", NotificationStatus.PENDING);
        row.setNextAttemptAt(NOW);
        repository.saveAndFlush(row);
        var tx = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        try {
            tx.executeWithoutResult(first -> {
                assertThat(repository.claimable(NOW, 20)).extracting(ReviewPromptNotification::getId).contains(row.getId());
                tx.executeWithoutResult(second ->
                        assertThat(repository.claimable(NOW, 20)).extracting(ReviewPromptNotification::getId).doesNotContain(row.getId()));
            });
            tx.executeWithoutResult(next ->
                    assertThat(repository.claimable(NOW, 20)).extracting(ReviewPromptNotification::getId).contains(row.getId()));
        } finally {
            repository.deleteById(row.getId());
        }
    }

    private ReviewPromptNotification error(String key, NotificationStatus status, Instant due) {
        var row = new ReviewPromptNotification(null, 1L, 2L, "head", NotificationType.ERROR,
                "safe body", key, status);
        row.setNextAttemptAt(due);
        return em.persistAndFlush(row);
    }

    @Test void claimsDueAndExpiredLeasesButNotFutureOrTerminalRows() {
        var pending = error("pending", NotificationStatus.PENDING, NOW);
        var uncertain = error("uncertain", NotificationStatus.UNCERTAIN, NOW.minusSeconds(1));
        var expired = error("expired", NotificationStatus.SENDING, null);
        expired.setLeaseExpiresAt(NOW);
        var leased = error("leased", NotificationStatus.SENDING, NOW.minusSeconds(1));
        leased.setLeaseExpiresAt(NOW.plusSeconds(1));
        error("future", NotificationStatus.PENDING, NOW.plusSeconds(1));
        error("sent", NotificationStatus.SENT, NOW.minusSeconds(1));
        error("superseded", NotificationStatus.SUPERSEDED, NOW.minusSeconds(1));
        em.flush();
        assertThat(repository.claimable(NOW, 20)).extracting(ReviewPromptNotification::getId)
                .containsExactlyInAnyOrder(pending.getId(), uncertain.getId(), expired.getId());
        assertThat(repository.claimable(NOW, 1)).hasSize(1);
    }

    @Test void findsDedupAndLocksExistingRow() {
        var row = error("identity", NotificationStatus.PENDING, NOW);
        em.clear();
        assertThat(repository.findByDedupKey("identity")).get().extracting(ReviewPromptNotification::getId).isEqualTo(row.getId());
        assertThat(repository.lockById(row.getId())).isPresent();
        assertThat(repository.lockById(Long.MAX_VALUE)).isEmpty();
    }

    @Test void publicationRemainsBlockedUntilStartIsConfirmed() {
        var review = em.persistAndFlush(new Review(1L, 2L, "head", "base", "v1", 10));
        var row = em.persistAndFlush(new ReviewPromptNotification(review.getId(), 1L, 2L, "head",
                NotificationType.START, "safe", "start/" + review.getId(), NotificationStatus.PENDING));
        for (var status : NotificationStatus.values()) {
            row.setStatus(status);
            em.flush();
            assertThat(repository.countUnconfirmedStart(review.getId())).as("status %s", status)
                    .isEqualTo(status == NotificationStatus.SENT ? 0 : 1);
        }
        assertThat(repository.countUnconfirmedStart(Long.MAX_VALUE)).isZero();
    }

    @Test void completedNotificationStillReservesDedupKey() {
        error("same", NotificationStatus.SENT, NOW);
        assertThatThrownBy(() -> error("same", NotificationStatus.PENDING, NOW)).isInstanceOf(RuntimeException.class);
    }

    @Test void startCannotExistWithoutReview() {
        assertThatThrownBy(() -> em.persistAndFlush(new ReviewPromptNotification(null, 1L, 2L, "head",
                NotificationType.START, "safe", "bad-start", NotificationStatus.PENDING)))
                .isInstanceOf(RuntimeException.class);
    }
}
