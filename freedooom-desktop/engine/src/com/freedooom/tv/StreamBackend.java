package com.freedooom.tv;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Direct HTTP streaming backend contract and verified implementations:
 *  - LeMovieBackend (embed.lemovie.site direct HLS API for movies & TV)
 *  - StremioBackend (HTTP Stremio add-on protocol: PlavioHD, HdHub, Yastream, Archive)
 *  - OpenSubtitlesBackend (opensubtitles-v3.strem.io free UTF-8 SRT subtitles)
 */
final class StreamBackend {
    static final String BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    static final String OPEN_SUBTITLES_BASE = "https://opensubtitles-v3.strem.io";

    private static final Pattern SIZE_RE = Pattern.compile("(?i)([0-9]+(?:\\.[0-9]+)?)\\s*(GB|MB)");
    private static final Pattern PLACEHOLDER_RE = Pattern.compile(
        "(?i)(?:signin\\.mp4|sign[_-]?in|donate|discord|telegram|patreon|ko-fi|buymeacoffee|support us|configure|must sign in|download only|error\\.mp4)");
    private static final Pattern EMBED_PAGE_RE = Pattern.compile(
        "(?i)(?:/embed/|vidsrc\\.|youtube\\.com|youtu\\.be|imdb\\.com|tmdb\\.org|discord\\.gg|t\\.me/)");
    private static final Pattern RES_TEXT_RE = Pattern.compile("([0-9]{3,4})x([0-9]{3,4})");

    static final class Spec {
        final String id;
        final String name;
        final String type;
        final String baseUrl;
        final String referer;
        final Set<String> mediaTypes;
        final Set<String> idSchemes;
        final int priority;
        final int stage;
        final boolean supports4K;
        final boolean enabled;
        /** Read timeout for the stream listing. Slow indexes search their upstream on every request. */
        final int listingTimeoutMs;

        Spec(String id, String name, String type, String baseUrl, String referer,
             Set<String> mediaTypes, Set<String> idSchemes, int priority, int stage,
             boolean supports4K, boolean enabled) {
            this(id, name, type, baseUrl, referer, mediaTypes, idSchemes, priority, stage, supports4K, enabled, 0);
        }

        Spec(String id, String name, String type, String baseUrl, String referer,
             Set<String> mediaTypes, Set<String> idSchemes, int priority, int stage,
             boolean supports4K, boolean enabled, int listingTimeoutMs) {
            this.id = id;
            this.name = name;
            this.type = type;
            this.baseUrl = baseUrl != null ? baseUrl.replaceAll("/+$", "") : "";
            this.referer = referer != null ? referer : "";
            this.mediaTypes = mediaTypes;
            this.idSchemes = idSchemes;
            this.priority = priority;
            this.stage = stage;
            this.supports4K = supports4K;
            this.enabled = enabled;
            this.listingTimeoutMs = Math.max(0, Math.min(listingTimeoutMs, 18000));
        }

        boolean supports(MediaIdentity identity) {
            if (!enabled || identity == null) return false;
            // Cinemeta groups both films under one IMDb ID. Only the index checks
            // individual filenames for the second film before accepting results.
            if ("tt1954470".equals(identity.imdbId) && "part2".equals(identity.edition)
                    && !"archive-index".equals(id)) return false;
            if (!mediaTypes.contains(identity.mediaType)) return false;
            if (identity.isSeries() && !identity.hasEpisode()) return false;
            boolean hasImdb = idSchemes.contains("imdb") && !identity.imdbId.isEmpty();
            boolean hasTmdb = idSchemes.contains("tmdb") && !identity.tmdbId.isEmpty();
            boolean hasTitle = idSchemes.contains("title") && !identity.title.isEmpty();
            return hasImdb || hasTmdb || hasTitle;
        }
    }

    static final class FetchResult {
        final String providerId;
        final String providerName;
        final List<StreamSniffer.StreamInfo> streams;
        final List<StreamSniffer.SubtitleTrack> subtitles;
        enum Status { OK, TIMEOUT, ERROR, UNVERIFIED }
        final Status status;
        final boolean failed;
        final long elapsedMs;

        FetchResult(String providerId, String providerName, List<StreamSniffer.StreamInfo> streams,
                    List<StreamSniffer.SubtitleTrack> subtitles, boolean failed, long elapsedMs) {
            this(providerId, providerName, streams, subtitles, failed ? Status.ERROR : Status.OK, elapsedMs);
        }

        FetchResult(String providerId, String providerName, List<StreamSniffer.StreamInfo> streams,
                    List<StreamSniffer.SubtitleTrack> subtitles, Status status, long elapsedMs) {
            this.providerId = providerId;
            this.providerName = providerName;
            this.streams = streams != null ? streams : Collections.emptyList();
            this.subtitles = subtitles != null ? subtitles : Collections.emptyList();
            this.status = status;
            this.failed = status == Status.ERROR;
            this.elapsedMs = elapsedMs;
        }
    }

    interface Provider {
        Spec spec();
        FetchResult resolve(MediaIdentity identity, ProviderHealth health, ExecutorService verifyPool);
    }

    /** Parses assets/backends.json into an ordered list of validated Backend Specs. */
    static List<Spec> loadSpecs(String jsonText) {
        List<Spec> out = new ArrayList<>();
        List<Object> arr = MiniJson.asArray(MiniJson.parse(jsonText));
        if (arr == null) return out;
        for (Object item : arr) {
            Map<String, Object> o = MiniJson.asObject(item);
            if (o == null) continue;
            String id = MiniJson.str(o, "id").trim();
            String name = MiniJson.str(o, "name").trim();
            String type = MiniJson.str(o, "type").trim().toLowerCase(Locale.ROOT);
            String baseUrl = MiniJson.str(o, "baseUrl").trim();
            if (id.isEmpty() || !baseUrl.startsWith("https://")) continue;
            if (!"lemovie".equals(type) && !"stremio".equals(type)
                    && !"vegaplay".equals(type) && !"archive-direct".equals(type)) continue;
            Set<String> types = new LinkedHashSet<>();
            List<Object> mt = MiniJson.asArray(o.get("mediaTypes"));
            if (mt != null) {
                for (Object t : mt) if (t instanceof String) types.add(((String) t).toLowerCase(Locale.ROOT));
            }
            Set<String> schemes = new LinkedHashSet<>();
            List<Object> sc = MiniJson.asArray(o.get("idSchemes"));
            if (sc != null) {
                for (Object s : sc) if (s instanceof String) schemes.add(((String) s).toLowerCase(Locale.ROOT));
            }
            String maxQ = MiniJson.str(o, "maxQuality");
            boolean is4k = maxQ.toLowerCase(Locale.ROOT).contains("4k") || maxQ.contains("2160");
            out.add(new Spec(
                id,
                name.isEmpty() ? id : name,
                type,
                baseUrl,
                MiniJson.str(o, "referer"),
                types,
                schemes,
                MiniJson.numInt(o, "priority", 50),
                MiniJson.numInt(o, "stage", 2),
                is4k,
                MiniJson.bool(o, "enabled", true),
                MiniJson.numInt(o, "listingTimeoutMs", 0)
            ));
        }
        out.sort((a, b) -> Integer.compare(a.priority, b.priority));
        return out;
    }

    static List<Provider> buildProviders(List<Spec> specs) {
        List<Provider> out = new ArrayList<>();
        for (Spec s : specs) {
            if ("lemovie".equals(s.type)) out.add(new LeMovieProvider(s));
            else if ("vegaplay".equals(s.type)) out.add(new VegaPlayProvider(s));
            else if ("archive-direct".equals(s.type)) out.add(new ArchiveDirectProvider(s));
            else if ("stremio".equals(s.type)) out.add(new StremioProvider(s));
        }
        return out;
    }

    /** Redacts query params / signed tokens so temporary URLs never leak into logs. */
    static String safeHost(String url) {
        if (url == null || url.isEmpty()) return "";
        try {
            URL u = new URL(url);
            return u.getHost() != null ? u.getHost() : "";
        } catch (Exception e) {
            return "";
        }
    }

    static String httpGet(String url, Map<String, String> headers, int connectMs, int readMs, int maxBytes) throws IOException {
        String current = url;
        for (int hop = 0; hop < 5; hop++) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(current).openConnection();
                conn.setConnectTimeout(connectMs);
                conn.setReadTimeout(readMs);
                conn.setInstanceFollowRedirects(false);
                conn.setRequestProperty("User-Agent", BROWSER_UA);
                conn.setRequestProperty("Accept", "application/json, */*");
                if (headers != null) {
                    for (Map.Entry<String, String> e : headers.entrySet()) {
                        if (e.getKey() != null && e.getValue() != null && !e.getValue().isEmpty()) {
                            conn.setRequestProperty(e.getKey(), e.getValue());
                        }
                    }
                }
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || loc.isEmpty()) throw new IOException("HTTP " + code);
                    current = new URL(new URL(current), loc).toString();
                    continue;
                }
                if (code == 404 || code == 204) return "";
                if (code < 200 || code >= 300) throw new IOException("HTTP " + code);
                try (InputStream in = conn.getInputStream()) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int n;
                    while (out.size() < maxBytes && (n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                    }
                    return new String(out.toByteArray(), StandardCharsets.UTF_8);
                }
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        throw new IOException("Too many redirects");
    }

    /** Direct HTTP HLS provider for embed.lemovie.site (sub-second movies & TV with native multi-audio). */
    static final class LeMovieProvider implements Provider {
        private final Spec spec;

        LeMovieProvider(Spec spec) {
            this.spec = spec;
        }

        @Override public Spec spec() { return spec; }

        @Override public FetchResult resolve(MediaIdentity id, ProviderHealth health, ExecutorService verifyPool) {
            long start = System.currentTimeMillis();
            if (!spec.supports(id) || id.tmdbId.isEmpty()) {
                return new FetchResult(spec.id, spec.name, Collections.emptyList(), Collections.emptyList(), false, 0L);
            }
            String checkUrl = id.isSeries()
                ? spec.baseUrl + "/api/check/tv/" + id.tmdbId + "/" + id.season + "/" + id.episode
                : spec.baseUrl + "/api/check/movie/" + id.tmdbId;
            String playlistUrl = id.isSeries()
                ? spec.baseUrl + "/playlist-linode/tv/" + id.tmdbId + "/" + id.season + "/" + id.episode + "/master.m3u8"
                : spec.baseUrl + "/playlist-linode/movie/" + id.tmdbId + "/master.m3u8";
            if (health != null && (health.isUrlDead(playlistUrl) || health.isMislabeledAudio(id.canonicalTitleId(), playlistUrl))) {
                return new FetchResult(spec.id, spec.name, Collections.emptyList(), Collections.emptyList(), false, 0L);
            }
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("User-Agent", BROWSER_UA);
            headers.put("Referer", spec.referer.isEmpty() ? (spec.baseUrl + "/") : spec.referer);
            headers.put("Origin", spec.baseUrl);
            try {
                String checkJson = httpGet(checkUrl, headers, 3000, 3500, 65536);
                if (checkJson.isEmpty()) {
                    return new FetchResult(spec.id, spec.name, Collections.emptyList(), Collections.emptyList(),
                        false, System.currentTimeMillis() - start);
                }
                Map<String, Object> obj = MiniJson.asObject(MiniJson.parse(checkJson));
                if (obj == null || !MiniJson.bool(obj, "available", false)) {
                    return new FetchResult(spec.id, spec.name, Collections.emptyList(), Collections.emptyList(),
                        false, System.currentTimeMillis() - start);
                }
                int hintedW = 0, hintedH = 0;
                String resText = MiniJson.str(obj, "resolution");
                Matcher rm = RES_TEXT_RE.matcher(resText);
                if (rm.find()) {
                    try {
                        hintedW = Integer.parseInt(rm.group(1));
                        hintedH = Integer.parseInt(rm.group(2));
                    } catch (NumberFormatException ignored) {}
                }
                Map<String, String> mediaHeaders = new LinkedHashMap<>();
                mediaHeaders.put("User-Agent", BROWSER_UA);
                mediaHeaders.put("Referer", spec.baseUrl + "/");
                String m3u8 = httpGet(playlistUrl, mediaHeaders, 3000, 3500, 131072);
                StreamSniffer.StreamInfo info = StreamSniffer.parsePlaylist(playlistUrl, mediaHeaders, m3u8);
                if (info == null) {
                    return new FetchResult(spec.id, spec.name, Collections.emptyList(), Collections.emptyList(),
                        false, System.currentTimeMillis() - start);
                }
                // Segments are PNG-wrapped and XOR-scrambled; StripPrefixDataSource unwraps them.
                // Upload gaps come back as a bare PNG, so sample the timeline and refuse gapped titles.
                if (hasImageObfuscatedFmp4(playlistUrl, m3u8, mediaHeaders)
                        && countMissingSegments(playlistUrl, m3u8, mediaHeaders, 8) != 0) {
                    if (health != null) health.markUrlDead(playlistUrl);
                    return new FetchResult(spec.id, spec.name, Collections.emptyList(), Collections.emptyList(),
                        FetchResult.Status.UNVERIFIED, System.currentTimeMillis() - start);
                }
                if (hintedH > info.effectiveHeight()) {
                    info = info.withHints("", hintedH);
                }
                info = info.withProvider(spec.id, spec.name,
                    hintedW > 0 ? (hintedW + "x" + hintedH + " HLS") : "HLS", 0L);
                return new FetchResult(spec.id, spec.name, Collections.singletonList(info),
                    Collections.emptyList(), false, System.currentTimeMillis() - start);
            } catch (IOException e) {
                return new FetchResult(spec.id, spec.name, Collections.emptyList(), Collections.emptyList(),
                    true, System.currentTimeMillis() - start);
            }
        }

        /**
         * Samples segments across the main video and audio playlists. Returns how many were
         * bare PNG wrappers (missing media), or -1 when the playlists could not be checked.
         */
        static int countMissingSegments(String masterUrl, String masterM3u8, Map<String, String> headers, int samples) {
            List<String> playlists = new ArrayList<>();
            for (String rawLine : masterM3u8.split("\n")) {
                String line = rawLine.trim();
                if (line.startsWith("#EXT-X-MEDIA:") && line.contains("TYPE=AUDIO")) {
                    Matcher m = Pattern.compile("URI=\"([^\"]+)\"").matcher(line);
                    if (m.find() && playlists.size() < 3) playlists.add(m.group(1));
                } else if (!line.isEmpty() && !line.startsWith("#") && playlists.stream().noneMatch(line::equals)) {
                    playlists.add(0, line);
                }
            }
            int missing = 0;
            long deadline = System.currentTimeMillis() + 5000L;
            try {
                for (String ref : playlists) {
                    if (System.currentTimeMillis() > deadline) return -1;
                    String playlistUrl = new URL(new URL(masterUrl), ref).toString();
                    String body = httpGet(playlistUrl, headers, 2500, 3500, 1 << 20);
                    List<String> segments = new ArrayList<>();
                    for (String rawLine : body.split("\n")) {
                        String line = rawLine.trim();
                        if (!line.isEmpty() && !line.startsWith("#")) segments.add(new URL(new URL(playlistUrl), line).toString());
                    }
                    if (segments.isEmpty()) return -1;
                    int count = Math.min(samples, segments.size());
                    for (int i = 0; i < count; i++) {
                        String seg = segments.get((int) ((long) i * (segments.size() - 1) / Math.max(1, count - 1)));
                        long size = remoteSize(seg, headers);
                        if (size < 0) return -1;
                        // One gap is enough to refuse the title; stop probing.
                        if (size <= 4096) return ++missing;
                    }
                }
            } catch (IOException e) {
                return -1;
            }
            return missing;
        }

        private static long remoteSize(String url, Map<String, String> headers) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(2500);
                conn.setReadTimeout(3000);
                conn.setRequestProperty("Range", "bytes=0-0");
                for (Map.Entry<String, String> e : headers.entrySet()) conn.setRequestProperty(e.getKey(), e.getValue());
                int code = conn.getResponseCode();
                if (code == 206) {
                    String range = conn.getHeaderField("Content-Range");
                    int slash = range != null ? range.lastIndexOf('/') : -1;
                    if (slash > 0) return Long.parseLong(range.substring(slash + 1).trim());
                }
                if (code == 200) return conn.getContentLengthLong();
                return -1L;
            } catch (Exception e) {
                return -1L;
            } finally {
                if (conn != null) conn.disconnect();
            }
        }

        static boolean isImageObfuscatedHeader(byte[] head) {
            if (head == null || head.length < 4) return false;
            boolean png = (head[0] & 0xFF) == 0x89 && head[1] == 'P' && head[2] == 'N' && head[3] == 'G';
            boolean gif = head[0] == 'G' && head[1] == 'I' && head[2] == 'F' && head[3] == '8';
            boolean jpg = (head[0] & 0xFF) == 0xFF && (head[1] & 0xFF) == 0xD8 && (head[2] & 0xFF) == 0xFF;
            return png || gif || jpg;
        }

        private static boolean hasImageObfuscatedFmp4(String masterUrl, String masterM3u8, Map<String, String> headers) {
            if (masterM3u8 == null || masterM3u8.isEmpty()) return false;
            String variantRef = "";
            for (String rawLine : masterM3u8.split("\n")) {
                String line = rawLine.trim();
                if (!line.isEmpty() && !line.startsWith("#")) { variantRef = line; break; }
            }
            if (variantRef.isEmpty()) return false;
            HttpURLConnection conn = null;
            try {
                String variantUrl = new URL(new URL(masterUrl), variantRef).toString();
                String variant = httpGet(variantUrl, headers, 2000, 2500, 4096);
                int mapIdx = variant.indexOf("#EXT-X-MAP:");
                if (mapIdx < 0) return false;
                int uriStart = variant.indexOf("URI=\"", mapIdx);
                if (uriStart < 0) return false;
                int uriEnd = variant.indexOf('"', uriStart + 5);
                if (uriEnd <= uriStart + 5) return false;
                String mapUrl = new URL(new URL(variantUrl), variant.substring(uriStart + 5, uriEnd)).toString();
                conn = (HttpURLConnection) new URL(mapUrl).openConnection();
                conn.setInstanceFollowRedirects(true);
                conn.setConnectTimeout(2000);
                conn.setReadTimeout(2500);
                conn.setRequestProperty("Range", "bytes=0-15");
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    conn.setRequestProperty(e.getKey(), e.getValue());
                }
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) return false;
                byte[] buf = new byte[16];
                try (InputStream in = conn.getInputStream()) {
                    int n = in.read(buf);
                    if (n < 4) return false;
                    return isImageObfuscatedHeader(buf);
                }
            } catch (Exception ignored) {
                return false;
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
    }

    /** Raw unverified candidate parsed from a Stremio stream JSON response. */
    static final class RawStremioCandidate {
        final String url;
        final Map<String, String> headers;
        final String displaySource;
        final String releaseLabel;
        final int heightHint;
        final List<String> audioLanguages;
        final long fileSizeBytes;
        final List<StreamSniffer.SubtitleTrack> subtitles;

        RawStremioCandidate(String url, Map<String, String> headers, String displaySource, String releaseLabel,
                            int heightHint, List<String> audioLanguages, long fileSizeBytes,
                            List<StreamSniffer.SubtitleTrack> subtitles) {
            this.url = url;
            this.headers = headers;
            this.displaySource = displaySource;
            this.releaseLabel = releaseLabel;
            this.heightHint = heightHint;
            this.audioLanguages = audioLanguages;
            this.fileSizeBytes = fileSizeBytes;
            this.subtitles = subtitles;
        }
    }

    /** Parses a Stremio stream/{type}/{id}.json payload into direct HTTP playable candidates only. */
    static List<RawStremioCandidate> parseStremioStreams(String jsonText, String providerName) {
        List<RawStremioCandidate> out = new ArrayList<>();
        Map<String, Object> root = MiniJson.asObject(MiniJson.parse(jsonText));
        if (root == null) return out;
        List<Object> streams = MiniJson.asArray(root.get("streams"));
        if (streams == null) return out;
        Set<String> seen = new LinkedHashSet<>();
        for (Object item : streams) {
            Map<String, Object> s = MiniJson.asObject(item);
            if (s == null) continue;
            // Direct HTTPS/HTTP streams only — skip torrent infoHash-only, YouTube, and externalUrl-only links
            String url = MiniJson.str(s, "url").trim();
            if (url.isEmpty() || (!url.startsWith("https://") && !url.startsWith("http://"))) continue;
            if (!s.containsKey("url") || !MiniJson.str(s, "infoHash").isEmpty() || !MiniJson.str(s, "ytId").isEmpty()) continue;
            if (EMBED_PAGE_RE.matcher(url).find() || StreamSniffer.isNoiseUrl(url)) continue;
            String name = MiniJson.str(s, "name").replace('\n', ' ').replaceAll("\\s+", " ").trim();
            String title = MiniJson.str(s, "title").replace('\n', ' ').replaceAll("\\s+", " ").trim();
            String desc = MiniJson.str(s, "description").replace('\n', ' ').replaceAll("\\s+", " ").trim();
            String combined = (name + " " + title + " " + desc).trim();
            if (PLACEHOLDER_RE.matcher(combined).find() || PLACEHOLDER_RE.matcher(url).find()) continue;
            if (!seen.add(url)) continue;

            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("User-Agent", BROWSER_UA);
            long sizeBytes = 0L;
            Map<String, Object> hints = MiniJson.asObject(s.get("behaviorHints"));
            if (hints != null) {
                sizeBytes = MiniJson.numLong(hints, "videoSize", 0L);
                Map<String, Object> proxy = MiniJson.asObject(hints.get("proxyHeaders"));
                Map<String, Object> req = proxy != null ? MiniJson.asObject(proxy.get("request")) : null;
                if (req != null) {
                    for (Map.Entry<String, Object> e : req.entrySet()) {
                        if (e.getValue() instanceof String && !((String) e.getValue()).isEmpty()) {
                            headers.put(e.getKey(), (String) e.getValue());
                        }
                    }
                }
            }
            if (sizeBytes <= 0L) {
                sizeBytes = parseSizeBytes(combined);
            }
            int height = StreamSniffer.inferHeightFromText(combined);
            if (height == 0) height = StreamSniffer.inferHeightFromUrl(url);
            List<String> langs = StreamSniffer.extractLanguagesFromText(combined);

            List<StreamSniffer.SubtitleTrack> subs = new ArrayList<>();
            List<Object> rawSubs = MiniJson.asArray(s.get("subtitles"));
            if (rawSubs != null) {
                for (Object subObj : rawSubs) {
                    Map<String, Object> sub = MiniJson.asObject(subObj);
                    if (sub == null) continue;
                    String subUrl = MiniJson.str(sub, "url").trim();
                    if (!subUrl.startsWith("https://")) continue;
                    String langRaw = MiniJson.str(sub, "lang").trim();
                    String canon = StreamSniffer.canonicalLanguage(langRaw);
                    String code = canon != null ? StreamSniffer.isoCode(canon) : (langRaw.isEmpty() ? "und" : langRaw);
                    String label = canon != null ? canon : (langRaw.isEmpty() ? "Subtitles" : langRaw);
                    String mime = subUrl.toLowerCase(Locale.ROOT).contains(".vtt") ? "text/vtt" : "application/x-subrip";
                    subs.add(new StreamSniffer.SubtitleTrack(subUrl, code, label, mime));
                }
            }
            String displaySrc = providerName;
            String release = !title.isEmpty() ? title : (!desc.isEmpty() ? desc : name);
            if (release.length() > 96) release = release.substring(0, 96);
            out.add(new RawStremioCandidate(url, headers, displaySrc, release, height, langs, sizeBytes, subs));
        }
        return out;
    }

    static long parseSizeBytes(String text) {
        if (text == null || text.isEmpty()) return 0L;
        Matcher m = SIZE_RE.matcher(text);
        if (!m.find()) return 0L;
        try {
            double val = Double.parseDouble(m.group(1));
            String unit = m.group(2).toUpperCase(Locale.ROOT);
            return "GB".equals(unit) ? (long) (val * 1024 * 1024 * 1024) : (long) (val * 1024 * 1024);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    /** Direct Stremio HTTP stream add-on client with parallel byte-range verification (rejects dead 400/403/404 mirrors). */
    static final class StremioProvider implements Provider {
        private static final int MAX_VERIFY_CANDIDATES = 10;
        private static final Pattern MOVIE_JUNK_RE = Pattern.compile(
            "(?i)(?:\\bs\\d{1,2}e\\d{1,2}\\b|\\b[1-9]\\s*minutes?\\b|\\btrailer\\b|\\bteaser\\b|\\bsample\\b)");
        private static final Pattern SINGLE_EP_SE_RE = Pattern.compile(
            "(?i)(?:^|[^a-z0-9])s0*(\\d{1,2})[ ._-]?e0*(\\d{1,3})(?![ ._-]?[-–][ ._-]?e?\\d)(?:$|[^a-z0-9])");
        private static final Pattern SINGLE_EP_X_RE = Pattern.compile(
            "(?i)(?:^|[^a-z0-9])(\\d{1,2})x0*(\\d{1,3})(?![ ._-]?[-–][ ._-]?\\d)(?:$|[^a-z0-9])");
        private static final Pattern PACK_EP_RANGE_RE = Pattern.compile(
            "(?i)(?:^|[^a-z0-9])s0*\\d{1,2}[ ._-]?e0*\\d{1,3}[ ._-]?[-–][ ._-]?e?\\d{1,3}(?:$|[^a-z0-9])");
        private final Spec spec;

        StremioProvider(Spec spec) {
            this.spec = spec;
        }

        @Override public Spec spec() { return spec; }

        static boolean matchesArchiveFile(String url, MediaIdentity movie) {
            try {
                java.net.URI uri = java.net.URI.create(url);
                if (!"https".equals(uri.getScheme()) || !"archive.org".equals(uri.getHost())
                        || !uri.getPath().startsWith("/download/")) return false;
                String path = uri.getPath();
                String file = " " + ArchiveDirectProvider.normalizeTitle(path.substring(path.lastIndexOf('/') + 1)) + " ";
                String title = ArchiveDirectProvider.normalizeTitle(movie.title);
                if ("tt1954470".equals(movie.imdbId)) {
                    title = "gangs of wasseypur";
                    String part = "part2".equals(movie.edition) ? "2" : "1";
                    if (!file.matches(".* part ?" + part + " .*")) return false;
                }
                return !title.isEmpty() && movie.year.matches("[0-9]{4}")
                    && file.contains(" " + title + " ") && file.contains(" " + movie.year + " ");
            } catch (IllegalArgumentException malformed) {
                return false;
            }
        }

        private static final Pattern RATE_LIMIT_RE = Pattern.compile(
            "(?i)(?:rate[ _-]?limit|too many requests?|demasiados[ _]pedidos|retry after)");

        /** A listing whose only entries are a "Rate Limit / Retry after N minutes" placeholder. */
        static boolean isRateLimitListing(String json) {
            Map<String, Object> root = MiniJson.asObject(MiniJson.parse(json));
            List<Object> streams = root == null ? null : MiniJson.asArray(root.get("streams"));
            if (streams == null || streams.isEmpty()) return false;
            for (Object item : streams) {
                Map<String, Object> st = MiniJson.asObject(item);
                if (st == null) return false;
                String text = MiniJson.str(st, "name") + " " + MiniJson.str(st, "title") + " " + MiniJson.str(st, "description");
                if (!RATE_LIMIT_RE.matcher(text).find()) return false;
            }
            return true;
        }

        static boolean isMovieJunkCandidate(RawStremioCandidate c) {
            return isMovieJunkCandidate(c, null);
        }

        private static final Pattern STATED_RUNTIME_RE = Pattern.compile(
            "(?i)\\b(\\d{1,2})\\s*hours?\\s+(\\d{1,2})\\s*minutes?\\b");
        private static final Pattern FIRST_EPISODE_RE = Pattern.compile("(?i)\\bs0?1\\s*e0?1\\b");

        /**
         * kisskh (via Yastream) files every film as "Title S01E01 · 1 hours 58 minutes". Keep such a
         * label when it is episode one and its stated running time matches the film's runtime.
         */
        static boolean isMovieJunkCandidate(RawStremioCandidate c, MediaIdentity id) {
            if (c == null || c.releaseLabel == null || !MOVIE_JUNK_RE.matcher(c.releaseLabel).find()) return false;
            if (id == null || id.runtimeMinutes <= 0 || !FIRST_EPISODE_RE.matcher(c.releaseLabel).find()) return true;
            Matcher m = STATED_RUNTIME_RE.matcher(c.releaseLabel);
            if (!m.find()) return true;
            int minutes = Integer.parseInt(m.group(1)) * 60 + Integer.parseInt(m.group(2));
            if (minutes < 40) return true;
            // Any other junk word (trailer, sample) still rejects it.
            String rest = STATED_RUNTIME_RE.matcher(FIRST_EPISODE_RE.matcher(c.releaseLabel).replaceAll(" ")).replaceAll(" ");
            if (MOVIE_JUNK_RE.matcher(rest).find()) return true;
            return Math.abs(minutes - id.runtimeMinutes) > Math.max(8, id.runtimeMinutes / 10);
        }

        /** Returns +1 if text explicitly matches S<season>E<episode>, -1 if it names a different episode, 0 if untagged/pack. */
        static int episodeMatchStatus(String text, int wantSeason, int wantEpisode) {
            if (text == null || text.isEmpty() || wantEpisode <= 0) return 0;
            if (PACK_EP_RANGE_RE.matcher(text).find()) return 0;
            Matcher m = SINGLE_EP_SE_RE.matcher(text);
            if (!m.find()) {
                m = SINGLE_EP_X_RE.matcher(text);
                if (!m.find()) return 0;
            }
            try {
                int s = Integer.parseInt(m.group(1));
                int e = Integer.parseInt(m.group(2));
                return (s == wantSeason && e == wantEpisode) ? 1 : -1;
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }

        private static List<RawStremioCandidate> disambiguateBulkSeriesCandidates(
                List<RawStremioCandidate> candidates, MediaIdentity id, ExecutorService verifyPool) {
            if (!id.isSeries() || !id.hasEpisode() || verifyPool == null) return candidates;
            List<RawStremioCandidate> untaggedDirect = new ArrayList<>();
            for (RawStremioCandidate c : candidates) {
                if (!StreamSniffer.isHls(c.url) && !StreamSniffer.isDash(c.url)
                        && episodeMatchStatus(c.releaseLabel, id.season, id.episode) == 0) {
                    untaggedDirect.add(c);
                }
            }
            if (untaggedDirect.size() < 6) return candidates;
            int cap = Math.min(untaggedDirect.size(), 24);
            // Submit from the end first: multi-quality dumps usually list 480p -> 720p -> 1080p -> 2160p
            List<RawStremioCandidate> probeList = new ArrayList<>(cap);
            for (int i = untaggedDirect.size() - 1; i >= untaggedDirect.size() - cap; i--) {
                probeList.add(untaggedDirect.get(i));
            }
            Map<String, RawStremioCandidate> enrichedByUrl = new LinkedHashMap<>();
            Set<String> dropUrls = new LinkedHashSet<>();
            ExecutorCompletionService<Object[]> ecs = new ExecutorCompletionService<>(verifyPool);
            List<Future<Object[]>> futures = new ArrayList<>(probeList.size());
            for (RawStremioCandidate c : probeList) {
                futures.add(ecs.submit(() -> new Object[]{c, StreamSniffer.probeHead(c.url, c.headers, 2000)}));
            }
            long deadline = System.currentTimeMillis() + 2600L;
            long earlyCut = 0L;
            int matchedCount = 0;
            int done = 0;
            try {
                while (done < futures.size()) {
                    long target = earlyCut > 0L ? Math.min(deadline, earlyCut) : deadline;
                    long waitMs = target - System.currentTimeMillis();
                    if (waitMs <= 0L) break;
                    Future<Object[]> f = ecs.poll(waitMs, TimeUnit.MILLISECONDS);
                    if (f == null) break;
                    done++;
                    try {
                        Object[] pair = f.get();
                        RawStremioCandidate orig = (RawStremioCandidate) pair[0];
                        StreamSniffer.HeadInfo hi = (StreamSniffer.HeadInfo) pair[1];
                        if (hi == null) continue;
                        String ctl = hi.contentType.toLowerCase(Locale.ROOT);
                        if (hi.status == 404 || hi.status == 410 || ctl.contains("zip") || ctl.contains("rar") || ctl.contains("html")) {
                            dropUrls.add(orig.url);
                            continue;
                        }
                        int match = episodeMatchStatus(hi.fileName, id.season, id.episode);
                        if (match == -1) {
                            dropUrls.add(orig.url);
                        } else if (match == 1) {
                            matchedCount++;
                            int realH = Math.max(orig.heightHint, StreamSniffer.inferHeightFromText(hi.fileName));
                            long realSz = Math.max(orig.fileSizeBytes, hi.contentLength);
                            String realLabel = !hi.fileName.isEmpty() ? hi.fileName : orig.releaseLabel;
                            enrichedByUrl.put(orig.url, new RawStremioCandidate(
                                orig.url, orig.headers, orig.displaySource, realLabel, realH,
                                orig.audioLanguages, realSz, orig.subtitles));
                            if (realH >= 1080 && earlyCut == 0L) {
                                earlyCut = System.currentTimeMillis() + 450L;
                            }
                        }
                    } catch (Exception ignored) {}
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } finally {
                for (Future<Object[]> f : futures) {
                    if (!f.isDone()) f.cancel(true);
                }
            }
            if (matchedCount == 0 && dropUrls.isEmpty()) return candidates;
            Set<String> untaggedSet = new LinkedHashSet<>();
            for (RawStremioCandidate c : untaggedDirect) untaggedSet.add(c.url);
            List<RawStremioCandidate> out = new ArrayList<>();
            for (RawStremioCandidate c : candidates) {
                if (dropUrls.contains(c.url)) continue;
                RawStremioCandidate enriched = enrichedByUrl.get(c.url);
                if (enriched != null) {
                    out.add(enriched);
                } else if (matchedCount > 0 && untaggedSet.contains(c.url)) {
                    // Once we have confirmed exact-episode files from this bulk dump, skip unprobed stragglers
                    continue;
                } else {
                    out.add(c);
                }
            }
            return out;
        }

        // A cold listing can time out while its upstream source search finishes.
        // Retry only that provider, once, leaving time for media verification.
        static String fetchListing(String url, boolean movie, int readMs) throws IOException {
            long started = System.nanoTime();
            try {
                return httpGet(url, null, 3500, readMs, 524288);
            } catch (java.net.SocketTimeoutException slow) {
                long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                if (!movie || Thread.currentThread().isInterrupted() || elapsed >= 10000L) throw slow;
                return httpGet(url, null, 1500, (int) Math.min(3200L, 11000L - elapsed), 524288);
            }
        }

        @Override public FetchResult resolve(MediaIdentity id, ProviderHealth health, ExecutorService verifyPool) {
            long start = System.currentTimeMillis();
            String stremioId = id.stremioId();
            if (!spec.supports(id) || stremioId.isEmpty()) {
                return new FetchResult(spec.id, spec.name, Collections.emptyList(), Collections.emptyList(), false, 0L);
            }
            String url = spec.baseUrl + "/stream/" + id.mediaType + "/" + stremioId + ".json";
            StreamSniffer.refreshPixeldrainQuota();
            try {
                String json = spec.listingTimeoutMs > 0
                    ? httpGet(url, null, 3500, spec.listingTimeoutMs, 524288)
                    : fetchListing(url, !id.isSeries(), 7500);
                if (json.isEmpty()) {
                    return new FetchResult(spec.id, spec.name, Collections.emptyList(), Collections.emptyList(),
                        false, System.currentTimeMillis() - start);
                }
                List<RawStremioCandidate> raw = parseStremioStreams(json, spec.name);
                if (raw.isEmpty() && isRateLimitListing(json)) {
                    System.out.println("Freedooom provider " + spec.name + " is rate limiting this network");
                    return new FetchResult(spec.id, spec.name, Collections.emptyList(), Collections.emptyList(),
                        true, System.currentTimeMillis() - start);
                }
                if (raw.isEmpty()) {
                    return new FetchResult(spec.id, spec.name, Collections.emptyList(), Collections.emptyList(),
                        false, System.currentTimeMillis() - start);
                }
                refreshStaleMirrors(url, raw);
                // Pre-rank raw candidates by requested/original audio + 4K quality so we verify the best mirrors first!
                List<RawStremioCandidate> filtered = new ArrayList<>();
                for (RawStremioCandidate c : raw) {
                    if (!id.isSeries() && isMovieJunkCandidate(c, id)) continue;
                    if ("archive-index".equals(spec.id) && !matchesArchiveFile(c.url, id)) continue;
                    if (id.isSeries() && id.hasEpisode() && episodeMatchStatus(c.releaseLabel, id.season, id.episode) == -1) {
                        continue;
                    }
                    if (health != null && (health.isUrlDead(c.url) || health.isMislabeledAudio(id.canonicalTitleId(), c.url))) {
                        continue;
                    }
                    filtered.add(c);
                }
                filtered = disambiguateBulkSeriesCandidates(filtered, id, verifyPool);
                filtered.sort(probeOrder(id));

                List<RawStremioCandidate> toVerify = uhdMirrors(filtered, 5);
                // Leave a slot in the first probe group for the best remaining HD
                // candidate before reserving further slots for multi-audio mirrors.
                for (RawStremioCandidate c : filtered) {
                    if (probeTier(c) == 3 && !toVerify.contains(c)) {
                        toVerify.add(c);
                        break;
                    }
                }
                // Multi-audio labels often list only the default dub. Probe the container
                // before rejecting an HD mirror for missing the requested track.
                for (RawStremioCandidate c : filtered) {
                    if (toVerify.size() >= 8) break;
                    if (probeTier(c) == 3 && c.releaseLabel.toLowerCase(Locale.ROOT).contains("multi")
                            && !toVerify.contains(c)) toVerify.add(c);
                }
                if (id.isSeries() && id.hasEpisode()) {
                    int hdEpReserved = 0;
                    for (RawStremioCandidate c : filtered) {
                        if (hdEpReserved >= 2) break;
                        if (c.heightHint >= 1080 && episodeMatchStatus(c.releaseLabel, id.season, id.episode) == 1
                                && !toVerify.contains(c)) {
                            toVerify.add(c);
                            hdEpReserved++;
                        }
                    }
                }
                for (RawStremioCandidate c : filtered) {
                    if (toVerify.size() >= MAX_VERIFY_CANDIDATES) break;
                    if (!toVerify.contains(c)) toVerify.add(c);
                }
                List<StreamSniffer.StreamInfo> verified = new ArrayList<>();
                List<StreamSniffer.SubtitleTrack> subs = new ArrayList<>();

                if (verifyPool != null && toVerify.size() > 1) {
                    ExecutorCompletionService<VerifiedCandidate> ecs = new ExecutorCompletionService<>(verifyPool);
                    List<Future<VerifiedCandidate>> futures = new ArrayList<>(toVerify.size());
                    // R2 throttles bursts. Give the UHD mirrors and one backup a head start
                    // before probing lower resolutions on the same storage service.
                    int initial = initialProbeCount(toVerify);
                    long started = System.currentTimeMillis();
                    // Return completed probes before the outer resolver expires, even
                    // when a slow listing consumed most of the search window.
                    long budget = Math.max(13000L, spec.listingTimeoutMs + 4000L);
                    long deadline = id.isSeries() ? started + 8000L : Math.min(started + 8000L, start + budget);
                    long earlyCutDeadline = 0L;
                    int done = 0;
                    try {
                        while (done < toVerify.size()) {
                            long now = System.currentTimeMillis();
                            if (now >= deadline || (earlyCutDeadline > 0 && now >= earlyCutDeadline)) break;
                            boolean staging = now < started + 1800L && done < initial;
                            int limit = staging ? initial : toVerify.size();
                            if (earlyCutDeadline > 0) limit = futures.size();
                            while (futures.size() < limit) {
                                RawStremioCandidate c = toVerify.get(futures.size());
                                futures.add(ecs.submit(() -> new VerifiedCandidate(verifyCandidate(c, id, spec, health), c.subtitles)));
                            }
                            if (done == futures.size()) break;
                            long target = earlyCutDeadline > 0 ? Math.min(deadline, earlyCutDeadline)
                                : staging && initial < toVerify.size() ? started + 1800L : deadline;
                            Future<VerifiedCandidate> f = ecs.poll(target - now, TimeUnit.MILLISECONDS);
                            if (f == null) continue;
                            done++;
                            try {
                                VerifiedCandidate vc = f.get();
                                if (vc != null && vc.info != null) {
                                    verified.add(vc.info);
                                    subs.addAll(vc.subtitles);
                                    if (vc.info.idealFor(id.requestedLanguage, id.originalLanguage)
                                            && earlyCutDeadline == 0L) {
                                        // Container-verified seekable 4K with confirmed audio arrived: brief 150ms sibling grace then return!
                                        earlyCutDeadline = System.currentTimeMillis() + 150L;
                                    }
                                }
                            } catch (Exception ignored) {}
                        }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    } finally {
                        for (Future<VerifiedCandidate> f : futures) {
                            if (!f.isDone()) f.cancel(true);
                        }
                    }
                } else {
                    for (RawStremioCandidate c : toVerify) {
                        if (Thread.currentThread().isInterrupted()) break;
                        StreamSniffer.StreamInfo info = verifyCandidate(c, id, spec, health);
                        if (info != null) {
                            verified.add(info);
                            subs.addAll(c.subtitles);
                        }
                    }
                }
                return new FetchResult(spec.id, spec.name, verified, subs,
                    verified.isEmpty() && !toVerify.isEmpty() ? FetchResult.Status.UNVERIFIED : FetchResult.Status.OK,
                    System.currentTimeMillis() - start);
            } catch (java.net.SocketTimeoutException ste) {
                // Slow per-title upstream miss should not trip global provider cooldown for healthy titles
                return new FetchResult(spec.id, spec.name, Collections.emptyList(), Collections.emptyList(),
                    FetchResult.Status.TIMEOUT, System.currentTimeMillis() - start);
            } catch (IOException e) {
                return new FetchResult(spec.id, spec.name, Collections.emptyList(), Collections.emptyList(),
                    true, System.currentTimeMillis() - start);
            }
        }

        private static final Pattern SIGNED_AT = Pattern.compile("[?&]X-Amz-Date=([0-9]{8}T[0-9]{6}Z)(?:&|$)");
        private static final Pattern SIGNED_TTL = Pattern.compile("[?&]X-Amz-Expires=([0-9]{1,7})(?:&|$)");
        private static final java.time.format.DateTimeFormatter SIGNED_TIME =
            java.time.format.DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmssX", Locale.ROOT);

        static long expirySeconds(String url) {
            Matcher date = SIGNED_AT.matcher(url);
            Matcher ttl = SIGNED_TTL.matcher(url);
            if (!date.find() || !ttl.find()) return Long.MAX_VALUE;
            try {
                return java.time.Instant.from(SIGNED_TIME.parse(date.group(1))).getEpochSecond()
                    + Long.parseLong(ttl.group(1));
            } catch (java.time.DateTimeException invalid) {
                return Long.MAX_VALUE;
            }
        }

        // A cached listing can contain expired links at any resolution. Ask once for
        // an updated listing, retaining the original mirrors if the refresh is incomplete.
        private void refreshStaleMirrors(String url, List<RawStremioCandidate> raw) {
            long now = System.currentTimeMillis() / 1000L;
            boolean stale = false;
            for (RawStremioCandidate c : raw) {
                if (expirySeconds(c.url) <= now) {
                    stale = true;
                    break;
                }
            }
            if (!stale || Thread.currentThread().isInterrupted()) return;
            try {
                String json = httpGet(url, Collections.singletonMap("Cache-Control", "no-cache"), 1500, 2000, 524288);
                Set<String> seen = new LinkedHashSet<>();
                for (RawStremioCandidate c : raw) seen.add(c.url);
                for (RawStremioCandidate c : parseStremioStreams(json, spec.name)) {
                    if (seen.add(c.url)) raw.add(c);
                }
            } catch (IOException ignored) {
                // Keep the first response.
            }
            raw.removeIf(c -> expirySeconds(c.url) <= now);
        }

        // Take one UHD candidate per host before spending the remaining slots on
        // alternate encodes. A single slow host must not crowd out other mirrors.
        static List<RawStremioCandidate> uhdMirrors(List<RawStremioCandidate> ranked, int limit) {
            Set<String> hosts = new LinkedHashSet<>();
            List<RawStremioCandidate> result = new ArrayList<>();
            for (RawStremioCandidate c : ranked) {
                if (result.size() >= limit) break;
                if (c.heightHint >= 2160 && probeTier(c) == 3 && hosts.add(safeHost(c.url).toLowerCase(Locale.ROOT))) result.add(c);
            }
            for (RawStremioCandidate c : ranked) {
                if (result.size() >= limit) break;
                if (c.heightHint >= 2160 && probeTier(c) == 3 && !result.contains(c)) result.add(c);
            }
            return result;
        }

        static int initialProbeCount(List<RawStremioCandidate> candidates) {
            int uhd = 0;
            boolean r2 = false;
            for (RawStremioCandidate c : candidates) {
                if (c.heightHint < 2160) break;
                uhd++;
                if (safeHost(c.url).toLowerCase(Locale.ROOT).endsWith(".r2.cloudflarestorage.com")) r2 = true;
            }
            return r2 ? Math.min(uhd + 1, candidates.size()) : candidates.size();
        }

        // Provider text is a hint. Reserve scarce probes for potentially usable files
        // even when a below-minimum release explicitly advertises the right audio.
        private static int probeTier(RawStremioCandidate candidate) {
            if (StreamSniffer.isKnownUnseekableUrl(candidate.url)) return 0;
            if (candidate.heightHint >= 1080) return 3;
            return candidate.heightHint <= 0 ? 2 : 1;
        }

        static java.util.Comparator<RawStremioCandidate> probeOrder(MediaIdentity id) {
            return java.util.Comparator.comparingInt(StremioProvider::probeTier)
                .thenComparingInt(c -> preScore(c, id)).reversed();
        }

        private static int preScore(RawStremioCandidate c, MediaIdentity id) {
            StreamSniffer.StreamInfo synthetic = new StreamSniffer.StreamInfo(
                c.url, c.headers, 0, c.heightHint, 0L, false, c.audioLanguages, Collections.emptyList(),
                c.displaySource, "", StreamSniffer.isHls(c.url), StreamSniffer.isDash(c.url),
                "", c.releaseLabel, c.fileSizeBytes);
            int s = synthetic.score(id.requestedLanguage, id.originalLanguage);
            String host = safeHost(c.url).toLowerCase(Locale.ROOT);
            if (host.contains("r2.cloudflarestorage.com")) s += 350;
            else if (host.equals("pixeldrain.com") || host.equals("pixeldrain.dev")) s += 260;
            else if (host.contains("workers.dev") || host.contains("archive.org") || host.contains("hubcdn")) s += 200;
            else if (host.contains("hubcloud.mov")) s -= 400;
            else if (host.contains("googleusercontent.com")) s -= 1500;
            return s;
        }

        private static final class VerifiedCandidate {
            final StreamSniffer.StreamInfo info;
            final List<StreamSniffer.SubtitleTrack> subtitles;

            VerifiedCandidate(StreamSniffer.StreamInfo info, List<StreamSniffer.SubtitleTrack> subtitles) {
                this.info = info;
                this.subtitles = subtitles;
            }
        }

        /** Merges probed container/manifest truth with Stremio text hints without ever letting untrusted labels override verified container tracks. */
        static StreamSniffer.StreamInfo mergeVerifiedWithHints(StreamSniffer.StreamInfo probed, RawStremioCandidate c, Spec spec) {
            if (probed == null) return null;
            StreamSniffer.StreamInfo merged = probed.withHints(String.join(" ", c.audioLanguages), c.heightHint);
            String label = probed.releaseLabel.isEmpty() ? c.releaseLabel : probed.releaseLabel;
            return merged.withProvider(spec.id, spec.name, label, Math.max(probed.fileSizeBytes, c.fileSizeBytes));
        }

        private static StreamSniffer.StreamInfo verifyCandidate(RawStremioCandidate c, Spec spec, ProviderHealth health) {
            return verifyCandidate(c, null, spec, health);
        }

        private static StreamSniffer.StreamInfo verifyCandidate(RawStremioCandidate c, MediaIdentity id, Spec spec, ProviderHealth health) {
            // Movies: also drop files whose embedded title/running time show a different film.
            MediaIdentity expect = id != null && !id.isSeries() ? id : null;
            StreamSniffer.StreamInfo probed = StreamSniffer.inspect(c.url, c.headers, StreamSniffer.isHls(c.url), 6500, expect);
            if (probed == null) {
                // A failed probe may just be a timeout. Only playback failures blacklist a URL.
                return null;
            }
            if (id != null && id.isSeries() && id.hasEpisode()
                    && episodeMatchStatus(probed.releaseLabel, id.season, id.episode) == -1) {
                return null;
            }
            return mergeVerifiedWithHints(probed, c, spec);
        }
    }

    /** Direct VegaPlay multi-audio HLS backend (exact IMDb match only — zero fuzzy wrong-title guesses). */
    static final class VegaPlayProvider implements Provider {
        private static final String DEFAULT_SEAL_KEY = "pa4u-stream-seal-v1";
        private static final Pattern SEAL_KEY_RE = Pattern.compile("window\\.__PA_SEAL_KEY__\\s*=\\s*[\"']([^\"']+)[\"']");
        private static final Pattern PLAY_JSON_RE = Pattern.compile("(?s)window\\.__PA_PLAY__\\s*=\\s*(\\{.*?\\});");
        private final Spec spec;

        VegaPlayProvider(Spec spec) {
            this.spec = spec;
        }

        @Override public Spec spec() { return spec; }

        @Override public FetchResult resolve(MediaIdentity id, ProviderHealth health, ExecutorService verifyPool) {
            long start = System.currentTimeMillis();
            if (!spec.supports(id) || id.imdbId.isEmpty()) {
                return new FetchResult(spec.id, spec.name, Collections.emptyList(), Collections.emptyList(), false, 0L);
            }
            String ref = spec.referer.isEmpty() ? (spec.baseUrl + "/") : spec.referer;
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("User-Agent", BROWSER_UA);
            headers.put("Referer", ref);
            headers.put("Origin", spec.baseUrl);

            String pageUrl = id.isSeries()
                ? String.format(Locale.ROOT, "%s/series/%s/s-%02d/ep-%02d", spec.baseUrl, id.imdbId, id.season, id.episode)
                : (spec.baseUrl + "/watch/" + id.imdbId);
            try {
                String html = httpGet(pageUrl, headers, 3000, 5000, 524288);
                if (html.isEmpty()) {
                    return new FetchResult(spec.id, spec.name, Collections.emptyList(), Collections.emptyList(),
                        false, System.currentTimeMillis() - start);
                }
                List<RawStremioCandidate> raw = parseVegaPlayHtml(html, spec.name, headers);
                List<StreamSniffer.StreamInfo> verified = new ArrayList<>();
                for (RawStremioCandidate c : raw) {
                    if (verified.size() >= 2) break;
                    if (health != null && (health.isUrlDead(c.url) || health.isMislabeledAudio(id.canonicalTitleId(), c.url))) {
                        continue;
                    }
                    StreamSniffer.StreamInfo probed = StreamSniffer.inspect(c.url, headers, true, 4000);
                    if (probed == null) {
                        // A failed probe may just be a timeout. Only playback failures blacklist a URL.
                        continue;
                    }
                    StreamSniffer.StreamInfo merged = probed.withHints(String.join(" ", c.audioLanguages), c.heightHint);
                    verified.add(merged.withProvider(spec.id, spec.name, c.releaseLabel, 0L));
                }
                return new FetchResult(spec.id, spec.name, verified, Collections.emptyList(),
                    false, System.currentTimeMillis() - start);
            } catch (IOException e) {
                return new FetchResult(spec.id, spec.name, Collections.emptyList(), Collections.emptyList(),
                    true, System.currentTimeMillis() - start);
            }
        }

        static String decodeSealedUrl(String rawUrl, String sealKey) {
            if (rawUrl == null || rawUrl.isEmpty()) return "";
            if (!rawUrl.startsWith("pa!~")) return rawUrl;
            try {
                String payload = rawUrl.substring(4);
                String key = (sealKey != null && !sealKey.isEmpty()) ? sealKey : DEFAULT_SEAL_KEY;
                byte[] bytes = Base64.getUrlDecoder().decode(payload);
                StringBuilder out = new StringBuilder(bytes.length);
                for (int i = 0; i < bytes.length; i++) {
                    out.append((char) ((bytes[i] & 0xFF) ^ key.charAt(i % key.length())));
                }
                return out.toString();
            } catch (IllegalArgumentException e) {
                return "";
            }
        }

        // Since December 2026 the page ships empty m3u8_url fields plus a "k" object.
        // The player finds n <= m where sha256(s + n) == c, derives
        // key = sha256(s + ":" + n + ":" + PATCH_SECRET), and XORs b with
        // sha256(key || uint32be(counter)) blocks. The plaintext is a JSON list of
        // [["p", field, ...], value] patches applied to window.__PA_PLAY__.
        static final String PATCH_SECRET = "f7329be5140bfa12d1865b74cb5b39a310bf83344e86a977dce89065d549f926";

        /** Decrypts the page's "k" payload into its patch list, or returns null when it cannot. */
        static List<Object> decryptPatches(Map<String, Object> k) {
            if (k == null || MiniJson.numInt(k, "v", 0) != 2) return null;
            String salt = MiniJson.str(k, "s");
            String challenge = MiniJson.str(k, "c").toLowerCase(Locale.ROOT);
            long max = Math.min(MiniJson.numLong(k, "m", 0L), 5_000_000L);
            String b64 = MiniJson.str(k, "b");
            if (salt.isEmpty() || challenge.length() != 64 || b64.isEmpty() || max <= 0L) return null;
            try {
                java.security.MessageDigest sha = java.security.MessageDigest.getInstance("SHA-256");
                byte[] target = new byte[32];
                for (int i = 0; i < 32; i++) {
                    target[i] = (byte) Integer.parseInt(challenge.substring(i * 2, i * 2 + 2), 16);
                }
                byte[] saltBytes = salt.getBytes(StandardCharsets.UTF_8);
                long nonce = -1L;
                for (long n = 0; n <= max; n++) {
                    sha.update(saltBytes);
                    sha.update(Long.toString(n).getBytes(StandardCharsets.US_ASCII));
                    if (java.security.MessageDigest.isEqual(sha.digest(), target)) { nonce = n; break; }
                }
                if (nonce < 0L) return null;
                byte[] key = sha.digest((salt + ":" + nonce + ":" + PATCH_SECRET).getBytes(StandardCharsets.UTF_8));
                byte[] data = Base64.getDecoder().decode(b64);
                byte[] block = new byte[36];
                System.arraycopy(key, 0, block, 0, 32);
                for (int off = 0, counter = 0; off < data.length; off += 32, counter++) {
                    block[32] = (byte) (counter >>> 24);
                    block[33] = (byte) (counter >>> 16);
                    block[34] = (byte) (counter >>> 8);
                    block[35] = (byte) counter;
                    byte[] ks = sha.digest(block);
                    for (int i = 0; i < 32 && off + i < data.length; i++) data[off + i] ^= ks[i];
                }
                return MiniJson.asArray(MiniJson.parse(new String(data, StandardCharsets.UTF_8)));
            } catch (Exception e) {
                return null;
            }
        }

        /** Applies decrypted [["p", key, index...], value] patches to the page's play object. */
        static void applySealedPatches(Map<String, Object> root) {
            List<Object> patches = decryptPatches(MiniJson.asObject(root.get("k")));
            if (patches == null) return;
            for (Object item : patches) {
                List<Object> patch = MiniJson.asArray(item);
                List<Object> path = patch != null && patch.size() == 2 ? MiniJson.asArray(patch.get(0)) : null;
                if (path == null || path.size() < 2 || !"p".equals(path.get(0))) continue;
                Object node = root;
                for (int i = 1; i < path.size() - 1 && node != null; i++) {
                    Object step = path.get(i);
                    if (step instanceof String && node instanceof Map) {
                        node = ((Map<?, ?>) node).get(step);
                    } else if (step instanceof Number && node instanceof List) {
                        int idx = ((Number) step).intValue();
                        List<?> list = (List<?>) node;
                        node = idx >= 0 && idx < list.size() ? list.get(idx) : null;
                    } else {
                        node = null;
                    }
                }
                Object last = path.get(path.size() - 1);
                Map<String, Object> target = MiniJson.asObject(node);
                if (target != null && last instanceof String) target.put((String) last, patch.get(1));
            }
        }

        static List<RawStremioCandidate> parseVegaPlayHtml(String html, String providerName, Map<String, String> headers) {
            List<RawStremioCandidate> out = new ArrayList<>();
            if (html == null || html.isEmpty()) return out;
            Matcher km = SEAL_KEY_RE.matcher(html);
            String sealKey = km.find() ? km.group(1) : DEFAULT_SEAL_KEY;
            Matcher pm = PLAY_JSON_RE.matcher(html);
            if (!pm.find()) return out;
            Map<String, Object> root = MiniJson.asObject(MiniJson.parse(pm.group(1)));
            if (root != null) applySealedPatches(root);
            List<Object> streams = root != null ? MiniJson.asArray(root.get("streams")) : null;
            if (streams == null) return out;
            for (Object item : streams) {
                Map<String, Object> s = MiniJson.asObject(item);
                if (s == null) continue;
                String raw = MiniJson.str(s, "m3u8_url");
                if (raw.isEmpty()) raw = MiniJson.str(s, "m3u8_path");
                String decoded = decodeSealedUrl(raw, sealKey);
                if (!decoded.startsWith("https://")) continue;
                int maxH = 0;
                List<Object> quals = MiniJson.asArray(s.get("qualities"));
                if (quals != null) {
                    for (Object q : quals) {
                        Map<String, Object> qm = MiniJson.asObject(q);
                        if (qm == null) continue;
                        int h = StreamSniffer.inferHeightFromText(MiniJson.str(qm, "label") + " " + MiniJson.str(qm, "slug"));
                        if (h > maxH) maxH = h;
                    }
                }
                List<String> langs = new ArrayList<>();
                List<Object> rawLangs = MiniJson.asArray(s.get("languages"));
                if (rawLangs != null) {
                    for (Object l : rawLangs) {
                        Map<String, Object> lm = MiniJson.asObject(l);
                        if (lm == null) continue;
                        String canon = StreamSniffer.canonicalLanguage(MiniJson.str(lm, "name"));
                        if (canon == null) canon = StreamSniffer.canonicalLanguage(MiniJson.str(lm, "code"));
                        if (canon != null && !langs.contains(canon)) langs.add(canon);
                    }
                }
                String label = MiniJson.str(s, "label");
                out.add(new RawStremioCandidate(decoded, headers, providerName, label, maxH, langs, 0L, Collections.emptyList()));
            }
            return out;
        }
    }

    /** Direct Internet Archive API backend (zero proxy cold-start; rescues classic & regional Indian cinema). */
    static final class ArchiveDirectProvider implements Provider {
        private static final Pattern JUNK_RE = Pattern.compile(
            "(?i)(?:^twitch-|^twitter-|^btvnj-|^youtube-|\\bsong\\b|\\bsongs\\b|\\bvideo song\\b|\\btrailer\\b|\\bteaser\\b|\\bspoof\\b|\\bpromo\\b|\\binterview\\b|\\breview\\b|\\bmaking\\b|\\bjukebox\\b|\\bshorts\\b|\\bstatus\\b|\\bpodcast\\b)");
        private final Spec spec;

        ArchiveDirectProvider(Spec spec) {
            this.spec = spec;
        }

        @Override public Spec spec() { return spec; }

        @Override public FetchResult resolve(MediaIdentity id, ProviderHealth health, ExecutorService verifyPool) {
            long start = System.currentTimeMillis();
            if (!spec.supports(id) || id.isSeries()) {
                return new FetchResult(spec.id, spec.name, Collections.emptyList(), Collections.emptyList(), false, 0L);
            }
            String cleanTitle = id.title.replace("\"", "").trim();
            if (cleanTitle.isEmpty() && id.imdbId.isEmpty()) {
                return new FetchResult(spec.id, spec.name, Collections.emptyList(), Collections.emptyList(), false, 0L);
            }
            try {
                StringBuilder q = new StringBuilder();
                if (!id.imdbId.isEmpty() && !cleanTitle.isEmpty()) {
                    q.append("(identifier:\"").append(id.imdbId).append("\" OR title:\"").append(cleanTitle).append("\")");
                } else if (!id.imdbId.isEmpty()) {
                    q.append("identifier:\"").append(id.imdbId).append("\"");
                } else {
                    q.append("title:\"").append(cleanTitle).append("\"");
                }
                q.append(" AND mediatype:movies");
                String searchUrl = spec.baseUrl + "/advancedsearch.php?q="
                    + URLEncoder.encode(q.toString(), StandardCharsets.UTF_8.name())
                    + "&fl[]=identifier,title,year,language&rows=12&output=json";
                String json = httpGet(searchUrl, null, 3000, 4500, 131072);
                List<ArchiveDoc> matched = selectArchiveDocs(json, id);
                if (matched.isEmpty() && !cleanTitle.isEmpty()) {
                    String relaxed = relaxedTranslitQuery(cleanTitle);
                    if (!relaxed.isEmpty() && !relaxed.equalsIgnoreCase(cleanTitle)) {
                        String q2 = "title:\"" + relaxed + "\" AND mediatype:movies";
                        String url2 = spec.baseUrl + "/advancedsearch.php?q="
                            + URLEncoder.encode(q2, StandardCharsets.UTF_8.name())
                            + "&fl[]=identifier,title,year,language&rows=12&output=json";
                        matched = selectArchiveDocs(httpGet(url2, null, 2500, 3500, 131072), id);
                    }
                }
                if (matched.isEmpty()) {
                    return new FetchResult(spec.id, spec.name, Collections.emptyList(), Collections.emptyList(),
                        false, System.currentTimeMillis() - start);
                }

                List<RawStremioCandidate> fileCandidates = new ArrayList<>();
                int maxDocs = Math.min(matched.size(), 3);
                if (verifyPool != null && maxDocs > 1) {
                    List<Callable<List<RawStremioCandidate>>> metaTasks = new ArrayList<>();
                    for (int i = 0; i < maxDocs; i++) {
                        final ArchiveDoc doc = matched.get(i);
                        metaTasks.add(() -> {
                            try {
                                String metaJson = httpGet(spec.baseUrl + "/metadata/" + doc.identifier, null, 2500, 3500, 262144);
                                return extractArchiveFiles(spec.baseUrl, doc.identifier, metaJson, doc.title, spec.name, id.title);
                            } catch (IOException ignored) {
                                return Collections.emptyList();
                            }
                        });
                    }
                    try {
                        for (Future<List<RawStremioCandidate>> f : verifyPool.invokeAll(metaTasks, 3800L, TimeUnit.MILLISECONDS)) {
                            if (f.isDone() && !f.isCancelled()) {
                                try { fileCandidates.addAll(f.get()); } catch (Exception ignored) {}
                            }
                        }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                } else {
                    for (int i = 0; i < maxDocs; i++) {
                        ArchiveDoc doc = matched.get(i);
                        try {
                            String metaJson = httpGet(spec.baseUrl + "/metadata/" + doc.identifier, null, 2500, 3500, 262144);
                            fileCandidates.addAll(extractArchiveFiles(spec.baseUrl, doc.identifier, metaJson, doc.title, spec.name, id.title));
                        } catch (IOException ignored) {}
                    }
                }
                if (fileCandidates.isEmpty()) {
                    return new FetchResult(spec.id, spec.name, Collections.emptyList(), Collections.emptyList(),
                        false, System.currentTimeMillis() - start);
                }
                List<RawStremioCandidate> eligible = new ArrayList<>();
                for (RawStremioCandidate c : fileCandidates) {
                    if (health != null && (health.isUrlDead(c.url) || health.isMislabeledAudio(id.canonicalTitleId(), c.url))) {
                        continue;
                    }
                    eligible.add(c);
                }
                eligible.sort(StremioProvider.probeOrder(id));
                List<RawStremioCandidate> toVerify = eligible.subList(0, Math.min(eligible.size(), 3));
                List<StreamSniffer.StreamInfo> verified = new ArrayList<>();
                if (verifyPool != null && toVerify.size() > 1) {
                    List<Callable<StreamSniffer.StreamInfo>> verifyTasks = new ArrayList<>();
                    for (RawStremioCandidate c : toVerify) {
                        verifyTasks.add(() -> StremioProvider.verifyCandidate(c, id, spec, health));
                    }
                    try {
                        for (Future<StreamSniffer.StreamInfo> f : verifyPool.invokeAll(verifyTasks, 7000L, TimeUnit.MILLISECONDS)) {
                            if (f.isDone() && !f.isCancelled()) {
                                try {
                                    StreamSniffer.StreamInfo info = f.get();
                                    if (info != null) verified.add(info);
                                } catch (Exception ignored) {}
                            }
                        }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                } else {
                    for (RawStremioCandidate c : toVerify) {
                        StreamSniffer.StreamInfo info = StremioProvider.verifyCandidate(c, id, spec, health);
                        if (info != null) verified.add(info);
                    }
                }
                return new FetchResult(spec.id, spec.name, verified, Collections.emptyList(),
                    false, System.currentTimeMillis() - start);
            } catch (IOException e) {
                return new FetchResult(spec.id, spec.name, Collections.emptyList(), Collections.emptyList(),
                    true, System.currentTimeMillis() - start);
            }
        }

        static final class ArchiveDoc {
            final String identifier;
            final String title;
            final int matchScore;

            ArchiveDoc(String identifier, String title, int matchScore) {
                this.identifier = identifier;
                this.title = title;
                this.matchScore = matchScore;
            }
        }

        static List<ArchiveDoc> selectArchiveDocs(String searchJson, MediaIdentity id) {
            List<ArchiveDoc> out = new ArrayList<>();
            Map<String, Object> root = MiniJson.asObject(MiniJson.parse(searchJson));
            Map<String, Object> resp = root != null ? MiniJson.asObject(root.get("response")) : null;
            List<Object> docs = resp != null ? MiniJson.asArray(resp.get("docs")) : null;
            if (docs == null) return out;
            String normTarget = normalizeTitle(id.title);
            boolean singleWord = !normTarget.contains(" ");
            String wantedLang = id.wantsSpecificLanguage()
                ? StreamSniffer.canonicalLanguage(id.requestedLanguage)
                : StreamSniffer.canonicalLanguage(id.originalLanguage);

            for (Object item : docs) {
                Map<String, Object> d = MiniJson.asObject(item);
                if (d == null) continue;
                String ident = MiniJson.str(d, "identifier").trim();
                String title = MiniJson.str(d, "title").trim();
                String year = MiniJson.str(d, "year").trim();
                if (ident.isEmpty()) continue;
                if (JUNK_RE.matcher(ident).find() || JUNK_RE.matcher(title).find()) continue;

                boolean imdbHit = !id.imdbId.isEmpty() && ident.toLowerCase(Locale.ROOT).contains(id.imdbId.toLowerCase(Locale.ROOT));
                String normDoc = normalizeTitle(title);
                String fuzzyTarget = normalizeFuzzyTitle(id.title);
                String fuzzyDoc = normalizeFuzzyTitle(title);
                boolean titleHit = !normTarget.isEmpty() && (
                    (" " + normDoc + " ").contains(" " + normTarget + " ")
                    || (!fuzzyTarget.isEmpty() && (" " + fuzzyDoc + " ").contains(" " + fuzzyTarget + " "))
                );
                if (!imdbHit && !titleHit) continue;

                boolean yearHit = !id.year.isEmpty()
                    && (title.contains(id.year) || ident.contains(id.year) || year.startsWith(id.year));
                // Single-word titles like "Jersey" or "Vikram" require IMDb or year match to prevent false positives
                if (singleWord && !imdbHit && !yearHit) continue;

                int score = (imdbHit ? 500 : 0) + (yearHit ? 200 : 0);
                List<String> langs = StreamSniffer.extractLanguagesFromText(title + " " + ident.replace('-', ' ').replace('_', ' '));
                if (wantedLang != null) {
                    if (langs.contains(wantedLang)) score += 300;
                    else if (!langs.isEmpty()) score -= 250; // deprioritize confirmed wrong-language dubs
                }
                if (normDoc.equals(normTarget) || normDoc.equals(normTarget + " " + id.year)) score += 100;
                out.add(new ArchiveDoc(ident, title, score));
            }
            out.sort((a, b) -> Integer.compare(b.matchScore, a.matchScore));
            return out;
        }

        static List<RawStremioCandidate> extractArchiveFiles(String baseUrl, String ident, String metadataJson,
                                                             String docTitle, String providerName) {
            return extractArchiveFiles(baseUrl, ident, metadataJson, docTitle, providerName, "");
        }

        static List<RawStremioCandidate> extractArchiveFiles(String baseUrl, String ident, String metadataJson,
                                                             String docTitle, String providerName, String targetTitle) {
            List<RawStremioCandidate> out = new ArrayList<>();
            Map<String, Object> root = MiniJson.asObject(MiniJson.parse(metadataJson));
            List<Object> files = root != null ? MiniJson.asArray(root.get("files")) : null;
            if (files == null) return out;
            Map<String, Object> meta = MiniJson.asObject(root.get("metadata"));
            String metaLang = meta != null ? MiniJson.str(meta, "language") : "";

            for (Object item : files) {
                Map<String, Object> f = MiniJson.asObject(item);
                if (f == null) continue;
                String name = MiniJson.str(f, "name").trim();
                String low = name.toLowerCase(Locale.ROOT);
                if (!(low.endsWith(".mp4") || low.endsWith(".mkv") || low.endsWith(".m4v")) || low.endsWith(".ia.mp4")) {
                    continue;
                }
                if (targetTitle != null && !targetTitle.isEmpty() && isWrongMovieFilename(name, targetTitle)) {
                    continue;
                }
                double lengthSec = parseDoubleSafe(f.get("length"));
                long sizeBytes = parseLongSafe(f.get("size"));
                // Full-length movie guard: 50 min .. 250 min (rejects clips & 8-hour Twitch VODs)
                if (lengthSec > 0 && (lengthSec < 3000.0 || lengthSec > 15000.0)) continue;
                if (lengthSec <= 0 && sizeBytes < 250_000_000L) continue;

                int height = (int) parseLongSafe(f.get("height"));
                int width = (int) parseLongSafe(f.get("width"));
                int effH = StreamSniffer.effectiveHeight(width, height);
                int textH = StreamSniffer.inferHeightFromText(name + " " + docTitle);
                if (effH == 0 || (width == 0 && textH > effH)) effH = textH;
                List<String> langs = StreamSniffer.extractLanguagesFromText(
                    name + " " + docTitle + " " + ident.replace('-', ' ').replace('_', ' ') + " " + metaLang);

                String url = baseUrl + "/download/" + encodePathSegment(ident) + "/" + encodePathSegments(name);
                out.add(new RawStremioCandidate(url, Collections.emptyMap(), providerName, name, effH, langs, sizeBytes,
                    Collections.emptyList()));
            }
            return out;
        }

        /** Rejects files inside mislabeled/multi-movie Archive bundles whose filename clearly names a different movie (e.g. Mirai inside Little Hearts). */
        static boolean isWrongMovieFilename(String fileName, String targetTitle) {
            if (fileName == null || targetTitle == null || targetTitle.trim().isEmpty()) return false;
            String base = fileName.contains("/") ? fileName.substring(fileName.lastIndexOf('/') + 1) : fileName;
            int dot = base.lastIndexOf('.');
            if (dot > 0) base = base.substring(0, dot);
            String normFile = normalizeFuzzyTitle(base);
            String normTarget = normalizeFuzzyTitle(targetTitle);
            if (normFile.isEmpty() || normTarget.isEmpty()) return false;
            // Collect significant tokens (>= 3 alpha chars) from target title
            List<String> targetWords = new ArrayList<>();
            for (String w : normTarget.split(" ")) {
                if (w.length() >= 3 && !w.equals("the") && !w.equals("and") && !w.equals("part")) targetWords.add(w);
            }
            if (targetWords.isEmpty()) return false;
            String joinedTarget = normTarget.replace(" ", "");
            String joinedFile = normFile.replace(" ", "");
            if (joinedTarget.length() >= 6 && joinedFile.contains(joinedTarget)) return false;
            for (String tw : targetWords) {
                if ((" " + normFile + " ").contains(" " + tw + " ")) return false;
            }
            // No target word matched: only reject if filename looks like a real titled movie (has a >= 4-letter non-tech word)
            for (String w : normFile.split(" ")) {
                if (w.length() >= 4 && w.matches("[a-z]+")
                        && !w.equals("video") && !w.equals("movie") && !w.equals("full") && !w.equals("part")
                        && !w.equals("hdrip") && !w.equals("webdl") && !w.equals("bluray") && !w.equals("x264") && !w.equals("x265")
                        && !w.equals("hindi") && !w.equals("telugu") && !w.equals("tamil") && !w.equals("malayalam") && !w.equals("english")) {
                    return true;
                }
            }
            return false;
        }

        private static String normalizeTitle(String s) {
            if (s == null) return "";
            return s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
        }

        static String normalizeFuzzyTitle(String s) {
            String n = normalizeTitle(s);
            if (n.isEmpty()) return "";
            n = n.replace("chch", "ch").replaceAll("([a-z])\\1+", "$1");
            return n;
        }

        static String relaxedTranslitQuery(String title) {
            if (title == null) return "";
            String digraphs = title.replaceAll("(?i)(ch|sh|th|kh|gh|bh|dh|ph)\\1", "$1");
            if (!digraphs.equalsIgnoreCase(title)) return digraphs;
            String collapsed = title.replaceAll("(?i)([bcdfghjklmnpqrstvwxyz])\\1", "$1");
            if (!collapsed.equalsIgnoreCase(title)) return collapsed;
            return "";
        }

        private static String encodePathSegment(String seg) {
            try {
                return URLEncoder.encode(seg, StandardCharsets.UTF_8.name()).replace("+", "%20");
            } catch (Exception e) {
                return seg;
            }
        }

        private static String encodePathSegments(String path) {
            String[] parts = path.split("/");
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < parts.length; i++) {
                if (i > 0) sb.append('/');
                sb.append(encodePathSegment(parts[i]));
            }
            return sb.toString();
        }

        private static double parseDoubleSafe(Object o) {
            if (o instanceof Number) return ((Number) o).doubleValue();
            if (o instanceof String) {
                try { return Double.parseDouble(((String) o).trim()); } catch (NumberFormatException ignored) {}
            }
            return 0.0;
        }

        private static long parseLongSafe(Object o) {
            if (o instanceof Number) return ((Number) o).longValue();
            if (o instanceof String) {
                try { return Long.parseLong(((String) o).trim()); } catch (NumberFormatException ignored) {}
            }
            return 0L;
        }
    }

    /** Free OpenSubtitles v3 Stremio subtitle client (UTF-8 SRT tracks in English + preferred/original language). */
    static List<StreamSniffer.SubtitleTrack> fetchOpenSubtitles(MediaIdentity id) {
        String stremioId = id != null ? id.stremioId() : "";
        if (stremioId.isEmpty()) return Collections.emptyList();
        try {
            String url = OPEN_SUBTITLES_BASE + "/subtitles/" + id.mediaType + "/" + stremioId + ".json";
            String json = httpGet(url, null, 2500, 3500, 262144);
            return parseOpenSubtitles(json, id.requestedLanguage, id.originalLanguage);
        } catch (IOException ignored) {
            return Collections.emptyList();
        }
    }

    static List<StreamSniffer.SubtitleTrack> parseOpenSubtitles(String jsonText, String preferredLang, String originalLang) {
        List<StreamSniffer.SubtitleTrack> out = new ArrayList<>();
        Map<String, Object> root = MiniJson.asObject(MiniJson.parse(jsonText));
        if (root == null) return out;
        List<Object> list = MiniJson.asArray(root.get("subtitles"));
        if (list == null) return out;
        Map<String, Integer> perLangCount = new LinkedHashMap<>();
        Set<String> seenUrls = new LinkedHashSet<>();
        for (Object item : list) {
            Map<String, Object> s = MiniJson.asObject(item);
            if (s == null) continue;
            String url = MiniJson.str(s, "url").trim();
            if (!url.startsWith("https://") || !seenUrls.add(url)) continue;
            String rawLang = MiniJson.str(s, "lang").trim();
            String canon = StreamSniffer.canonicalLanguage(rawLang);
            boolean relevant = "English".equals(canon)
                || (canon != null && (canon.equals(StreamSniffer.canonicalLanguage(preferredLang))
                    || canon.equals(StreamSniffer.canonicalLanguage(originalLang))));
            if (!relevant && out.size() >= 6) continue;
            String key = canon != null ? canon : rawLang;
            int count = perLangCount.getOrDefault(key, 0);
            if (count >= 2) continue;
            perLangCount.put(key, count + 1);
            String code = canon != null ? StreamSniffer.isoCode(canon) : (rawLang.isEmpty() ? "und" : rawLang);
            String label = canon != null ? canon : (rawLang.isEmpty() ? "Subtitles" : rawLang);
            if (count > 0) label = label + " #" + (count + 1);
            String mime = url.toLowerCase(Locale.ROOT).contains(".vtt") ? "text/vtt" : "application/x-subrip";
            out.add(new StreamSniffer.SubtitleTrack(url, code, label, mime));
            if (out.size() >= 10) break;
        }
        return out;
    }
}
