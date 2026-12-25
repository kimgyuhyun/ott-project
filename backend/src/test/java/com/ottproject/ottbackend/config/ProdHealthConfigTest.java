package com.ottproject.ottbackend.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.actuate.autoconfigure.amqp.RabbitHealthContributorAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** 운영 설정 파일(application-prod.yml)을 읽었을 때 상태 확인에 무엇이 들어가는지 본다. */
class ProdHealthConfigTest {
    private final ApplicationContextRunner prod = new ApplicationContextRunner()
            .withPropertyValues("spring.profiles.active=prod")
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withConfiguration(AutoConfigurations.of(RabbitHealthContributorAutoConfiguration.class))
            .withBean(RabbitTemplate.class, () -> mock(RabbitTemplate.class));

    @Test
    void rabbitOutageDoesNotAffectHealth() {
        prod.run(context -> {
            assertThat(context.getEnvironment().getProperty("server.tomcat.keep-alive-timeout"))
                    .isEqualTo("60s"); // 운영 설정에만 있는 값
            assertThat(context).doesNotHaveBean("rabbitHealthContributor");
        });
    }

    @Test
    void rabbitHealthWouldBeRegisteredWithoutTheSetting() {
        prod.withPropertyValues("management.health.rabbit.enabled=true")
                .run(context -> assertThat(context).hasBean("rabbitHealthContributor"));
    }
}
