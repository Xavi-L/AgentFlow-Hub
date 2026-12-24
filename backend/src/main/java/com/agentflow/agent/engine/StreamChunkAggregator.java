package com.agentflow.agent.engine;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Memory-bounded dual-threshold batch aggregator for streaming LLM_FINAL_GENERATION deltas.
 * Never persists per-token; flushes ANSWER_CHUNK only when:
 *   a) elapsed >= 150ms since last flush and pending is non-empty, OR
 *   b) pending UTF-8 bytes >= 256 bytes,
 * while strictly capping every persisted ANSWER_CHUNK JSON payload at <= 16 KiB on code-point boundaries.
 */
public final class StreamChunkAggregator {
    public static final long DEFAULT_FLUSH_INTERVAL_MS = 150L;
    public static final int DEFAULT_FLUSH_MIN_BYTES = 256;
    public static final int MAX_EVENT_PAYLOAD_BYTES = 16 * 1024;
    public static final int MAX_RESPONSE_BYTES = 192 * 1024;

    private final ObjectMapper objectMapper;
    private final Flusher flusher;
    private final Runnable boundaryCheck;
    private final LongSupplier nanoTime;
    private final long flushIntervalNanos;
    private final int flushMinBytes;
    private final int maxEventPayloadBytes;

    private final StringBuilder fullText = new StringBuilder();
    private final StringBuilder pending = new StringBuilder();
    private int fullTextUtf8Bytes;
    private int pendingUtf8Bytes;
    private int nextChunkIndex;
    private long lastFlushNanos;

    public StreamChunkAggregator(
            ObjectMapper objectMapper,
            Flusher flusher,
            Runnable boundaryCheck
    ) {
        this(objectMapper, flusher, boundaryCheck, System::nanoTime,
                DEFAULT_FLUSH_INTERVAL_MS, DEFAULT_FLUSH_MIN_BYTES, MAX_EVENT_PAYLOAD_BYTES);
    }

    public StreamChunkAggregator(
            ObjectMapper objectMapper,
            Flusher flusher,
            Runnable boundaryCheck,
            LongSupplier nanoTime,
            long flushIntervalMs,
            int flushMinBytes,
            int maxEventPayloadBytes
    ) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.flusher = Objects.requireNonNull(flusher, "flusher must not be null");
        this.boundaryCheck = Objects.requireNonNull(boundaryCheck, "boundaryCheck must not be null");
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime must not be null");
        if (flushIntervalMs < 1 || flushMinBytes < 1 || maxEventPayloadBytes < 64) {
            throw new IllegalArgumentException("Invalid stream chunk aggregator thresholds");
        }
        this.flushIntervalNanos = TimeUnit.MILLISECONDS.toNanos(flushIntervalMs);
        this.flushMinBytes = flushMinBytes;
        this.maxEventPayloadBytes = maxEventPayloadBytes;
        this.lastFlushNanos = nanoTime.getAsLong();
    }

    public void accept(String delta) {
        boundaryCheck.run();
        if (delta == null || delta.isEmpty()) {
            return;
        }
        int deltaBytes = delta.getBytes(StandardCharsets.UTF_8).length;
        if (fullTextUtf8Bytes + deltaBytes > MAX_RESPONSE_BYTES) {
            throw new TaskExecutionAbort("AGENT_RESPONSE_LIMIT", "Model response exceeds the bounded output size");
        }
        fullText.append(delta);
        fullTextUtf8Bytes += deltaBytes;
        pending.append(delta);
        pendingUtf8Bytes += deltaBytes;

        long now = nanoTime.getAsLong();
        boolean byteThresholdMet = pendingUtf8Bytes >= flushMinBytes;
        boolean timeThresholdMet = pendingUtf8Bytes > 0 && (now - lastFlushNanos) >= flushIntervalNanos;
        if (byteThresholdMet || timeThresholdMet) {
            flushPending(now);
        }
    }

    /** Flushes any remaining buffered text after the upstream stream finishes naturally. */
    public String finish() {
        boundaryCheck.run();
        if (!pending.isEmpty()) {
            flushPending(nanoTime.getAsLong());
        }
        return fullText.toString();
    }

    public String accumulatedText() {
        return fullText.toString();
    }

    public int emittedChunkCount() {
        return nextChunkIndex;
    }

    private void flushPending(long nowNanos) {
        if (pending.isEmpty()) {
            return;
        }
        String text = pending.toString();
        pending.setLength(0);
        pendingUtf8Bytes = 0;

        int offset = 0;
        while (offset < text.length()) {
            boundaryCheck.run();
            int chunkIndex = nextChunkIndex;
            StringBuilder slice = new StringBuilder();
            int bytes = serializedByteSize(answerChunkNode(chunkIndex, ""));
            while (offset < text.length()) {
                int codePoint = text.codePointAt(offset);
                String character = new String(Character.toChars(codePoint));
                int encodedBytes = serializedByteSize(character) - 2;
                if (bytes + encodedBytes > maxEventPayloadBytes) {
                    break;
                }
                slice.append(character);
                bytes += encodedBytes;
                offset += Character.charCount(codePoint);
            }
            if (slice.isEmpty()) {
                throw new IllegalStateException("Streamed answer character exceeds event payload limit");
            }
            flusher.flush(chunkIndex, slice.toString());
            nextChunkIndex++;
        }
        lastFlushNanos = nowNanos;
    }

    private ObjectNode answerChunkNode(int index, String text) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("chunkIndex", index);
        node.put("text", text);
        return node;
    }

    private int serializedByteSize(Object value) {
        try {
            return objectMapper.writeValueAsBytes(value).length;
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Streamed answer event could not be serialized", ex);
        }
    }

    @FunctionalInterface
    public interface Flusher {
        void flush(int chunkIndex, String text);
    }
}
