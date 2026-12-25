package com.ottproject.ottbackend.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ottproject.ottbackend.entity.User;
import com.ottproject.ottbackend.repository.MyBatisSliceTestSupport;
import com.ottproject.ottbackend.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 답글을 달면 원댓글 작성자에게 알림이 저장되는지 확인한다 (실제 PostgreSQL, 실제 커밋)
 *
 * - 답글과 알림은 서로 다른 트랜잭션에서 저장된다. 답글이 저장되는 중에 만든 알림이 실제로 남는지는 목으로 볼 수 없다.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE) // 컨테이너 URL 을 쓰기 위해 자동 대체를 끈다
@Import({
    MyBatisSliceTestSupport.class,
    ReviewCommentsService.class,
    EpisodeCommentsService.class,
    NotificationTriggerService.class,
    NotificationService.class,
    ObjectMapper.class
})
@Testcontainers(disabledWithoutDocker = true)
@Tag("testcontainers") // testFast 가 제외하는 태그. 컨테이너를 띄우는 값이 비싸서 편집 직후 되먹임용 실행에서는 뺀다.
@TestPropertySource(
        properties = {
            "spring.flyway.enabled=true",
            "spring.jpa.hibernate.ddl-auto=validate",
            "spring.jpa.properties.hibernate.session_factory.interceptor=com.ottproject.ottbackend.repository.SliceAuditTimestampInterceptor"
        })
@Transactional(propagation = Propagation.NOT_SUPPORTED) // 서비스가 자기 트랜잭션으로 실제 커밋하게 한다
class ReplyNotificationTest {

    @Container
    @SuppressWarnings("resource") // 컨테이너 수명은 Testcontainers 가 관리한다
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
    }

    @Autowired
    private ReviewCommentsService reviewCommentsService;

    @Autowired
    private EpisodeCommentsService episodeCommentsService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private JdbcTemplate jdbc;

    private Long reviewId;
    private Long episodeId;
    private Long reviewer;
    private Long commenter;
    private Long replier;

    @BeforeEach
    void setUp() {
        jdbc.execute("truncate table notifications, comments, episode_comments, reviews, users cascade");
        reviewer = user("reviewer");
        commenter = user("commenter");
        replier = user("replier");
        episodeId = jdbc.queryForObject("select min(id) from episodes", Long.class);
        reviewId = jdbc.queryForObject(
                "insert into reviews (user_id, ani_id, content, status, created_at, updated_at)"
                        + " select ?, anime_id, '리뷰', 'ACTIVE', now(), now() from episodes where id = ? returning id",
                Long.class,
                reviewer,
                episodeId);
    }

    @Test
    @DisplayName("리뷰 댓글에 답글을 달면 원댓글 작성자와 리뷰 작성자에게 하나씩 간다")
    void reviewReplyNotifiesParentAndReviewer() {
        Long commentId = reviewCommentsService.create(commenter, reviewId, null, "댓글");
        clearNotifications(); // 댓글이 리뷰 작성자에게 보낸 알림

        reviewCommentsService.createReply(replier, commentId, "답글");

        assertThat(notificationCount(commenter)).isEqualTo(1);
        assertThat(notificationCount(reviewer)).isEqualTo(1);
        assertThat(notificationCount(replier)).isZero();
    }

    @Test
    @DisplayName("리뷰 작성자가 원댓글 작성자이기도 하면 알림은 하나만 간다")
    void sameParentAndReviewerGetsOneNotification() {
        Long commentId = reviewCommentsService.create(reviewer, reviewId, null, "내 리뷰에 단 댓글");

        reviewCommentsService.createReply(replier, commentId, "답글");

        assertThat(notificationCount(reviewer)).isEqualTo(1);
    }

    @Test
    @DisplayName("회차 댓글에 답글을 달면 원댓글 작성자에게 가고, 자기 댓글에 단 답글은 알리지 않는다")
    void episodeReplyNotifiesParent() {
        Long commentId = episodeCommentsService.create(commenter, episodeId, null, "댓글");

        episodeCommentsService.createReply(commenter, commentId, "내가 단 답글");
        assertThat(notificationCount(commenter)).isZero();

        episodeCommentsService.createReply(replier, commentId, "답글");
        assertThat(notificationCount(commenter)).isEqualTo(1);
    }

    private Long user(String name) {
        return userRepository
                .save(User.createLocalUser(name + "@example.com", "encoded", name))
                .getId();
    }

    private void clearNotifications() {
        jdbc.update("delete from notifications");
    }

    private int notificationCount(Long userId) {
        return jdbc.queryForObject("select count(*) from notifications where user_id = ?", Integer.class, userId);
    }
}
