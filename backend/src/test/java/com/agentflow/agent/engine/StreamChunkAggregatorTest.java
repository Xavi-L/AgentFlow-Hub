package com.agentflow.agent.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class StreamChunkAggregatorTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void batchesSmallTokensWithoutWritingPerTokenAndFlushesOnByteOrTimeThreshold() {
        AtomicLong clockNanos = new AtomicLong(0L);
        List<FlushedChunk> flushed = new ArrayList<>();
        StreamChunkAggregator aggregator = new StreamChunkAggregator(
                mapper,
                (index, text) -> flushed.add(new FlushedChunk(index, text)),
                () -> { },
                clockNanos::get,
                150L,
                256,
                16 * 1024
        );

        // Ten tiny tokens within 100ms must NOT flush per token.
        for (int i = 0; i < 10; i++) {
            clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(10));
            aggregator.accept("tok" + i + " ");
        }
        assertThat(flushed).isEmpty();

        // Crossing the 150ms time threshold flushes one aggregated batch.
        clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(60));
        aggregator.accept("after150ms");
        assertThat(flushed).hasSize(1);
        assertThat(flushed.get(0).index()).isEqualTo(0);
        assertThat(flushed.get(0).text()).contains("tok0 ", "tok9 ", "after150ms");

        // Reaching >= 256 UTF-8 bytes triggers an immediate flush even at +1ms.
        clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(1));
        String chunk260 = "测".repeat(90); // 270 UTF-8 bytes
        aggregator.accept(chunk260);
        assertThat(flushed).hasSize(2);
        assertThat(flushed.get(1).index()).isEqualTo(1);
        assertThat(flushed.get(1).text()).isEqualTo(chunk260);

        // Trailing small delta stays buffered until finish().
        clockNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(10));
        aggregator.accept("tail");
        assertThat(flushed).hasSize(2);
        String full = aggregator.finish();
        assertThat(flushed).hasSize(3);
        assertThat(flushed.get(2)).isEqualTo(new FlushedChunk(2, "tail"));
        assertThat(aggregator.emittedChunkCount()).isEqualTo(3);
        assertThat(flushed.stream().map(FlushedChunk::text).reduce("", String::concat)).isEqualTo(full);
    }

    @Test
    void splitsOversizedDeltaAtUnicodeCodePointBoundariesUnder16KiBLimit() throws Exception {
        List<FlushedChunk> flushed = new ArrayList<>();
        StreamChunkAggregator aggregator = new StreamChunkAggregator(
                mapper,
                (index, text) -> flushed.add(new FlushedChunk(index, text)),
                () -> { }
        );

        String hugeEmojiText = "支付😀".repeat(4500); // ~45 KB UTF-8
        aggregator.accept(hugeEmojiText);
        String full = aggregator.finish();

        assertThat(flushed.size()).isGreaterThanOrEqualTo(3);
        assertThat(flushed.stream().map(FlushedChunk::text).reduce("", String::concat)).isEqualTo(full);
        for (int i = 0; i < flushed.size(); i++) {
            FlushedChunk item = flushed.get(i);
            assertThat(item.index()).isEqualTo(i);
            assertThat(item.text()).isNotEmpty().doesNotContain("\uFFFD");
            assertThat(Character.isHighSurrogate(item.text().charAt(item.text().length() - 1))).isFalse();
            assertThat(Character.isLowSurrogate(item.text().charAt(0))).isFalse();
            var node = mapper.createObjectNode().put("chunkIndex", item.index()).put("text", item.text());
            assertThat(mapper.writeValueAsBytes(node).length)
                    .isLessThanOrEqualTo(StreamChunkAggregator.MAX_EVENT_PAYLOAD_BYTES);
        }
    }

    @Test
    void enforcesMaxResponseLimitAndCancellationBoundary() {
        AtomicBoolean cancelled = new AtomicBoolean();
        StreamChunkAggregator aggregator = new StreamChunkAggregator(
                mapper,
                (index, text) -> { },
                () -> {
                    if (cancelled.get()) {
                        throw new TaskExecutionAbort("TASK_CANCELLED", "Task cancellation was requested");
                    }
                }
        );

        aggregator.accept("hello");
        cancelled.set(true);
        assertThatThrownBy(() -> aggregator.accept("world"))
                .isInstanceOfSatisfying(TaskExecutionAbort.class, abort ->
                        assertThat(abort.code()).isEqualTo("TASK_CANCELLED"));

        StreamChunkAggregator limitAgg = new StreamChunkAggregator(mapper, (i, t) -> { }, () -> { });
        String big = "a".repeat(100 * 1024);
        limitAgg.accept(big);
        assertThatThrownBy(() -> limitAgg.accept(big))
                .isInstanceOfSatisfying(TaskExecutionAbort.class, abort ->
                        assertThat(abort.code()).isEqualTo("AGENT_RESPONSE_LIMIT"));
        assertThat(limitAgg.accumulatedText().getBytes(StandardCharsets.UTF_8).length).isEqualTo(100 * 1024);
    }

    private record FlushedChunk(int index, String text) { }
}
