package com.agentflow.agent.rag;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic, injection-safe lexical query decomposition for PostgreSQL tsvector + pg_trgm.
 * Preserves exact error codes / channel codes / rule IDs (e.g. E_PAY_TIMEOUT, RULE-07, 3000ms)
 * while extracting safe OR lexemes and trigram query text without breaking on punctuation or CJK.
 */
public final class LexicalQueryBuilder {
    private static final int MAX_TS_TERMS = 16;
    private static final int MAX_EXACT_CODES = 8;
    private static final int MAX_TRGM_QUERY_CHARS = 256;
    private static final Pattern CODE_PATTERN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_\\-.]{1,63}");
    private static final Pattern LEXEME_PATTERN = Pattern.compile("[\\p{IsAlphabetic}\\p{IsDigit}_]+");

    private LexicalQueryBuilder() {
    }

    public static LexicalQuery build(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) {
            return new LexicalQuery("", "", List.of());
        }
        String trimmed = rawQuery.trim();
        String trgmQuery = trimmed.length() > MAX_TRGM_QUERY_CHARS
                ? trimmed.substring(0, MAX_TRGM_QUERY_CHARS)
                : trimmed;

        Set<String> exactCodes = new LinkedHashSet<>();
        Matcher codeMatcher = CODE_PATTERN.matcher(trimmed);
        while (codeMatcher.find() && exactCodes.size() < MAX_EXACT_CODES) {
            String token = trimEdgePunctuation(codeMatcher.group());
            if (isTechnicalCode(token)) {
                exactCodes.add(token);
            }
        }

        Set<String> tsTerms = new LinkedHashSet<>();
        for (String code : exactCodes) {
            String normalized = normalizeTsLexeme(code);
            if (!normalized.isBlank() && tsTerms.size() < MAX_TS_TERMS) {
                tsTerms.add(normalized);
            }
        }

        Matcher lexemeMatcher = LEXEME_PATTERN.matcher(trimmed);
        while (lexemeMatcher.find() && tsTerms.size() < MAX_TS_TERMS) {
            String token = lexemeMatcher.group();
            String normalized = normalizeTsLexeme(token);
            if (normalized.length() >= 2 && tsTerms.size() < MAX_TS_TERMS) {
                tsTerms.add(normalized);
            }
        }

        String orTsQuery = tsTerms.isEmpty() ? "" : String.join(" | ", tsTerms);
        List<String> exactPatterns = new ArrayList<>(exactCodes.size());
        for (String code : exactCodes) {
            exactPatterns.add("%" + escapeLike(code) + "%");
        }
        return new LexicalQuery(orTsQuery, trgmQuery, List.copyOf(exactPatterns));
    }

    private static boolean isTechnicalCode(String token) {
        if (token.length() < 2) {
            return false;
        }
        boolean hasDigit = false;
        boolean hasDelimiter = false;
        boolean hasUpper = false;
        boolean hasLetter = false;
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (Character.isDigit(c)) {
                hasDigit = true;
            } else if (c == '_' || c == '-' || c == '.') {
                hasDelimiter = true;
            } else if (Character.isUpperCase(c)) {
                hasUpper = true;
                hasLetter = true;
            } else if (Character.isLetter(c)) {
                hasLetter = true;
            }
        }
        return hasDelimiter || (hasLetter && hasDigit) || (hasUpper && token.length() >= 3);
    }

    private static String trimEdgePunctuation(String token) {
        int start = 0;
        int end = token.length();
        while (start < end && (token.charAt(start) == '.' || token.charAt(start) == '-')) {
            start++;
        }
        while (end > start && (token.charAt(end - 1) == '.' || token.charAt(end - 1) == '-')) {
            end--;
        }
        return token.substring(start, end);
    }

    private static String normalizeTsLexeme(String token) {
        StringBuilder sb = new StringBuilder(token.length());
        String lower = token.toLowerCase(Locale.ROOT);
        boolean hasAlphaNum = false;
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                sb.append(c);
                hasAlphaNum = true;
            } else if (c == '_') {
                sb.append(c);
            }
        }
        return hasAlphaNum ? sb.toString() : "";
    }

    private static String escapeLike(String value) {
        return value.replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
    }

    public record LexicalQuery(String orTsQuery, String trgmQuery, List<String> exactLikePatterns) {
        public LexicalQuery {
            orTsQuery = orTsQuery == null ? "" : orTsQuery;
            trgmQuery = trgmQuery == null ? "" : trgmQuery;
            exactLikePatterns = exactLikePatterns == null ? List.of() : List.copyOf(exactLikePatterns);
        }

        public boolean isEmpty() {
            return orTsQuery.isBlank() && trgmQuery.isBlank() && exactLikePatterns.isEmpty();
        }
    }
}
