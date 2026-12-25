package com.ottproject.ottbackend.config;

import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.http.converter.FormHttpMessageConverter;
import org.springframework.security.oauth2.client.endpoint.DefaultAuthorizationCodeTokenResponseClient;
import org.springframework.security.oauth2.client.endpoint.OAuth2AccessTokenResponseClient;
import org.springframework.security.oauth2.client.endpoint.OAuth2AuthorizationCodeGrantRequest;
import org.springframework.security.oauth2.client.http.OAuth2ErrorResponseErrorHandler;
import org.springframework.security.oauth2.core.http.converter.OAuth2AccessTokenResponseHttpMessageConverter;
import org.springframework.web.client.RestTemplate;

/**
 * RestTemplate 설정 클래스
 *
 * 큰 흐름
 * - 외부 API 호출용 RestTemplate Bean 을 용도별로 나눈다.
 * - 하나를 공유하면 요청 경로가 수집 배치의 타임아웃을 그대로 물려받아 톰캣 스레드가 오래 묶인다.
 *
 * 빈 개요
 * - restTemplate: 애니 수집(TMDB/Jikan). 운영자가 직접 누르는 관리자 엔드포인트라 오래 걸려도 된다.
 * - turnstileRestTemplate: 로그인/인증코드 발송 경로의 사람 확인.
 * - paymentRestTemplate: 아임포트 결제 API 전체.
 * - socialLoginRestTemplate: 소셜 로그인의 회원 정보 조회.
 * - socialLoginTokenClient: 소셜 로그인의 토큰 교환. 스프링 시큐리티가 이 타입의 빈을 찾아 쓴다.
 */
@Configuration
public class RestTemplateConfig {

    /**
     * 수집용(TMDB/Jikan) — 기존 값 유지
     *
     * AdminAnimeController 의 관리자 엔드포인트에서 동기로 돈다. 톰캣 스레드를 쓰지만 사용자가
     * 기다리는 경로가 아니고(15일간 호출 2건), Jikan 은 레이트리밋 대기와 3회 재시도가 정상 동작이라
     * 짧게 잡으면 수집이 실패한다. 기존 빈 이름을 유지해 한정자 없는 주입이 이 빈으로 간다.
     */
    @Bean
    @Primary
    public RestTemplate restTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(10000); // 연결 타임아웃 10초
        factory.setReadTimeout(30000); // 읽기 타임아웃 30초

        return new RestTemplate(factory);
    }

    /**
     * Turnstile(사람 확인)용 — 요청 경로
     *
     * 실측: challenges.cloudflare.com/siteverify 34~52ms(표본 5). 검증 실패는 fail-closed 로
     * 401/403 이 되고 사용자가 다시 시도하면 되므로 짧게 잡아도 잃는 것이 없다.
     */
    @Bean
    public RestTemplate turnstileRestTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(2000); // 실측 TCP 연결 12~20ms
        factory.setReadTimeout(3000); // 실측 최대 52ms 대비 약 58배 여유

        return new RestTemplate(factory);
    }

    /**
     * 아임포트 결제용 — 요청 경로/웹훅/MQ 소비자/대사 배치가 공유
     *
     * 실측: api.iamport.kr 55~133ms(squid 접근로그 2건 + 직접 프로브 5건). 거의 모든 호출이
     * getToken 을 먼저 부르는 순차 2회라 30초면 한 번의 결제 확인이 스레드를 최대 60초 잡는다.
     * 타임아웃은 실패가 아니라 모호한 상태를 만들지만(ARCHITECTURE 5), 실측 최대의 75배라
     * 정상 호출이 잘릴 여지가 없어 대사 배치가 더 자주 돌 이유도 없다.
     */
    @Bean
    public RestTemplate paymentRestTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3000); // 실측 TCP 연결 11~20ms
        factory.setReadTimeout(10000); // 실측 최대 133ms 대비 약 75배 여유

        return new RestTemplate(factory);
    }

    /**
     * 소셜 로그인용 — 요청 경로
     *
     * 스프링 시큐리티의 기본 RestTemplate 에는 응답 제한 시간이 없어, 제공자가 답하지 않으면 톰캣 스레드가
     * 계속 묶인다. 시간을 넘기면 로그인 실패로 끝나고 사용자가 다시 시도하면 된다.
     * 오류 응답 처리기는 스프링 시큐리티 기본값과 같다. 제공자의 오류를 소셜 로그인 실패로 바꾼다.
     */
    @Bean
    public RestTemplate socialLoginRestTemplate() {
        RestTemplate restTemplate = new RestTemplate(socialLoginRequestFactory());
        restTemplate.setErrorHandler(new OAuth2ErrorResponseErrorHandler());
        return restTemplate;
    }

    /**
     * 소셜 로그인의 토큰 교환용
     *
     * 스프링 시큐리티 6.5 가 빈이 없을 때 쓰는 구현에 응답 제한 시간만 더한다. 변환기와 오류 처리기도 그 구현의
     * 기본값이다. 대체 구현(RestClient 기반)은 응답 해석이 달라질 수 있어 스프링 시큐리티 7 로 올릴 때 바꾼다.
     */
    @Bean
    @SuppressWarnings("removal")
    public OAuth2AccessTokenResponseClient<OAuth2AuthorizationCodeGrantRequest> socialLoginTokenClient() {
        RestTemplate restTemplate = new RestTemplate(
                List.of(new FormHttpMessageConverter(), new OAuth2AccessTokenResponseHttpMessageConverter()));
        restTemplate.setRequestFactory(socialLoginRequestFactory());
        restTemplate.setErrorHandler(new OAuth2ErrorResponseErrorHandler());

        DefaultAuthorizationCodeTokenResponseClient client = new DefaultAuthorizationCodeTokenResponseClient();
        client.setRestOperations(restTemplate);
        return client;
    }

    private static SimpleClientHttpRequestFactory socialLoginRequestFactory() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(2000);
        factory.setReadTimeout(5000);
        return factory;
    }
}
