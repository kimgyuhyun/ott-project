package com.ottproject.ottbackend.repository;

import com.ottproject.ottbackend.entity.EpisodeComment;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Repository;

/**
 * EpisodeCommentRepository
 *
 * 큰 흐름
 * - 에피소드 댓글 CUD를 제공하는 JPA 리포지토리.
 *
 * 메서드 개요
 * - findById: 비관적 락으로 단건 조회(수정 전 안전성)
 */
@Repository // 스프링 빈 등록
public interface EpisodeCommentRepository extends JpaRepository<EpisodeComment, Long> { // 기본 CUD 제공

    @Lock(LockModeType.PESSIMISTIC_WRITE) // 쓰기 락
    @NonNull
    Optional<EpisodeComment> findById(@NonNull Long id); // 파생 메서드 + @Lock로 대체
}
