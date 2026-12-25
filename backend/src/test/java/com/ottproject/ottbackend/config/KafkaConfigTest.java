package com.ottproject.ottbackend.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.PartitionInfo;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.support.SendResult;

class KafkaConfigTest {
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void exhaustedRetriesPublishToDeclaredDltOnOriginalPartition() {
        KafkaTemplate<Object, Object> template = mock(KafkaTemplate.class);
        Consumer<Object, Object> consumer = mock(Consumer.class);
        MessageListenerContainer container = mock(MessageListenerContainer.class);
        when(consumer.partitionsFor(any(String.class), any(java.time.Duration.class)))
                .thenAnswer(invocation -> List.of(new PartitionInfo(invocation.getArgument(0), 2, null, null, null)));
        when(template.send(any(ProducerRecord.class)))
                .thenAnswer(invocation -> CompletableFuture.completedFuture(mock(SendResult.class)));
        var handler = new KafkaConfig().kafkaErrorHandler(template, new SimpleMeterRegistry());
        var record = new ConsumerRecord<>("payment.succeeded", 2, 0L, "payment", "event");
        for (int attempt = 0; attempt < 4; attempt++) {
            handler.handleOne(new IllegalStateException("test failure"), record, consumer, container);
        }
        ArgumentCaptor<ProducerRecord> sent = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(template).send(sent.capture());
        assertThat(sent.getValue().topic()).isEqualTo("payment.succeeded.DLT");
        assertThat(sent.getValue().partition()).isEqualTo(2);
    }

    // 경보 KafkaDlqInflow 는 증가분을 본다. 시계열이 0 부터 있어야 첫 건이 증가로 잡힌다.
    @Test
    void dltCounterStartsAtZeroAndCountsFirstPublishedEvent() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        var handler = new KafkaConfig()
                .kafkaErrorHandler(templateAnswering(CompletableFuture.completedFuture(null)), meterRegistry);
        assertThat(dltCount(meterRegistry)).isZero();

        exhaustRetries(handler);

        assertThat(dltCount(meterRegistry)).isEqualTo(1);
    }

    @Test
    void failedDltPublishIsNotCounted() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        var handler = new KafkaConfig()
                .kafkaErrorHandler(
                        templateAnswering(CompletableFuture.failedFuture(new IllegalStateException("broker down"))),
                        meterRegistry);

        exhaustRetries(handler);

        assertThat(dltCount(meterRegistry)).isZero();
    }

    @SuppressWarnings("unchecked")
    private static KafkaTemplate<Object, Object> templateAnswering(
            CompletableFuture<SendResult<Object, Object>> result) {
        KafkaTemplate<Object, Object> template = mock(KafkaTemplate.class);
        when(template.send(any(ProducerRecord.class))).thenReturn(result);
        return template;
    }

    @SuppressWarnings("unchecked")
    private static void exhaustRetries(DefaultErrorHandler handler) {
        var record = new ConsumerRecord<>("payment.succeeded", 2, 0L, "payment", "event");
        for (int attempt = 0; attempt < 4; attempt++) {
            handler.handleOne(
                    new IllegalStateException("test failure"),
                    record,
                    mock(Consumer.class),
                    mock(MessageListenerContainer.class));
        }
    }

    private static double dltCount(SimpleMeterRegistry meterRegistry) {
        return meterRegistry
                .get("kafka.dlt.published")
                .tag("topic", "payment.succeeded.DLT")
                .counter()
                .count();
    }
}
