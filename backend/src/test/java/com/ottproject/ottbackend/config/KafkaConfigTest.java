package com.ottproject.ottbackend.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.PartitionInfo;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.core.KafkaTemplate;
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
        var handler = new KafkaConfig().kafkaErrorHandler(template);
        var record = new ConsumerRecord<>("payment.succeeded", 2, 0L, "payment", "event");
        for (int attempt = 0; attempt < 4; attempt++) {
            handler.handleOne(new IllegalStateException("test failure"), record, consumer, container);
        }
        ArgumentCaptor<ProducerRecord> sent = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(template).send(sent.capture());
        assertThat(sent.getValue().topic()).isEqualTo("payment.succeeded.DLT");
        assertThat(sent.getValue().partition()).isEqualTo(2);
    }
}
