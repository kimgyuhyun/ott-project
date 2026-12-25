package com.ottproject.ottbackend.config;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.ConsumerAwareRecordRecoverer;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

/**
 * Kafka 설정 클래스
 *
 * 큰 흐름
 * - 결제 성공 이벤트 토픽과 DLT(Dead Letter Topic)를 선언한다(KafkaAdmin 이 자동 생성).
 * - 컨슈머 처리 실패 시 고정 백오프로 재시도한 뒤, 소진되면 DLT 로 이관하는 공통 에러 핸들러를 등록한다.
 *   (스프링 부트가 CommonErrorHandler 빈을 자동 구성 리스너 팩토리에 주입한다.)
 *
 * 참고
 * - 단일 브로커(KRaft)라 복제 계수는 1. 파티션은 3(사용자 키 기반 병렬성/순서 보장 데모용).
 * - DeadLetterPublishingRecoverer 목적지를 원본 토픽명 + ".DLT", 동일 파티션으로 명시한다.
 */
@Configuration
public class KafkaConfig {

    public static final String TOPIC_PAYMENT_SUCCEEDED = "payment.succeeded"; // 결제 성공 이벤트 토픽
    public static final String TOPIC_PAYMENT_SUCCEEDED_DLT = "payment.succeeded.DLT"; // 실패 이벤트 격리 토픽
    static final String DLT_PUBLISHED_METRIC = "kafka.dlt.published"; // DLT 로 넘긴 건수. 경보 KafkaDlqInflow 가 본다

    @Bean
    public NewTopic paymentSucceededTopic() {
        return TopicBuilder.name(TOPIC_PAYMENT_SUCCEEDED)
                .partitions(3)
                .replicas(1)
                .build();
    }

    @Bean
    public NewTopic paymentSucceededDltTopic() {
        return TopicBuilder.name(TOPIC_PAYMENT_SUCCEEDED_DLT)
                .partitions(3)
                .replicas(1)
                .build();
    }

    /**
     * 공통 에러 핸들러
     * - 컨슈머에서 예외 발생 시 1초 간격 3회 재시도 → 계속 실패하면 DLT 로 이관한다.
     * - DLT 발행이 성공한 뒤에만 건수를 센다. 발행이 실패하면 recoverer 가 예외를 던지고 레코드가 다시 배달된다.
     */
    @Bean
    public DefaultErrorHandler kafkaErrorHandler(
            KafkaTemplate<Object, Object> kafkaTemplate, MeterRegistry meterRegistry) {
        // 기동 시점에 0 으로 만들어 둔다. 첫 유입 때 시계열이 처음 생기면 경보의 increase() 가 그 건을 못 본다.
        dltPublished(meterRegistry, TOPIC_PAYMENT_SUCCEEDED_DLT);
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(
                kafkaTemplate, (record, exception) -> new TopicPartition(record.topic() + ".DLT", record.partition()));
        ConsumerAwareRecordRecoverer countingRecoverer = (record, consumer, exception) -> {
            recoverer.accept(record, consumer, exception);
            dltPublished(meterRegistry, record.topic() + ".DLT").increment();
        };
        return new DefaultErrorHandler(countingRecoverer, new FixedBackOff(1000L, 3L)); // 1초 * 3회 재시도 후 DLT
    }

    private static Counter dltPublished(MeterRegistry meterRegistry, String topic) {
        return Counter.builder(DLT_PUBLISHED_METRIC)
                .tag("topic", topic)
                .description("재시도를 소진해 DLT 로 넘긴 이벤트 건수")
                .register(meterRegistry);
    }
}
