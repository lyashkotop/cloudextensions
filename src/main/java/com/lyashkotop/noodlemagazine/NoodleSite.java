package com.lyashkotop.noodlemagazine;

import com.grack.nanojson.JsonObject;
import com.grack.nanojson.JsonParser;
import com.grack.nanojson.JsonParserException;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.schabi.newpipe.extractor.downloader.Downloader;
import org.schabi.newpipe.extractor.downloader.Response;
import org.schabi.newpipe.extractor.exceptions.ExtractionException;

import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.URI;
import java.net.URLEncoder;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

final class NoodleSite {
    static final String MAIN = "https://tyler-brown.com";
    private static final String RUSSIAN = "https://hot.tyler-brown.com";
    private static final String MIRROR = "https://noodlemagazine.com";
    private static final Set<String> HOSTS = Set.of("tyler-brown.com", "hot.tyler-brown.com", "noodlemagazine.com");
    static final Pattern VIDEO = Pattern.compile("^/watch/(-?\\d+_\\d+)/?$");
    private static final Pattern CYRILLIC = Pattern.compile("\\p{IsCyrillic}");
    private static final Pattern ENGLISH = Pattern.compile("[A-Za-z]");
    private static final Pattern NO_RESULTS = Pattern.compile("(?iu)ничего не найдено|ничего не нашлось|нет результатов|no (?:results|videos|matches)(?: found)?|nothing found");
    private static final Pattern PLAYLIST = Pattern.compile("\\bwindow\\.playlist\\s*=\\s*(\\{)");
    private static final Pattern FOOTER = Pattern.compile("(?iu)\\s*watch\\s+sex\\s+video\\b.*?\\bonline[.!…]?\\s*$");
    private static final Pattern ESCAPED_UNICODE = Pattern.compile("\\\\u([0-9a-fA-F]{4})");

    record Card(String id, String name, String url, String cover, long duration) { }
    record Listing(List<Card> cards, boolean hasNext) { }
    record Media(String address, String label) { }

    private NoodleSite() { }

    static String encode(final String value) {
        try {
            return URLEncoder.encode(value, "UTF-8").replace("+", "%20");
        } catch (UnsupportedEncodingException e) {
            throw new AssertionError(e);
        }
    }

    static boolean english(final String text) {
        return ENGLISH.matcher(text).find() && !CYRILLIC.matcher(text).find();
    }

    static String pageUrl(final String origin, final String query, final int offset) {
        return origin + "/video/" + encode(query) + "?p=" + offset;
    }

    static String videoId(final String url) {
        final URI address = siteAddress(url);
        if (address == null) return "";
        final var match = VIDEO.matcher(address.getPath());
        return match.matches() ? match.group(1) : "";
    }

    static URI siteAddress(final String url) {
        if (url == null || url.isBlank()) return null;
        try {
            final URI address = URI.create(url);
            return "https".equalsIgnoreCase(address.getScheme()) && address.getHost() != null
                    && HOSTS.contains(address.getHost().toLowerCase(java.util.Locale.ROOT))
                    && address.getUserInfo() == null && address.getPort() == -1 ? address : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static String absolute(final String base, final String path) {
        if (path.isBlank() || path.startsWith("#")) return "";
        try {
            final URI uri = URI.create(base).resolve(path.strip());
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                    && uri.getUserInfo() == null ? uri.toASCIIString() : "";
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    static Listing listing(final Downloader downloader, final String query, final int offset, final boolean filter)
            throws IOException, ExtractionException {
        final String language = english(query) ? "en" : "ru";
        final String origin = language.equals("en") ? MAIN : RUSSIAN;
        for (String site : List.of(origin, MIRROR)) {
            final String url = pageUrl(site, query, offset);
            final Response response = downloader.get(url, headers(site, language));
            if (response.responseCode() == 404) return new Listing(List.of(), false);
            if (response.responseCode() >= 500) continue;
            requireSuccess(response);
            final String actualUrl = response.latestUrl();
            final URI actual = siteAddress(actualUrl);
            if (actual == null || !stripPath(URI.create(url)).equals(stripPath(actual)) ||
                    (offset > 0 && !List.of(first(actual.getQuery()).split("&")).contains("p=" + offset))) continue;
            final Document document = Jsoup.parse(response.responseBody(), actualUrl);
            final Element grid = document.selectFirst("#list_videos");
            if (emptyListing(document) || grid == null) return new Listing(List.of(), false);
            return new Listing(cards(grid, language, filter), grid.select("div.item:has(a[href*=/watch/])").size() >= 24);
        }
        throw new ExtractionException("Noodle Magazine did not return the requested catalogue page");
    }

    static Document video(final Downloader downloader, final String original, final boolean filter)
            throws IOException, ExtractionException {
        final String id = videoId(original);
        if (id.isEmpty()) throw new ExtractionException("Unknown Noodle Magazine video link");
        final URI initial = siteAddress(original);
        for (String site : List.of(initial.getScheme() + "://" + initial.getHost(), MIRROR).stream().distinct().collect(java.util.stream.Collectors.toList())) {
            final Response response = downloader.get(site + "/watch/" + id, headers(site, "ru"));
            if (response.responseCode() == 404 || response.responseCode() == 410 || response.responseCode() >= 500) continue;
            requireSuccess(response);
            if (!id.equals(videoId(response.latestUrl()))) continue;
            final Document document = Jsoup.parse(response.responseBody(), response.latestUrl());
            if (title(document).isBlank()) continue;
            if (filter && !ContentFilter.accepts(title(document), tags(document), description(document))) {
                throw new ExtractionException("Видео скрыто фильтром");
            }
            return document;
        }
        throw new ExtractionException("Видео удалено или недоступно");
    }

    private static String stripPath(final URI url) {
        return url.getPath().replaceFirst("/+$", "");
    }

    private static Map<String, List<String>> headers(final String origin, final String language) {
        return Map.of("Accept-Language", List.of(language.equals("ru") ? "ru-RU,ru;q=0.9,en;q=0.8" : "en-US,en;q=0.9"),
                "Cookie", List.of("ui_lang=" + language), "Referer", List.of(origin + "/"));
    }

    private static void requireSuccess(final Response response) throws IOException {
        if (response.responseCode() < 200 || response.responseCode() >= 300) {
            throw new IOException("Noodle Magazine returned HTTP " + response.responseCode());
        }
    }

    private static boolean emptyListing(final Document doc) {
        return doc.body().hasClass("search-no-results") || doc.select("h1,h2,.empty,.no-results,.no-result,.nothing-found,.message")
                .stream().anyMatch(e -> NO_RESULTS.matcher(e.text()).find());
    }

    static List<Card> cards(final Element grid, final String language, final boolean filter) {
        final Map<String, Card> unique = new LinkedHashMap<>();
        for (final Element item : grid.select("div.item:has(a[href*=/watch/])")) {
            final Element link = item.selectFirst("a[href*=/watch/]");
            final String url = absolute(item.baseUri(), link.attr("href"));
            final String id = videoId(url);
            final Element heading = item.selectFirst(".i_info .title, .title, [data-video-title-text]");
            final String name = first(localized(item, language), attr(heading, "data-video-title-text"),
                    attr(heading, "title"), attr(link, "title"), text(heading), attr(item.selectFirst("img"), "alt"));
            if (id.isEmpty() || name.isBlank()) continue;
            if (filter && !ContentFilter.accepts(name, item.select("[data-tag], [rel=tag]").stream()
                    .map(e -> first(e.attr("data-tag"), e.text())).collect(java.util.stream.Collectors.toList()), "")) continue;
            unique.putIfAbsent(id, new Card(id, name, url, imageIn(item), seconds(text(item.selectFirst(".duration, .time")))));
        }
        return List.copyOf(unique.values());
    }

    static String title(final Document doc) {
        final Element heading = doc.selectFirst("h1");
        return first(localized(heading, "ru"), attr(heading, "data-video-title-text"), text(heading),
                attr(doc.selectFirst("meta[property=og:title]"), "content"));
    }

    static List<String> tags(final Document doc) {
        return doc.select("#videoTagsBar a.vtag").eachText().stream().map(String::strip)
                .filter(s -> !s.isBlank()).distinct().collect(java.util.stream.Collectors.toList());
    }

    static String description(final Document doc) {
        return FOOTER.matcher(text(doc.selectFirst(".l_info .description, .description"))).replaceFirst("").strip();
    }

    static String cover(final Document doc) {
        for (Element image : doc.select("meta[property=og:image], meta[name=twitter:image], link[rel=image_src], video[poster]")) {
            final String url = absolute(doc.baseUri(), first(image.attr("content"), image.attr("href"), image.attr("poster")));
            if (!url.isBlank()) return url;
        }
        return playlists(doc).stream().map(o -> absolute(doc.baseUri(), o.getString("image", "")))
                .filter(s -> !s.isBlank()).findFirst().orElse("");
    }

    private static String imageIn(final Element item) {
        for (Element image : item.select("img")) {
            for (String key : List.of("data-src", "data-original", "data-poster", "src")) {
                final String url = absolute(item.baseUri(), image.attr(key));
                if (!url.isBlank() && !url.matches("(?i).*/(?:blank|logo|placeholder|spacer)[^/]*")) return url;
            }
        }
        return "";
    }

    static long duration(final Document doc) {
        final String value = attr(doc.selectFirst("[itemprop=duration]"), "content");
        return seconds(first(value, text(doc.selectFirst(".l_info .duration, .video-duration, .duration"))));
    }

    private static long seconds(final String value) {
        try {
            if (value.startsWith("PT")) return Duration.parse(value).toSeconds();
            if (value.matches("[0-9]{1,4}(?::[0-9]{2}){0,2}")) {
                long seconds = 0;
                for (String part : value.split(":")) seconds = seconds * 60 + Integer.parseInt(part);
                return seconds;
            }
        } catch (RuntimeException ignored) { }
        return -1;
    }

    static List<Media> media(final Document doc) {
        final Map<String, Media> unique = new LinkedHashMap<>();
        for (JsonObject playlist : playlists(doc)) {
            for (Object source : playlist.getArray("sources")) {
                if (!(source instanceof JsonObject file)) continue;
                final String url = absolute(doc.baseUri(), file.getString("file", ""));
                if (!url.isEmpty()) unique.putIfAbsent(url, new Media(url, file.getString("label", "")));
            }
        }
        return List.copyOf(unique.values());
    }

    private static List<JsonObject> playlists(final Document doc) {
        final List<JsonObject> result = new ArrayList<>();
        for (Element script : doc.select("script")) {
            final String data = script.data();
            final var assignment = PLAYLIST.matcher(data);
            if (!assignment.find()) continue;
            final int start = assignment.start(1);
            int depth = 0;
            boolean quoted = false;
            boolean escaped = false;
            for (int index = start; index < data.length(); index++) {
                final char c = data.charAt(index);
                if (quoted) {
                    if (escaped) escaped = false;
                    else if (c == '\\') escaped = true;
                    else if (c == '"') quoted = false;
                } else if (c == '"') quoted = true;
                else if (c == '{') depth++;
                else if (c == '}' && --depth == 0) {
                    try { result.add(JsonParser.object().from(data.substring(start, index + 1))); }
                    catch (JsonParserException ignored) { }
                    break;
                }
            }
        }
        return result;
    }

    private static String localized(final Element root, final String language) {
        if (root == null) return "";
        final Element node = root.hasAttr("data-video-title-translations") ? root
                : root.selectFirst("[data-video-title-translations]");
        try {
            if (node == null) return "";
            final String raw = JsonParser.object().from(node.attr("data-video-title-translations")).getString(language, "");
            final var escapes = ESCAPED_UNICODE.matcher(raw);
            final var decoded = new StringBuffer();
            while (escapes.find()) {
                final String replacement = String.valueOf((char) Integer.parseInt(escapes.group(1), 16));
                escapes.appendReplacement(decoded, java.util.regex.Matcher.quoteReplacement(replacement));
            }
            return escapes.appendTail(decoded).toString();
        } catch (JsonParserException e) {
            return "";
        }
    }

    static String first(final String... candidates) {
        for (String value : candidates) {
            if (value != null && !value.isBlank() && !value.equalsIgnoreCase("null") && !value.equalsIgnoreCase("undefined")) {
                return value.strip();
            }
        }
        return "";
    }

    private static String attr(final Element el, final String key) { return el == null ? "" : el.attr(key); }
    private static String text(final Element el) { return el == null ? "" : el.text(); }
}
