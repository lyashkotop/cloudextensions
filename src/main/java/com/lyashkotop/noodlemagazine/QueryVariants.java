package com.lyashkotop.noodlemagazine;

import com.grack.nanojson.JsonArray;
import com.grack.nanojson.JsonParser;
import com.grack.nanojson.JsonParserException;
import org.schabi.newpipe.extractor.downloader.Downloader;
import org.schabi.newpipe.extractor.exceptions.ExtractionException;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

final class QueryVariants {
    private static final Pattern TOPIC = Pattern.compile("[\\p{L}\\p{N}]+(?:[ -][\\p{L}\\p{N}]+){0,2}");
    private static final List<List<String>> GROUPS = List.of(
            List.of("бдсм", "bdsm"),
            List.of("порка", "spanking", "whipping", "whipped"),
            List.of("домашнее", "домашка", "любительское", "homemade", "amateur", "amateurs"),
            List.of("анал", "anal"),
            List.of("унижение", "humiliation"),
            List.of("связывание", "bondage")
    );
    private final Map<String, String> translations = new LinkedHashMap<>();

    List<String> forSearch(final Downloader downloader, final String query) {
        final String normalized = query.strip().replaceAll("\\s+", " ");
        final String lower = normalized.toLowerCase(Locale.ROOT);
        final var terms = new LinkedHashSet<String>();
        terms.add(normalized);
        for (List<String> group : GROUPS) {
            if (group.contains(lower)) {
                group.stream().filter(term -> !term.equals(lower)).forEach(terms::add);
                return List.copyOf(terms);
            }
        }
        if (TOPIC.matcher(normalized).matches()) {
            final String translated = translated(downloader, lower);
            if (!translated.isBlank() && !translated.equalsIgnoreCase(normalized)) terms.add(translated);
        }
        return List.copyOf(terms);
    }

    private String translated(final Downloader downloader, final String text) {
        synchronized (translations) {
            if (translations.containsKey(text)) return translations.get(text);
        }
        final String from = NoodleSite.english(text) ? "en" : "ru";
        final String to = from.equals("en") ? "ru" : "en";
        final String query = NoodleSite.encode(text);
        String translation = "";
        try {
            final var response = downloader.get("https://translate.googleapis.com/translate_a/single?client=gtx&dt=t&sl="
                    + from + "&tl=" + to + "&q=" + query);
            if (response.responseCode() == 200) {
                final JsonArray parts = JsonParser.array().from(response.responseBody()).getArray(0);
                final var phrase = new StringBuilder();
                for (Object part : parts) if (part instanceof JsonArray item) phrase.append(item.getString(0, ""));
                translation = phrase.toString().strip();
            }
        } catch (IOException | ExtractionException | JsonParserException ignored) {
            // The original request still runs.
        }
        if (!translation.isBlank() && translation.length() <= 120) {
            synchronized (translations) {
                translations.put(text, translation);
                if (translations.size() > 64) translations.remove(translations.keySet().iterator().next());
            }
            return translation;
        }
        return "";
    }
}
