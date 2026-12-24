package com.agentflow.knowledge.model;

/** Snapshot-fenced lexical candidate row returned directly from PostgreSQL knowledge_chunk. */
public class LexicalChunkCandidate extends KnowledgeChunk {
    private Double lexicalScore;

    public Double getLexicalScore() {
        return lexicalScore;
    }

    public void setLexicalScore(Double lexicalScore) {
        this.lexicalScore = lexicalScore;
    }
}
