package com.review.gateway.repository;

import com.review.gateway.model.ReviewPromptNotification;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface ReviewPromptNotificationRepository extends JpaRepository<ReviewPromptNotification, Long> {
    @Query(value = """
        SELECT * FROM review_prompt_notifications
        WHERE ((status IN ('PENDING','UNCERTAIN') AND next_attempt_at <= :now)
          OR (status = 'SENDING' AND lease_expires_at <= :now))
        ORDER BY created_at LIMIT :batchSize FOR UPDATE SKIP LOCKED
        """, nativeQuery = true)
    List<ReviewPromptNotification> claimable(@Param("now") Instant now, @Param("batchSize") int batchSize);

    @Query(value = "SELECT * FROM review_prompt_notifications WHERE id = :id FOR UPDATE", nativeQuery = true)
    Optional<ReviewPromptNotification> lockById(@Param("id") Long id);

    Optional<ReviewPromptNotification> findByDedupKey(String dedupKey);

    @Query("SELECT count(n) FROM ReviewPromptNotification n WHERE n.reviewId = :reviewId AND n.type = 'START' AND n.status <> 'SENT'")
    long countUnconfirmedStart(@Param("reviewId") Long reviewId);

    @Query("SELECT count(n) FROM ReviewPromptNotification n WHERE n.reviewId = :reviewId AND n.type = 'START' AND n.status = 'SUPERSEDED'")
    long countSupersededStart(@Param("reviewId") Long reviewId);
}
