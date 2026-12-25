package com.ottproject.ottbackend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.BDDMockito.willThrow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ottproject.ottbackend.controller.EpisodeController;
import com.ottproject.ottbackend.dto.EpisodeProgressFlushDto;
import com.ottproject.ottbackend.dto.PaymentCheckoutCreateRequestDto;
import com.ottproject.ottbackend.entity.Anime;
import com.ottproject.ottbackend.entity.EntityTestFixtures;
import com.ottproject.ottbackend.entity.Episode;
import com.ottproject.ottbackend.entity.MembershipPlan;
import com.ottproject.ottbackend.entity.Money;
import com.ottproject.ottbackend.entity.User;
import com.ottproject.ottbackend.enums.AnimeStatus;
import com.ottproject.ottbackend.exception.ConcurrentStreamLimitException;
import com.ottproject.ottbackend.mybatis.PlayerProgressQueryMapper;
import com.ottproject.ottbackend.repository.AnimeRepository;
import com.ottproject.ottbackend.repository.EpisodeRepository;
import com.ottproject.ottbackend.repository.MembershipPlanRepository;
import com.ottproject.ottbackend.repository.MyBatisSliceTestSupport;
import com.ottproject.ottbackend.repository.UserRepository;
import com.ottproject.ottbackend.util.SecurityUtil;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 유료 회차를 재생한 결제는 환불되지 않는다 (실제 PostgreSQL, 마이그레이션 스키마, 실제 커밋)
 *
 * 재생은 컨트롤러의 재생 주소 발급으로 만든다. 권한 확인·동시 시청 자리·주소 서명만 목이다.
 * 진행률은 화면이 보내고 사용자가 지울 수 있는 값이라, 진행률이 없거나 지워져도 판정이 같아야 한다.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({
    MyBatisSliceTestSupport.class,
    MembershipCommandService.class,
    MembershipEligibilityService.class,
    RecurringBillingService.class,
    BillingAttemptRecorder.class,
    PaymentCommandService.class,
    PlayerProgressReadService.class,
    PaidPlaybackService.class,
    RecentAnimeService.class,
    EpisodeController.class
})
@Testcontainers(disabledWithoutDocker = true)
@Tag("testcontainers")
@TestPropertySource(
        properties = {
            "spring.flyway.enabled=true",
            "payments.test-amount=0",
            "spring.jpa.hibernate.ddl-auto=validate",
            "spring.jpa.properties.hibernate.session_factory.interceptor="
                    + "com.ottproject.ottbackend.repository.SliceAuditTimestampInterceptor"
        })
@Transactional(propagation = Propagation.NOT_SUPPORTED) // 실제 커밋으로 본다
class RefundAfterPlaybackTest {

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

    @TestConfiguration
    static class SliceBeans {
        @Bean
        SimpleMeterRegistry meterRegistry() {
            return new SimpleMeterRegistry();
        }

        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper().findAndRegisterModules();
        }
    }

    @Autowired
    private EpisodeController episodeController;

    @Autowired
    private PaymentCommandService paymentCommandService;

    @Autowired
    private PaidPlaybackService paidPlaybackService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private RecentAnimeService recentAnimeService;

    @Autowired
    private PlayerProgressQueryMapper progressQueryMapper;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private MembershipPlanRepository planRepository;

    @Autowired
    private AnimeRepository animeRepository;

    @Autowired
    private EpisodeRepository episodeRepository;

    @Autowired
    private JdbcTemplate jdbc;

    @MockitoBean
    private PaymentGateway paymentGateway;

    @MockitoBean
    private MembershipNotificationService notificationService;

    @MockitoBean
    private BillingRetryPublisher billingRetryPublisher;

    @MockitoBean
    private PaymentMethodService paymentMethodService;

    @MockitoBean
    private ProgressBufferService progressBuffer;

    @MockitoBean
    private PlayerService playerService;

    @MockitoBean
    private PlaybackSlotService slots;

    @MockitoBean
    private SecurityUtil securityUtil;

    private final MockHttpSession session = new MockHttpSession();
    private String basic;
    private Long userId;
    private Long paymentId;
    private Anime anime;
    private Long thirdEpisode;
    private Long fourthEpisode;

    @BeforeEach
    void paidMember() {
        jdbc.execute("TRUNCATE users, plans, idempotency_keys, outbox_events, anime RESTART IDENTITY CASCADE");
        basic = planRepository
                .save(MembershipPlan.createBasicPlan("Basic", "설명", new Money(9900L, "KRW"), 1))
                .getCode();
        willAnswer(inv -> {
                    PaymentGateway.CheckoutSession checkoutSession = new PaymentGateway.CheckoutSession();
                    checkoutSession.sessionId = "order_" + UUID.randomUUID();
                    return checkoutSession;
                })
                .given(paymentGateway)
                .createCheckoutSession(any(), any(), any(), any(), any(), anyLong());
        given(paymentGateway.verifyPayment(any(), any(), anyLong())).willReturn(true);
        given(paymentGateway.issueRefund(any(), anyLong())).willAnswer(inv -> new PaymentGateway.RefundResult());

        userId = userRepository
                .save(User.createLocalUser("viewer@example.com", "encoded", "테스터"))
                .getId();
        paymentId = pay();
        anime = animeRepository.save(anime());
        thirdEpisode = episodeRepository.save(episode(anime, 3)).getId();
        fourthEpisode = episodeRepository.save(episode(anime, 4)).getId();

        given(securityUtil.getCurrentUserIdOrNull(any())).willReturn(userId);
        given(playerService.canStream(any(), any())).willReturn(true);
        given(playerService.getStreamUrl(any(), any())).willReturn("https://example.com/master.m3u8");
    }

    enum HideProgress {
        NOT_SAVED_YET,
        DELETE_FROM_BINGE,
        REWIND_TO_ZERO
    }

    @ParameterizedTest
    @EnumSource(HideProgress.class)
    @DisplayName("결제 뒤 4화를 재생했으면 진행률이 없거나 지우거나 되감아도 환불이 거절된다")
    void playedPaidEpisodeBlocksRefund(HideProgress how) {
        play(fourthEpisode);
        switch (how) {
            case NOT_SAVED_YET -> {}
            case DELETE_FROM_BINGE -> {
                progress(fourthEpisode, 1300);
                recentAnimeService.deleteFromBinge(userId, anime.getId());
            }
            case REWIND_TO_ZERO -> {
                progress(fourthEpisode, 1300);
                progress(fourthEpisode, 0);
            }
        }

        assertThat(status(this::refund)).isEqualTo(400);
        assertThat(refundKeys()).as("거절된 요청은 환불권을 선점한 채 남지 않는다").isZero();
    }

    @Test
    @DisplayName("결제 뒤 1~3화만 재생했으면 환불된다")
    void freeEpisodeDoesNotBlockRefund() {
        play(thirdEpisode);

        assertThat(status(this::refund)).isEqualTo(200);
        assertThat(paymentStatus()).isEqualTo("REFUNDED");
    }

    @Test
    @DisplayName("4화 재생이 결제 전에만 있었으면 환불된다")
    void playbackBeforePaymentDoesNotBlockRefund() {
        play(fourthEpisode);
        assertThat(status(this::refund)).as("재생 전에 낸 결제").isEqualTo(400);

        jdbc.update( // 해지한 구독이 끝난 뒤 다시 결제
                "update subscriptions set end_at = ?, auto_renew = false, cancel_at_period_end = true",
                LocalDateTime.now().minusMinutes(1));
        paymentId = pay();

        assertThat(status(this::refund)).as("재생 뒤에 낸 결제").isEqualTo(200);
    }

    @Test
    @DisplayName("권한이 없거나 동시 시청 한도로 거절된 재생은 시청으로 세지 않는다")
    void rejectedPlaybackDoesNotBlockRefund() {
        given(playerService.canStream(userId, fourthEpisode)).willReturn(false);
        assertThat(playStatus(fourthEpisode)).isEqualTo(403);
        given(playerService.canStream(userId, fourthEpisode)).willReturn(true);
        willThrow(new ConcurrentStreamLimitException(1)).given(slots).acquire(any(), any(), any());
        assertThat(catchThrowable(() -> play(fourthEpisode))).isInstanceOf(ConcurrentStreamLimitException.class);

        assertThat(status(this::refund)).isEqualTo(200);
    }

    @Test
    @DisplayName("환불을 처리하는 동안 4화 재생은 거절되고, 그 요청은 시청으로 세지 않는다")
    void playbackDuringRefundIsRejectedAndNotCounted() {
        given(paymentGateway.issueRefund(any(), anyLong())).willAnswer(inv -> {
            assertThat(playStatus(fourthEpisode)).isEqualTo(403);
            assertThat(playStatus(thirdEpisode)).isEqualTo(200);
            throw new IllegalStateException("결제사 응답 없음");
        });
        assertThat(status(this::refund)).isEqualTo(500);
        assertThat(playStatus(fourthEpisode)).as("환불 결과를 모르는 동안").isEqualTo(403);

        given(paymentGateway.findRefundStatus(any(), any())).willReturn(PaymentGateway.RefundStatus.NOT_REFUNDED);
        paymentCommandService.reconcileRefundClaim("payment.refund:" + paymentId);
        willAnswer(inv -> new PaymentGateway.RefundResult())
                .given(paymentGateway)
                .issueRefund(any(), anyLong());

        assertThat(status(this::refund)).isEqualTo(200);
        assertThat(playStatus(fourthEpisode)).as("권한 확인을 통과한 뒤 환불이 끝난 요청").isEqualTo(403);
    }

    @ParameterizedTest(name = "이전 재생 기록 있음={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("재생 기록이 커밋되기 전에 온 환불 요청은 기다렸다가 거절된다")
    void refundWaitsForPlaybackInProgress(boolean playedBeforePayment) throws Exception {
        givenPlayedBeforePayment(playedBeforePayment);

        int refundStatus = runWhileUncommitted(
                () -> paidPlaybackService.record(userId, fourthEpisode),
                () -> status(() -> paymentCommandService.claimRefund(userId, paymentId)));

        assertThat(refundStatus).isEqualTo(400);
    }

    @ParameterizedTest(name = "이전 재생 기록 있음={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("환불 선점이 커밋되기 전에 온 재생 요청은 기다렸다가 거절된다")
    void playbackWaitsForRefundClaimInProgress(boolean playedBeforePayment) throws Exception {
        givenPlayedBeforePayment(playedBeforePayment);

        int playStatus = runWhileUncommitted(
                () -> paymentCommandService.claimRefund(userId, paymentId), () -> playStatus(fourthEpisode));

        assertThat(playStatus).isEqualTo(403);
    }

    @Test
    @DisplayName("재생 기록이 있는 사용자도 삭제할 수 있다")
    void userWithPlaybackCanBeDeleted() {
        play(fourthEpisode);
        assertThat(jdbc.queryForObject("select count(*) from paid_playbacks", Integer.class))
                .isEqualTo(1);

        jdbc.update("delete from users where id = ?", userId);

        assertThat(jdbc.queryForObject("select count(*) from paid_playbacks", Integer.class))
                .isZero();
    }

    /** 행이 이미 있으면 갱신끼리, 없으면 삽입끼리 부딪혀 기다리는 이유가 다르다. */
    private void givenPlayedBeforePayment(boolean played) {
        if (played) {
            jdbc.update(
                    "insert into paid_playbacks (user_id, last_played_at) values (?, ?)",
                    userId,
                    LocalDateTime.now().minusDays(1));
        }
    }

    /** first 를 커밋하지 않은 채 second 를 다른 스레드에서 시작하고, second 가 락을 기다리는 것을 본 뒤 커밋한다. */
    private int runWhileUncommitted(Runnable first, Callable<Integer> second) throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Integer> result = new TransactionTemplate(transactionManager).execute(tx -> {
                first.run();
                Future<Integer> waiting = pool.submit(second);
                await().atMost(Duration.ofSeconds(4))
                        .until(() -> jdbc.queryForObject(
                                        "select count(*) from pg_stat_activity where wait_event_type = 'Lock'",
                                        Integer.class)
                                > 0);
                return waiting;
            });
            return result.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    private Long pay() {
        PaymentCheckoutCreateRequestDto request = new PaymentCheckoutCreateRequestDto();
        request.planCode = basic;
        request.paymentService = "kakao";
        request.idempotencyKey = UUID.randomUUID().toString();
        Long id = paymentCommandService.checkout(userId, request).paymentId;
        paymentCommandService.completePayment(userId, id, "imp_" + id);
        return id;
    }

    private void play(Long episodeId) {
        assertThat(episodeController
                        .getStreamUrl(episodeId, null, session)
                        .getStatusCode()
                        .value())
                .isEqualTo(200);
    }

    private int playStatus(Long episodeId) {
        try {
            return episodeController
                    .getStreamUrl(episodeId, null, session)
                    .getStatusCode()
                    .value();
        } catch (ResponseStatusException e) {
            return e.getStatusCode().value();
        }
    }

    private void refund() {
        paymentCommandService.refundIfEligible(userId, paymentId);
    }

    private String paymentStatus() {
        return jdbc.queryForObject("select status from payments where id = ?", String.class, paymentId);
    }

    private Integer refundKeys() {
        return jdbc.queryForObject(
                "select count(*) from idempotency_keys where key_value = 'payment.refund:' || ?",
                Integer.class,
                paymentId);
    }

    /** 응답 상태 코드. 예외가 없으면 200, 상태가 없는 예외면 500. */
    private int status(Runnable call) {
        Throwable thrown = catchThrowable(call::run);
        if (thrown == null) {
            return 200;
        }
        return thrown instanceof ResponseStatusException e ? e.getStatusCode().value() : 500;
    }

    private void progress(Long episodeId, int positionSec) {
        progressQueryMapper.upsertProgressBatch(List.of(EpisodeProgressFlushDto.builder()
                .userId(userId)
                .episodeId(episodeId)
                .positionSec(positionSec)
                .durationSec(1400)
                .updatedAt(LocalDateTime.now())
                .build()));
    }

    private Anime anime() {
        Anime anime = EntityTestFixtures.emptyAnime();
        anime.setTitle("작품");
        anime.setStatus(AnimeStatus.ONGOING);
        anime.setAgeRating("ALL");
        anime.setIsExclusive(false);
        anime.setIsNew(false);
        anime.setIsPopular(false);
        anime.setIsCompleted(false);
        anime.setIsSubtitle(true);
        anime.setIsDub(false);
        anime.setIsSimulcast(false);
        anime.setIsActive(true);
        anime.setCurated(false);
        anime.setCurrentEpisodes(0);
        anime.setCreatedAt(LocalDateTime.now());
        anime.setUpdatedAt(LocalDateTime.now());
        return anime;
    }

    private Episode episode(Anime anime, int number) {
        Episode episode = EntityTestFixtures.emptyEpisode();
        episode.setAnime(anime);
        episode.setEpisodeNumber(number);
        episode.setTitle(number + "화");
        episode.setThumbnailUrl("https://example.com/thumb.jpg");
        episode.setVideoUrl("https://example.com/video.m3u8");
        episode.setIsActive(true);
        episode.setIsReleased(true);
        episode.setCreatedAt(LocalDateTime.now());
        episode.setUpdatedAt(LocalDateTime.now());
        return episode;
    }
}
