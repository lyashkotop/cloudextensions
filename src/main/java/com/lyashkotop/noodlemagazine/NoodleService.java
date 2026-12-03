package com.lyashkotop.noodlemagazine;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import org.schabi.newpipe.extractor.InfoItem;
import org.schabi.newpipe.extractor.ListExtractor.InfoItemsPage;
import org.schabi.newpipe.extractor.MediaFormat;
import org.schabi.newpipe.extractor.Page;
import org.schabi.newpipe.extractor.StreamingService;
import org.schabi.newpipe.extractor.channel.ChannelExtractor;
import org.schabi.newpipe.extractor.channel.ChannelTabExtractor;
import org.schabi.newpipe.extractor.comments.CommentsExtractor;
import org.schabi.newpipe.extractor.downloader.Downloader;
import org.schabi.newpipe.extractor.exceptions.ExtractionException;
import org.schabi.newpipe.extractor.exceptions.ParsingException;
import org.schabi.newpipe.extractor.kiosk.KioskExtractor;
import org.schabi.newpipe.extractor.kiosk.KioskList;
import org.schabi.newpipe.extractor.linkhandler.LinkHandler;
import org.schabi.newpipe.extractor.linkhandler.LinkHandlerFactory;
import org.schabi.newpipe.extractor.linkhandler.ListLinkHandler;
import org.schabi.newpipe.extractor.linkhandler.ListLinkHandlerFactory;
import org.schabi.newpipe.extractor.linkhandler.SearchQueryHandler;
import org.schabi.newpipe.extractor.linkhandler.SearchQueryHandlerFactory;
import org.schabi.newpipe.extractor.playlist.PlaylistExtractor;
import org.schabi.newpipe.extractor.plugin.PluginPreferences;
import org.schabi.newpipe.extractor.search.SearchExtractor;
import org.schabi.newpipe.extractor.search.filter.FilterItem;
import org.schabi.newpipe.extractor.stream.AudioStream;
import org.schabi.newpipe.extractor.stream.DeliveryMethod;
import org.schabi.newpipe.extractor.stream.Description;
import org.schabi.newpipe.extractor.stream.StreamExtractor;
import org.schabi.newpipe.extractor.stream.StreamInfoItem;
import org.schabi.newpipe.extractor.stream.StreamInfoItemsCollector;
import org.schabi.newpipe.extractor.stream.StreamType;
import org.schabi.newpipe.extractor.stream.VideoStream;
import org.schabi.newpipe.extractor.subscription.SubscriptionExtractor;
import org.schabi.newpipe.extractor.suggestion.SuggestionExtractor;

import org.jsoup.nodes.Document;

import static org.schabi.newpipe.extractor.StreamingService.ServiceInfo.MediaCapability.VIDEO;

final class NoodleService extends StreamingService {
    private record Topic(String id, String title, List<String> terms) { }
    private static final String PLAYBACK_AGENT = "stagefright/1.2 (Linux;Android 13)";
    private static final List<Topic> TOPICS = List.of(
            new Topic("Undressed", "Разделась", List.of("разделась")),
            new Topic("BDSM", "БДСМ", List.of("bdsm")),
            new Topic("Homemade", "Домашнее", List.of("домашнее", "сливы", "настоящее")),
            new Topic("Submissive", "Рабыня", List.of("рабыня")),
            new Topic("Spanking", "Порка", List.of("spanking")),
            new Topic("Humiliation", "Унижение", List.of("унижение")),
            new Topic("Forced fiction", "Заставили", List.of("заставил заставили")),
            new Topic("Students", "Студентки", List.of("студентки"))
    );

    private final PluginPreferences preferences;
    private final QueryVariants variants = new QueryVariants();

    NoodleService(final int serviceId, final PluginPreferences preferences) {
        super(serviceId, "Noodle Magazine", List.of(VIDEO));
        this.preferences = preferences;
    }

    @Override public String getBaseUrl() { return NoodleSite.MAIN; }

    boolean filtering() { return preferences.getBoolean("content_filter"); }

    @Override
    public LinkHandlerFactory getStreamLHFactory() {
        return new LinkHandlerFactory() {
            @Override public String getId(final String url) throws ParsingException {
                final String id = NoodleSite.videoId(url);
                if (id.isEmpty()) throw new ParsingException("Not a Noodle Magazine video");
                return id;
            }
            @Override public String getUrl(final String id) throws ParsingException {
                if (!id.matches("-?\\d+_\\d+")) throw new ParsingException("Invalid video ID");
                return NoodleSite.MAIN + "/watch/" + id;
            }
            @Override public boolean onAcceptUrl(final String url) { return !NoodleSite.videoId(url).isEmpty(); }
        };
    }

    @Override
    public SearchQueryHandlerFactory getSearchQHFactory() {
        return new SearchQueryHandlerFactory() {
            @Override
            public String getUrl(final String query, final List<FilterItem> content, final List<FilterItem> sort) {
                return NoodleSite.pageUrl(NoodleSite.MAIN, query, 0);
            }
        };
    }

    @Override
    public SearchExtractor getSearchExtractor(final SearchQueryHandler handler) {
        return new SearchExtractor(this, handler) {
            private List<String> terms;

            @Override
            public void onFetchPage(final Downloader host) {
                terms = variants.forSearch(host, handler.getSearchString());
            }

            private List<String> searchTerms() {
                if (terms == null) terms = variants.forSearch(getDownloader(), handler.getSearchString());
                return terms;
            }

            @Override
            protected InfoItemsPage<InfoItem> getInitialPageInternal() throws IOException, ExtractionException {
                return loadPage(getDownloader(), searchTerms(), null, getUrl());
            }

            @Override
            protected InfoItemsPage<InfoItem> getPageInternal(final Page page) throws IOException, ExtractionException {
                return loadPage(getDownloader(), searchTerms(), page, getUrl());
            }
        };
    }

    @Override
    public KioskList getKioskList() throws ExtractionException {
        final KioskList list = new KioskList(this);
        try {
            for (final Topic topic : TOPICS) {
                final String url = NoodleSite.pageUrl(NoodleSite.MAIN, topic.terms().get(0), 0);
                final ListLinkHandlerFactory handler = new ListLinkHandlerFactory() {
                    @Override public String getId(final String address) { return topic.id(); }
                    @Override public String getUrl(final String id, final List<FilterItem> content,
                                                   final List<FilterItem> sort) { return url; }
                    @Override public boolean onAcceptUrl(final String address) { return url.equals(address); }
                };
                list.addKioskEntry((service, address, id) -> new KioskExtractor<InfoItem>(service,
                        handler.fromId(id), id) {
                    @Override public void onFetchPage(final Downloader host) { }
                    @Override public String getName() { return topic.title(); }

                    @Override
                    public InfoItemsPage<InfoItem> getInitialPage() throws IOException, ExtractionException {
                        return loadPage(getDownloader(), topic.terms(), null, url);
                    }

                    @Override
                    public InfoItemsPage<InfoItem> getPage(final Page page) throws IOException, ExtractionException {
                        return loadPage(getDownloader(), topic.terms(), page, url);
                    }
                }, handler, topic.id());
            }
        } catch (Exception e) {
            throw new ExtractionException("Noodle Magazine categories could not be registered", e);
        }
        list.setDefaultKiosk(TOPICS.get(0).id());
        return list;
    }

    private InfoItemsPage<InfoItem> loadPage(final Downloader downloader, final List<String> terms,
                                            final Page page, final String tokenUrl)
            throws IOException, ExtractionException {
        final int offset = page == null ? 0 : Integer.parseInt(page.getId());
        final var seen = new LinkedHashSet<String>();
        if (page != null && page.getIds() != null) seen.addAll(page.getIds());
        final List<InfoItem> results = new ArrayList<>();
        final List<Throwable> errors = new ArrayList<>();
        boolean more = false;
        int successes = 0;
        for (String term : terms) {
            if (term.isBlank()) continue;
            try {
                final NoodleSite.Listing result = NoodleSite.listing(downloader, term, offset, filtering());
                successes++;
                more |= result.hasNext();
                for (NoodleSite.Card card : result.cards()) {
                    if (seen.add(card.id())) results.add(item(card));
                }
            } catch (IOException | ExtractionException e) {
                errors.add(e);
            }
        }
        if (successes == 0 && !errors.isEmpty()) {
            throw new ExtractionException("Noodle Magazine did not return results", errors.get(0));
        }
        final Page next = more && !results.isEmpty()
                ? new Page(tokenUrl, Integer.toString(offset + 1), new ArrayList<>(seen), null, null) : null;
        return new InfoItemsPage<>(results, next, errors);
    }

    private StreamInfoItem item(final NoodleSite.Card card) {
        final StreamInfoItem item = new StreamInfoItem(getServiceId(), card.url(), card.name(), StreamType.VIDEO_STREAM);
        item.setThumbnailUrl(card.cover());
        item.setDuration(card.duration());
        item.setUploaderName("Noodle Magazine");
        return item;
    }

    @Override
    public StreamExtractor getStreamExtractor(final LinkHandler handler) {
        return new StreamExtractor(this, handler) {
            private Document document;
            @Override public void onFetchPage(final Downloader host) throws IOException, ExtractionException {
                document = NoodleSite.video(host, handler.getOriginalUrl(), filtering());
            }
            @Override public String getName() { return NoodleSite.title(document); }
            @Override public String getThumbnailUrl() { return NoodleSite.cover(document); }
            @Override public List<String> getTags() { return NoodleSite.tags(document); }
            @Override public Description getDescription() { return new Description(NoodleSite.description(document), Description.PLAIN_TEXT); }
            @Override public long getLength() { return NoodleSite.duration(document); }
            @Override public int getAgeLimit() { return 18; }
            @Override public String getUploaderUrl() { return ""; }
            @Override public String getUploaderName() { return "Noodle Magazine"; }
            @Override public List<AudioStream> getAudioStreams() { return List.of(); }
            @Override public List<VideoStream> getVideoOnlyStreams() { return List.of(); }
            @Override public StreamType getStreamType() { return StreamType.VIDEO_STREAM; }

            @Override
            public List<VideoStream> getVideoStreams() throws ExtractionException {
                final List<VideoStream> streams = new ArrayList<>();
                for (NoodleSite.Media media : NoodleSite.media(document)) {
                    final String address = media.address();
                    final boolean hls = java.net.URI.create(address).getPath().endsWith(".m3u8");
                    streams.add(new VideoStream.Builder().setId("noodle-" + streams.size())
                            .setContent(address, true).setMediaFormat(MediaFormat.MPEG_4)
                            .setDeliveryMethod(hls ? DeliveryMethod.HLS : DeliveryMethod.PROGRESSIVE_HTTP)
                            .setResolution(NoodleSite.first(media.label(), "Unknown")).setIsVideoOnly(false)
                            .setRequestHeaders(Map.of("User-Agent", PLAYBACK_AGENT)).build());
                }
                if (streams.isEmpty()) throw new ExtractionException("В плейлисте нет источников видео");
                return streams;
            }

            @Override
            public StreamInfoItemsCollector getRelatedStreams() {
                final var block = document.selectFirst("#list_videos_related_videos_items, #list_videos");
                if (block == null) return null;
                final String current = NoodleSite.videoId(document.baseUri());
                final var collector = new StreamInfoItemsCollector(getServiceId());
                collector.addAll(NoodleSite.cards(block, "ru", filtering()).stream()
                        .filter(card -> !card.id().equals(current)).map(NoodleService.this::item).collect(java.util.stream.Collectors.toList()));
                return collector;
            }
        };
    }

    @Override public ListLinkHandlerFactory getChannelLHFactory() { return null; }
    @Override public ListLinkHandlerFactory getChannelTabLHFactory() { return null; }
    @Override public ListLinkHandlerFactory getPlaylistLHFactory() { return null; }
    @Override public ListLinkHandlerFactory getCommentsLHFactory() { return null; }
    @Override public SuggestionExtractor getSuggestionExtractor() { return null; }
    @Override public SubscriptionExtractor getSubscriptionExtractor() { return null; }
    @Override public ChannelExtractor getChannelExtractor(final ListLinkHandler handler) throws ExtractionException {
        throw new ExtractionException("Noodle Magazine has no channel catalogue");
    }
    @Override public ChannelTabExtractor getChannelTabExtractor(final ListLinkHandler handler) throws ExtractionException {
        throw new ExtractionException("Noodle Magazine has no channel pages");
    }
    @Override public PlaylistExtractor getPlaylistExtractor(final ListLinkHandler handler) throws ExtractionException {
        throw new ExtractionException("Noodle Magazine has no public playlist catalogue");
    }
    @Override public CommentsExtractor getCommentsExtractor(final ListLinkHandler handler) throws ExtractionException {
        throw new ExtractionException("Noodle Magazine comments are unavailable in PipePipe");
    }
}
