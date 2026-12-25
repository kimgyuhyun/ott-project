package com.ottproject.ottbackend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verifyNoInteractions;

import com.ottproject.ottbackend.config.RestTemplateConfig;
import com.ottproject.ottbackend.entity.User;
import com.ottproject.ottbackend.repository.SocialAccountRepository;
import com.ottproject.ottbackend.repository.UserRepository;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.oauth2.client.endpoint.OAuth2AccessTokenResponseClient;
import org.springframework.security.oauth2.client.endpoint.OAuth2AuthorizationCodeGrantRequest;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserRequest;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthorizationException;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationExchange;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationResponse;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 소셜 제공자가 느리거나 멈췄을 때의 규칙
 *
 * 지키려는 규칙
 * - 제공자의 응답을 기다리는 동안 DB 트랜잭션을 열어 두지 않는다. 열어 두면 제공자 하나가 멈췄을 때
 *   로그인 요청이 DB 커넥션을 모두 쥐어 상관없는 화면까지 멈춘다.
 * - 회원을 찾고 만드는 부분은 하나의 트랜잭션이다.
 * - 제공자가 답하지 않으면 정해진 시간 안에 로그인 실패로 끝난다(토큰 교환과 회원 정보 조회 둘 다).
 * - 제공자가 오류로 답하면 소셜 로그인 실패로 처리한다.
 *
 * 제공자 자리에 이 PC 안의 HTTP 서버를 둔다. 트랜잭션 경계는 프록시가 정하므로 스프링 컨텍스트로 확인한다.
 */
@SpringJUnitConfig(
        classes = {RestTemplateConfig.class, OAuth2UserService.class, OAuth2ProviderCallTest.Transactions.class})
class OAuth2ProviderCallTest {

    /** 응답 제한 시간(연결 2초, 읽기 5초)보다 넉넉한 상한 */
    private static final Duration GIVES_UP_WITHIN = Duration.ofSeconds(12);

    private static final String EMAIL = "member@example.com";

    @Configuration
    @EnableTransactionManagement(proxyTargetClass = true) // 스프링 부트 기본값과 같게 클래스 프록시로 둔다
    static class Transactions {
        /** 지금 열려 있는 트랜잭션 수. 제공자 쪽 스레드에서도 읽는다. */
        static final AtomicInteger OPEN = new AtomicInteger();

        @Bean
        PlatformTransactionManager transactionManager() {
            return new AbstractPlatformTransactionManager() {
                @Override
                protected Object doGetTransaction() {
                    return new Object();
                }

                @Override
                protected void doBegin(Object transaction, TransactionDefinition definition) {
                    OPEN.incrementAndGet();
                }

                @Override
                protected void doCommit(DefaultTransactionStatus status) {}

                @Override
                protected void doRollback(DefaultTransactionStatus status) {}

                @Override
                protected void doCleanupAfterCompletion(Object transaction) {
                    OPEN.decrementAndGet();
                }
            };
        }

        @Bean
        TransactionTemplate transactionTemplate(PlatformTransactionManager transactionManager) {
            return new TransactionTemplate(transactionManager);
        }
    }

    @MockitoBean
    private UserRepository userRepository;

    @MockitoBean
    private SocialAccountRepository socialAccountRepository;

    @Autowired
    private OAuth2UserService oAuth2UserService;

    @Autowired(required = false)
    private OAuth2AccessTokenResponseClient<OAuth2AuthorizationCodeGrantRequest> tokenClient;

    private final CountDownLatch testDone = new CountDownLatch(1);
    private final AtomicInteger openDuringCall = new AtomicInteger(-1);
    private ExecutorService executor;
    private HttpServer provider;

    @BeforeEach
    void startProvider() throws IOException {
        Transactions.OPEN.set(0);
        executor = Executors.newCachedThreadPool();
        provider = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        provider.setExecutor(executor);
        respond("/me", 200, "{\"sub\":\"google-1\",\"email\":\"" + EMAIL + "\",\"name\":\"회원\"}");
        respond("/token", 200, "{\"access_token\":\"issued\",\"token_type\":\"bearer\",\"expires_in\":60}");
        respond("/error", 400, "{\"error\":\"invalid_grant\"}");
        provider.createContext("/silent", exchange -> {
            try {
                testDone.await(); // 연결은 받고 답하지 않는다
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
        provider.start();
    }

    @AfterEach
    void stopProvider() {
        testDone.countDown();
        provider.stop(0);
        executor.shutdownNow();
    }

    @Test
    @DisplayName("회원 정보를 받아 오는 동안에는 트랜잭션이 없고, 회원을 찾고 만들 때는 있다")
    void callsProviderOutsideTransaction() {
        AtomicInteger repositoryCallsInTransaction = new AtomicInteger();
        given(userRepository.save(any())).willAnswer(call -> {
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
                repositoryCallsInTransaction.incrementAndGet();
            }
            return call.<User>getArgument(0);
        });
        given(socialAccountRepository.save(any())).willAnswer(call -> {
            if (TransactionSynchronizationManager.isActualTransactionActive()) {
                repositoryCallsInTransaction.incrementAndGet();
            }
            return call.getArgument(0);
        });

        var user = oAuth2UserService.loadUser(userRequest("/me"));

        assertThat(openDuringCall).as("제공자가 답하는 동안 열린 트랜잭션").hasValue(0);
        assertThat(repositoryCallsInTransaction).as("트랜잭션 안에서 저장한 회원과 소셜 연동").hasValue(2);
        assertThat(user.<String>getAttribute("userEmail")).isEqualTo(EMAIL);
        assertThat(user.<Boolean>getAttribute("isNewUser")).as("새로 만든 회원 표시").isTrue();
        assertThat(Transactions.OPEN).as("끝난 뒤 열린 트랜잭션").hasValue(0);
    }

    @Test
    @DisplayName("회원 정보 조회에 제공자가 답하지 않으면 정해진 시간 안에 로그인 실패로 끝난다")
    void userInfoGivesUp() {
        assertTimeoutPreemptively(
                GIVES_UP_WITHIN, () -> assertThatThrownBy(() -> oAuth2UserService.loadUser(userRequest("/silent")))
                        .isInstanceOf(OAuth2AuthenticationException.class));
        verifyNoInteractions(userRepository, socialAccountRepository);
    }

    @Test
    @DisplayName("토큰 교환에 제공자가 답하지 않으면 정해진 시간 안에 로그인 실패로 끝난다")
    void tokenExchangeGivesUp() {
        assertThat(tokenClient).as("제한 시간을 둔 토큰 교환 클라이언트").isNotNull();
        assertTimeoutPreemptively(
                GIVES_UP_WITHIN, () -> assertThatThrownBy(() -> tokenClient.getTokenResponse(grantRequest("/silent")))
                        .isInstanceOf(OAuth2AuthorizationException.class));
    }

    @Test
    @DisplayName("제공자가 토큰을 주면 읽는다")
    void readsToken() {
        assertThat(tokenClient).isNotNull();
        assertThat(tokenClient
                        .getTokenResponse(grantRequest("/token"))
                        .getAccessToken()
                        .getTokenValue())
                .isEqualTo("issued");
    }

    @Test
    @DisplayName("제공자가 오류로 답하면 소셜 로그인 실패로 처리한다")
    void providerErrorBecomesLoginFailure() {
        assertThat(tokenClient).isNotNull();
        assertThatThrownBy(() -> oAuth2UserService.loadUser(userRequest("/error")))
                .isInstanceOf(OAuth2AuthenticationException.class);
        assertThatThrownBy(() -> tokenClient.getTokenResponse(grantRequest("/error")))
                .isInstanceOfSatisfying(OAuth2AuthorizationException.class, e -> assertThat(
                                e.getError().getErrorCode())
                        .as("제공자가 준 오류 코드")
                        .isEqualTo("invalid_grant"));
    }

    private void respond(String path, int status, String json) {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        provider.createContext(path, exchange -> {
            openDuringCall.set(Transactions.OPEN.get());
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
    }

    private ClientRegistration registration(String path) {
        String url = "http://127.0.0.1:" + provider.getAddress().getPort() + path;
        return ClientRegistration.withRegistrationId("google")
                .clientId("test")
                .clientSecret("test")
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri("http://localhost/callback")
                .authorizationUri(url)
                .tokenUri(url)
                .userInfoUri(url)
                .userNameAttributeName("sub")
                .build();
    }

    private OAuth2UserRequest userRequest(String path) {
        Instant now = Instant.now();
        return new OAuth2UserRequest(
                registration(path),
                new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "issued", now, now.plusSeconds(60)));
    }

    private OAuth2AuthorizationCodeGrantRequest grantRequest(String path) {
        ClientRegistration registration = registration(path);
        return new OAuth2AuthorizationCodeGrantRequest(
                registration,
                new OAuth2AuthorizationExchange(
                        OAuth2AuthorizationRequest.authorizationCode()
                                .clientId("test")
                                .authorizationUri(
                                        registration.getProviderDetails().getAuthorizationUri())
                                .redirectUri("http://localhost/callback")
                                .state("state")
                                .build(),
                        OAuth2AuthorizationResponse.success("code")
                                .redirectUri("http://localhost/callback")
                                .state("state")
                                .build()));
    }
}
