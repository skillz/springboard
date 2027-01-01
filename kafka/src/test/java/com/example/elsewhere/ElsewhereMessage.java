package com.example.elsewhere;

import com.springboard.kafka.KafkaMessage;

import lombok.NoArgsConstructor;

/** A message type outside the consumer's own package, as another service's would be. */
@NoArgsConstructor
public class ElsewhereMessage extends KafkaMessage<Object> {
}
