package io.shopverse.avro;

import static org.assertj.core.api.Assertions.assertThat;

import io.shopverse.avro.order.OrderCreatedEvent;
import io.shopverse.avro.order.OrderLineItem;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;
import org.apache.avro.Schema;
import org.apache.avro.SchemaCompatibility;
import org.apache.avro.SchemaCompatibility.SchemaCompatibilityType;
import org.apache.avro.io.BinaryDecoder;
import org.apache.avro.io.BinaryEncoder;
import org.apache.avro.io.DecoderFactory;
import org.apache.avro.io.EncoderFactory;
import org.apache.avro.specific.SpecificDatumReader;
import org.apache.avro.specific.SpecificDatumWriter;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * Event-contract gate. Every service-owned {@code .avsc} must stay fully
 * compatible with the committed baseline in {@code contract-baselines/}: a
 * consumer built against the baseline must read new events, and a consumer
 * built against the current schema must read events written with the baseline.
 *
 * <p>To change an event deliberately, follow the compatibility review in
 * AGENTS.md ("An event schema change requires a compatibility review of every
 * producer and consumer"), then update the baseline in the same change.
 */
class EventSchemaContractTest {

    private static final Path SCHEMAS = Path.of("src/main/avro");
    private static final Path BASELINES = Path.of("src/test/resources/contract-baselines");

    @TestFactory
    Stream<DynamicTest> everySchemaIsFullyCompatibleWithItsBaseline() throws IOException {
        List<Path> schemas;
        try (Stream<Path> files = Files.walk(SCHEMAS)) {
            schemas = files.filter(p -> p.toString().endsWith(".avsc")).sorted().toList();
        }
        assertThat(schemas).as("at least one event schema is expected").isNotEmpty();
        return schemas.stream().map(path -> DynamicTest.dynamicTest(SCHEMAS.relativize(path).toString(), () -> {
            Path baselinePath = BASELINES.resolve(SCHEMAS.relativize(path));
            assertThat(baselinePath)
                    .as("A baseline snapshot is required for every event schema: copy %s to %s", path, baselinePath)
                    .exists();
            Schema current = new Schema.Parser().parse(path.toFile());
            Schema baseline = new Schema.Parser().parse(baselinePath.toFile());
            assertThat(compatible(current, baseline))
                    .as("consumers on the baseline schema must read events written with the current schema")
                    .isTrue();
            assertThat(compatible(baseline, current))
                    .as("consumers on the current schema must read events written with the baseline schema")
                    .isTrue();
        }));
    }

    @Test
    void compatibilityGateRejectsAnIncompatibleChange() throws IOException {
        Schema baseline = new Schema.Parser().parse(
                BASELINES.resolve("order/order-created-event.avsc").toFile());
        String broken = Files.readString(BASELINES.resolve("order/order-created-event.avsc"))
                .replace("\"name\": \"orderNumber\"", "\"name\": \"orderNumberRenamed\"");
        Schema breaking = new Schema.Parser().parse(broken);

        assertThat(compatible(breaking, baseline))
                .as("renaming a field without a default must be reported as incompatible")
                .isFalse();
    }

    @Test
    void orderCreatedEventSurvivesABinaryRoundTrip() throws IOException {
        OrderCreatedEvent event = OrderCreatedEvent.newBuilder()
                .setEventId("00000000-0000-0000-0000-000000000001")
                .setOccurredAt(Instant.parse("2026-01-01T00:00:00Z"))
                .setOrderId(42L)
                .setOrderNumber("ORD-42")
                .setCorrelationId("contract-test")
                .setCustomerUsername("customer")
                .setTotalAmount(new BigDecimal("199.98"))
                .setItems(List.of(
                        new OrderLineItem(101L, 2, new BigDecimal("99.99"))))
                .build();

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        BinaryEncoder encoder = EncoderFactory.get().binaryEncoder(out, null);
        new SpecificDatumWriter<>(OrderCreatedEvent.class).write(event, encoder);
        encoder.flush();

        BinaryDecoder decoder = DecoderFactory.get().binaryDecoder(out.toByteArray(), null);
        OrderCreatedEvent decoded = new SpecificDatumReader<>(OrderCreatedEvent.class).read(null, decoder);

        assertThat(decoded).isEqualTo(event);
        assertThat(decoded.getEventVersion()).isEqualTo(1);
        assertThat(decoded.getCurrency()).isEqualTo("INR");
        assertThat(decoded.getItems()).hasSize(1);
    }

    private static boolean compatible(Schema reader, Schema writer) {
        return SchemaCompatibility.checkReaderWriterCompatibility(reader, writer)
                .getType() == SchemaCompatibilityType.COMPATIBLE;
    }
}
