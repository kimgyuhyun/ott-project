package com.ottproject.ottbackend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.ottproject.ottbackend.entity.AuthEvent;
import com.ottproject.ottbackend.enums.AuthEventType;
import com.ottproject.ottbackend.enums.AuthProvider;
import com.ottproject.ottbackend.repository.AuthEventRepository;
import com.ottproject.ottbackend.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

class AuthEventServiceTest {
    private final AuthEventRepository events = mock(AuthEventRepository.class);
    private final AuthEventService service = new AuthEventService(events, mock(UserRepository.class));
    private final Logger logger = (Logger) LoggerFactory.getLogger("AUTH_AUDIT");
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    @BeforeEach
    void attach() {
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(logs);
        logs.stop();
    }

    @ParameterizedTest
    @EnumSource(
            value = AuthEventType.class,
            names = {"LOGIN_SUCCESS", "LOGIN_FAIL"})
    void 로그인_원문은_저장하고_로그에서는_제외한다(AuthEventType type) {
        String reason = type == AuthEventType.LOGIN_FAIL ? "private detail" : null;
        service.record(type, AuthProvider.LOCAL, "test@example.org", "192.0.2.1", "agent", "session-secret", reason);

        var saved = ArgumentCaptor.forClass(AuthEvent.class);
        verify(events).save(saved.capture());
        assertThat(saved.getValue())
                .extracting("email", "ipAddress", "sessionId", "failReason")
                .containsExactly("test@example.org", "192.0.2.1", "session-secret", reason);
        assertThat(logs.list).singleElement().satisfies(log -> {
            assertThat(log.getFormattedMessage())
                    .contains(type.name(), "LOCAL")
                    .doesNotContain("test@example.org", "192.0.2.1", "session-secret", "private detail");
            assertThat(log.getThrowableProxy()).isNull();
        });
    }

    @Test
    void 저장_실패시_예외_메시지와_스택을_남기지_않는다() {
        when(events.save(any())).thenThrow(new IllegalStateException("session-secret"));
        service.record(AuthEventType.LOGIN_FAIL, null, "test@example.org", null, null, null, null);

        assertThat(logs.list).singleElement().satisfies(log -> {
            assertThat(log.getFormattedMessage())
                    .contains("LOGIN_FAIL", "IllegalStateException")
                    .doesNotContain("test@example.org", "session-secret");
            assertThat(log.getThrowableProxy()).isNull();
        });
    }
}
