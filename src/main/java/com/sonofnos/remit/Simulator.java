package com.sonofnos.remit;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

/** Stands in for the correspondent bank. An account ending in 0000 is closed. */
@Component
@ConditionalOnProperty("simulator.enabled")
class Simulator {
    private final KafkaTemplate<String, String> kafka;

    Simulator(KafkaTemplate<String, String> kafka) {
        this.kafka = kafka;
    }

    @KafkaListener(topics = RemittanceService.OUT, groupId = "correspondent-simulator")
    void on(String xml) {
        var t = Iso20022.readPacs008(xml);
        var closed = t.creditorAccount().endsWith("0000");
        kafka.send(RemittanceService.STATUS, t.endToEndId(), Iso20022.pacs002(new Iso20022.Status(
                t.endToEndId(), closed ? "RJCT" : "ACSC", closed ? "account closed" : null)));
    }
}
