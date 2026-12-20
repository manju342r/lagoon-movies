package com.freedooom.tv;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Live multi-source candidate aggregator + persistent cache for RecommendationEngine.
 * Zero Android dependencies so it runs cleanly in both Android TV and plain JDK unit tests.
 */
final class CatalogRecommender {
    private static final String CINE = "https://v3-cinemeta.strem.io/";
    private static final String CINE_CAT = "https://cinemeta-catalogs.strem.io/";
    private static final String STREAMING_CAT = "https://7a82163c306e-stremio-netflix-catalog-addon.baby-beamup.club/";
    private static final Set<String> CINEMETA_GENRES = new HashSet<>(Arrays.asList(
        "Action", "Adventure", "Animation", "Biography", "Comedy", "Crime", "Documentary",
        "Drama", "Family", "Fantasy", "History", "Horror", "Mystery", "Romance",
        "Sci-Fi", "Sport", "Thriller", "War", "Western"
    ));
    private static final List<String> EXPLORE_GENRE_ROTATION = Arrays.asList(
        "Thriller", "Sci-Fi", "Mystery", "Crime", "Drama", "Horror", "Comedy", "Romance", "Adventure", "Biography"
    );
    static String streamingCatalog(String source) throws IOException {
        String url;
        switch (source) {
            case "nfxprm": case "hstzee":
                url = "https://indiastreams.rdata.in/catalog/movie/" + source + ".json";
                break;
            case "jhs": case "nfx": case "amp":
                url = STREAMING_CAT + source + "/catalog/movie/" + source + ".json";
                break;
            default: throw new IOException("Unknown catalog");
        }
        return StreamBackend.httpGet(url, null, 2000, 4000, 1500000);
    }

    private static final long LIVE_CACHE_TTL_MS = 6L * 3600L * 1000L; // 6 hours
    private static final long META_CACHE_TTL_MS = 7L * 24L * 3600L * 1000L; // 7 days

    static final List<String> ALL_LANGUAGES = Collections.unmodifiableList(Arrays.asList(
        "Telugu", "Hindi", "Tamil", "Malayalam", "Kannada", "English",
        "Marathi", "Bengali", "Punjabi", "Korean", "Japanese", "Spanish", "French"
    ));

    private static final Map<String, String> WIKIDATA_LANG_QID = new LinkedHashMap<>();
    static {
        WIKIDATA_LANG_QID.put("Telugu", "Q8097");
        WIKIDATA_LANG_QID.put("Hindi", "Q1568");
        WIKIDATA_LANG_QID.put("Tamil", "Q5885");
        WIKIDATA_LANG_QID.put("Malayalam", "Q36236");
        WIKIDATA_LANG_QID.put("Kannada", "Q33673");
        WIKIDATA_LANG_QID.put("Marathi", "Q1571");
        WIKIDATA_LANG_QID.put("Bengali", "Q9610");
        WIKIDATA_LANG_QID.put("Punjabi", "Q58635");
        WIKIDATA_LANG_QID.put("Korean", "Q9176");
        WIKIDATA_LANG_QID.put("Japanese", "Q5287");
        WIKIDATA_LANG_QID.put("Spanish", "Q1321");
        WIKIDATA_LANG_QID.put("French", "Q150");
    }

    private static final ExecutorService FETCH_POOL = Executors.newFixedThreadPool(8, r -> {
        Thread t = new Thread(r, "Freedooom-RecFetch");
        t.setDaemon(true);
        return t;
    });

    private final File cacheDir;
    private final List<RecommendationEngine.MediaItem> localCatalog;
    private final Map<String, RecommendationEngine.MediaItem> enrichedMetaCache = new ConcurrentHashMap<>();
    private final Map<String, Long> missedMetaCache = new ConcurrentHashMap<>();
    private static final long MISSED_META_TTL_MS = 10L * 60L * 1000L;
    private static final long DISCOVERY_URL_TTL_MS = 30L * 60L * 1000L;
    private static final long IMPRESSION_DECAY_MS = 2L * 3600L * 1000L;
    private static final int MAX_DISCOVERY_POOL = 1400;
    private final Map<String, RecommendationEngine.MediaItem> discoveryPool = new ConcurrentHashMap<>();
    private final Map<String, Long> discoveryUrlFetchedAt = new ConcurrentHashMap<>();
    private volatile int discoveryPoolVersion;
    private static final class Impression {
        int count;
        long lastShownMs;
        Impression(int count, long lastShownMs) { this.count = count; this.lastShownMs = lastShownMs; }
    }
    private final Map<String, Impression> recentSimilarImpressions = Collections.synchronizedMap(
        new LinkedHashMap<String, Impression>(320, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<String, Impression> eldest) {
                return size() > 300;
            }
        });
    private final Map<String, Integer> seedVisitCounts = new ConcurrentHashMap<>();
    private final Object poolLock = new Object();
    private volatile List<RecommendationEngine.MediaItem> livePool = Collections.emptyList();
    private volatile long livePoolFetchedAtMs;
    private volatile int livePoolVersion;
    private volatile String livePoolLangKey = "";
    private volatile RecommendationEngine.HomeFeed lastFeed;
    private volatile String cachedFeedKey = "";
    private volatile RecommendationEngine.HomeFeed cachedFeed;
    private volatile String cachedFeedJson = "";
    private volatile String cachedLiveFeedKey = "";
    private volatile RecommendationEngine.PoolIndex cachedPoolIndex;
    private volatile String cachedPoolIndexKey = "";
    private final Map<String, List<Map<String, Object>>> similarCache = Collections.synchronizedMap(
        new LinkedHashMap<String, List<Map<String, Object>>>(64, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<String, List<Map<String, Object>>> eldest) {
                return size() > 64;
            }
        });
    private final Future<?> diskLoadFuture;

    CatalogRecommender(File cacheDir, String catalogJson, List<RecommendationEngine.MediaItem> extraStarters) {
        this.cacheDir = cacheDir;
        List<RecommendationEngine.MediaItem> base = new ArrayList<>();
        List<Object> arr = MiniJson.asArray(MiniJson.parse(catalogJson));
        if (arr != null) {
            for (Object o : arr) {
                RecommendationEngine.MediaItem m = RecommendationEngine.fromMap(
                    MiniJson.asObject(o), "movie", "local");
                if (m != null) base.add(m);
            }
        }
        if (extraStarters != null) {
            for (RecommendationEngine.MediaItem s : extraStarters) {
                if (s != null) {
                    s.curated = true;
                    if (s.sourceTag.isEmpty()) s.sourceTag = "local";
                    base.add(s);
                }
            }
        }
        this.localCatalog = Collections.unmodifiableList(base);
        // Load disk cache asynchronously so Activity.onCreate() never blocks on JSON file parsing
        this.diskLoadFuture = cacheDir != null ? FETCH_POOL.submit(this::loadDiskCache) : null;
    }

    private void awaitDiskCache() {
        Future<?> f = this.diskLoadFuture;
        if (f != null && !f.isDone()) {
            try { f.get(800, TimeUnit.MILLISECONDS); } catch (Exception ignored) {}
        }
    }

    static List<RecommendationEngine.MediaItem> defaultStarterSeriesAndAnime() {
        List<RecommendationEngine.MediaItem> out = new ArrayList<>();
        out.add(starter("tt0903747", "1396", "series", "Breaking Bad", "2008", "English", 9.5,
            Arrays.asList("Crime", "Drama", "Thriller"), Arrays.asList("Vince Gilligan"),
            Arrays.asList("Bryan Cranston", "Aaron Paul", "Anna Gunn"),
            "A chemistry teacher diagnosed with inoperable lung cancer turns to manufacturing and selling methamphetamine."));
        out.add(starter("tt12004706", "101352", "series", "Panchayat", "2020", "Hindi", 9.0,
            Arrays.asList("Comedy", "Drama"), Arrays.asList("Deepak Kumar Mishra"),
            Arrays.asList("Jitendra Kumar", "Raghubir Yadav", "Neena Gupta"),
            "An engineering graduate takes up a job as secretary of a panchayat office in a remote Indian village."));
        out.add(starter("tt7366338", "87108", "series", "Chernobyl", "2019", "English", 9.3,
            Arrays.asList("Drama", "History", "Thriller"), Arrays.asList("Johan Renck"),
            Arrays.asList("Jared Harris", "Stellan Skarsgard", "Emily Watson"),
            "In April 1986, an explosion at the Chernobyl nuclear power plant becomes one of the worst disasters in history."));
        out.add(starter("tt5753856", "70523", "series", "Dark", "2017", "German", 8.7,
            Arrays.asList("Mystery", "Sci-Fi", "Thriller"), Arrays.asList("Baran bo Odar"),
            Arrays.asList("Louis Hofmann", "Lisa Vicari", "Andreas Pietschmann"),
            "A family saga with a supernatural twist set in a German town where the disappearance of two young children exposes dark secrets."));
        out.add(starter("tt4574334", "66732", "series", "Stranger Things", "2016", "English", 8.7,
            Arrays.asList("Sci-Fi", "Horror", "Drama"), Arrays.asList("Matt Duffer", "Ross Duffer"),
            Arrays.asList("Millie Bobby Brown", "Finn Wolfhard", "Winona Ryder"),
            "When a young boy vanishes, a small town uncovers a mystery involving secret experiments and supernatural forces."));
        out.add(starter("tt11737520", "111110", "series", "One Piece (Live Action)", "2023", "English", 8.3,
            Arrays.asList("Action", "Adventure", "Fantasy"), Arrays.asList("Marc Jobst"),
            Arrays.asList("Inaki Godoy", "Emily Rudd", "Mackenyu"),
            "With his straw hat and ragtag crew, young pirate Monkey D. Luffy goes on an epic voyage for treasure."));
        out.add(starter("tt9544034", "93352", "series", "The Family Man", "2019", "Hindi", 8.7,
            Arrays.asList("Action", "Thriller", "Drama"), Arrays.asList("Raj Nidimoru", "Krishna D.K."),
            Arrays.asList("Manoj Bajpayee", "Priyamani", "Samantha Ruth Prabhu"),
            "A middle-class man secretly works as an intelligence officer for the Threat Analysis and Surveillance Cell."));
        out.add(starter("tt0944947", "1399", "series", "Game of Thrones", "2011", "English", 9.2,
            Arrays.asList("Action", "Adventure", "Fantasy"), Arrays.asList("David Benioff"),
            Arrays.asList("Emilia Clarke", "Peter Dinklage", "Kit Harington"),
            "Nine noble families fight for control over the lands of Westeros while an ancient enemy returns."));
        out.add(starter("tt0388629", "37854", "series", "One Piece", "1999", "Japanese", 9.0,
            Arrays.asList("Animation", "Action", "Adventure"), Arrays.asList("Konosuke Uda"),
            Arrays.asList("Mayumi Tanaka", "Kazuya Nakai", "Akemi Okamura"),
            "Monkey D. Luffy sets off on an adventure with his pirate crew in hopes of finding the greatest treasure ever, the One Piece."));
        out.add(starter("tt9335498", "85937", "series", "Demon Slayer: Kimetsu no Yaiba", "2019", "Japanese", 8.6,
            Arrays.asList("Animation", "Action", "Fantasy"), Arrays.asList("Haruo Sotozaki"),
            Arrays.asList("Natsuki Hanae", "Akari Kito", "Hiro Shimono"),
            "A boy joins the Demon Slayer Corps after his family is slaughtered and his younger sister is turned into a demon."));
        out.add(starter("tt2560140", "1429", "series", "Attack on Titan", "2013", "Japanese", 9.1,
            Arrays.asList("Animation", "Action", "Drama"), Arrays.asList("Tetsuro Araki"),
            Arrays.asList("Yuki Kaji", "Yui Ishikawa", "Marina Inoue"),
            "After his hometown is destroyed, young Eren Jaeger vows to cleanse the earth of the giant humanoid Titans."));
        out.add(starter("tt0877057", "13916", "series", "Death Note", "2006", "Japanese", 8.9,
            Arrays.asList("Animation", "Crime", "Mystery"), Arrays.asList("Tetsuro Araki"),
            Arrays.asList("Mamoru Miyano", "Kappei Yamaguchi"),
            "An intelligent high school student goes on a secret crusade to eliminate criminals using a supernatural notebook."));
        out.add(starter("tt1355642", "31911", "series", "Fullmetal Alchemist: Brotherhood", "2009", "Japanese", 9.1,
            Arrays.asList("Animation", "Action", "Adventure"), Arrays.asList("Yasuhiro Irie"),
            Arrays.asList("Romi Park", "Rie Kugimiya"),
            "Two brothers search for a Philosopher's Stone after an attempt to revive their deceased mother goes awry."));
        out.add(starter("tt12343534", "95479", "series", "Jujutsu Kaisen", "2020", "Japanese", 8.5,
            Arrays.asList("Animation", "Action", "Fantasy"), Arrays.asList("Sunghoo Park"),
            Arrays.asList("Junya Enoki", "Yuma Uchida"),
            "A boy swallows a cursed talisman and enters a shaman's school to locate the demon's remaining parts."));
        return out;
    }

    private static RecommendationEngine.MediaItem starter(
            String imdb, String tmdb, String type, String name, String year, String lang, double rating,
            List<String> genres, List<String> dirs, List<String> cast, String desc) {
        RecommendationEngine.MediaItem m = new RecommendationEngine.MediaItem();
        m.id = imdb;
        m.imdbId = imdb;
        m.tmdbId = tmdb;
        m.type = type;
        m.name = name;
        m.releaseInfo = year;
        m.year = RecommendationEngine.extractYear(year, "");
        m.lang = lang;
        m.imdbRating = rating;
        m.genres = new ArrayList<>(genres);
        m.directors = new ArrayList<>(dirs);
        m.cast = new ArrayList<>(cast);
        m.description = desc;
        m.poster = "https://images.metahub.space/poster/small/" + imdb + "/img";
        m.background = "https://images.metahub.space/background/medium/" + imdb + "/img";
        m.sourceTag = "local";
        m.curated = true;
        return m;
    }

    /**
     * Returns an ML-ranked HomeFeed.
     * - allowNetwork=false: instant (<10ms) using cached live pool + local curated catalog.
     * - allowNetwork=true: refreshes live multi-source candidate pool if stale (>6h) or if target languages changed,
     *   and enriches watched/saved IMDb IDs via Cinemeta so cast/director/genre taste learning works on searched titles.
     */
    static final class FeedPayload {
        final RecommendationEngine.HomeFeed feed;
        final String json;
        final boolean cacheHit;

        FeedPayload(RecommendationEngine.HomeFeed feed, String json, boolean cacheHit) {
            this.feed = feed;
            this.json = json;
            this.cacheHit = cacheHit;
        }
    }

    private String stateFingerprint(String progressJson, String savedJson, String eventsJson, String preferredLanguage) {
        String p = progressJson != null ? progressJson : "";
        String s = savedJson != null ? savedJson : "";
        String e = eventsJson != null ? eventsJson : "";
        String l = preferredLanguage != null ? preferredLanguage : "";
        return livePoolVersion + ":" + enrichedMetaCache.size() + ":" + l
            + ":" + p.length() + ":" + p.hashCode()
            + ":" + s.length() + ":" + s.hashCode()
            + ":" + e.length() + ":" + e.hashCode();
    }

    /** Returns memoized feed + serialized JSON in <1ms when neither signals nor live pool changed. */
    FeedPayload recommendWithJson(String progressJson, String savedJson, String eventsJson,
                                  String preferredLanguage, boolean allowNetwork) {
        awaitDiskCache();
        long nowMs = System.currentTimeMillis();
        String key = stateFingerprint(progressJson, savedJson, eventsJson, preferredLanguage);
        if (!allowNetwork) {
            if (key.equals(cachedFeedKey) && cachedFeed != null && !cachedFeedJson.isEmpty()) {
                return new FeedPayload(cachedFeed, cachedFeedJson, true);
            }
        } else if (!livePool.isEmpty() && (nowMs - livePoolFetchedAtMs) < LIVE_CACHE_TTL_MS
                && key.equals(cachedLiveFeedKey) && key.equals(cachedFeedKey)
                && cachedFeed != null && !cachedFeedJson.isEmpty()) {
            return new FeedPayload(cachedFeed, cachedFeedJson, true);
        }
        RecommendationEngine.HomeFeed feed = recommendInternal(
            progressJson, savedJson, eventsJson, preferredLanguage, allowNetwork, nowMs);
        String afterKey = stateFingerprint(progressJson, savedJson, eventsJson, preferredLanguage);
        if (afterKey.equals(cachedFeedKey) && cachedFeed != null && !cachedFeedJson.isEmpty()) {
            if (allowNetwork && !livePool.isEmpty()) cachedLiveFeedKey = afterKey;
            return new FeedPayload(cachedFeed, cachedFeedJson, true);
        }
        String json = MiniJson.stringify(feed.toJsonMap());
        cachedFeed = feed;
        cachedFeedJson = json;
        cachedFeedKey = afterKey;
        if (allowNetwork && !livePool.isEmpty()) cachedLiveFeedKey = afterKey;
        return new FeedPayload(feed, json, false);
    }

    RecommendationEngine.HomeFeed recommend(String progressJson, String savedJson, String eventsJson,
                                            String preferredLanguage, boolean allowNetwork) {
        awaitDiskCache();
        return recommendInternal(progressJson, savedJson, eventsJson, preferredLanguage,
            allowNetwork, System.currentTimeMillis());
    }

    private RecommendationEngine.PoolIndex getOrBuildPoolIndex(long nowMs) {
        String pkey = livePoolVersion + ":" + discoveryPoolVersion + ":" + enrichedMetaCache.size() + ":" + RecommendationEngine.yearOf(nowMs);
        RecommendationEngine.PoolIndex idx = cachedPoolIndex;
        if (idx != null && pkey.equals(cachedPoolIndexKey)) return idx;
        synchronized (poolLock) {
            idx = cachedPoolIndex;
            if (idx != null && pkey.equals(cachedPoolIndexKey)) return idx;
            List<RecommendationEngine.MediaItem> base = new ArrayList<>(
                localCatalog.size() + livePool.size() + discoveryPool.size() + enrichedMetaCache.size() + 8);
            for (RecommendationEngine.MediaItem m : localCatalog) base.add(cloneLite(m));
            for (RecommendationEngine.MediaItem m : livePool) base.add(cloneLite(m));
            for (RecommendationEngine.MediaItem m : discoveryPool.values()) base.add(cloneLite(m));
            for (RecommendationEngine.MediaItem m : enrichedMetaCache.values()) base.add(cloneLite(m));
            idx = RecommendationEngine.indexPool(base, nowMs);
            cachedPoolIndex = idx;
            cachedPoolIndexKey = pkey;
            return idx;
        }
    }

    private RecommendationEngine.HomeFeed recommendInternal(
            String progressJson, String savedJson, String eventsJson,
            String preferredLanguage, boolean allowNetwork, long nowMs) {
        List<RecommendationEngine.UserSignal> signals = RecommendationEngine.parseSignalsFromState(
            progressJson, savedJson, eventsJson, nowMs);

        if (allowNetwork) {
            enrichSignalMetadata(signals);
            List<String> targetLangs = inferTargetRegionalLanguages(signals, preferredLanguage);
            List<String> targetGenres = inferTargetGenres(signals);
            String langKey = String.join(",", targetLangs) + "|" + String.join(",", targetGenres);
            boolean fresh = !livePool.isEmpty()
                && (nowMs - livePoolFetchedAtMs) < LIVE_CACHE_TTL_MS
                && langKey.equals(livePoolLangKey);
            if (!fresh) {
                synchronized (poolLock) {
                    boolean stillFresh = !livePool.isEmpty()
                        && (System.currentTimeMillis() - livePoolFetchedAtMs) < LIVE_CACHE_TTL_MS
                        && langKey.equals(livePoolLangKey);
                    if (!stillFresh) {
                        refreshLivePool(targetLangs, targetGenres, nowMs);
                        livePoolLangKey = langKey;
                    }
                }
            }
        }

        String key = stateFingerprint(progressJson, savedJson, eventsJson, preferredLanguage);
        if (key.equals(cachedFeedKey) && cachedFeed != null) {
            lastFeed = cachedFeed;
            return cachedFeed;
        }

        RecommendationEngine.PoolIndex idx = getOrBuildPoolIndex(nowMs);
        RecommendationEngine.HomeFeed feed = RecommendationEngine.buildHomeFeed(
            idx, signals, preferredLanguage, ALL_LANGUAGES, nowMs);
        lastFeed = feed;
        return feed;
    }

    /** Returns top item-item ML similar titles for a movie/series detail view (legacy array signature). */
    List<Map<String, Object>> similar(String type, String imdbId, String tmdbId, String title,
                                      String progressJson, String savedJson, String eventsJson,
                                      String preferredLanguage, int limit) {
        awaitDiskCache();
        long nowMs = System.currentTimeMillis();
        String cleanImdb = MediaIdentity.cleanImdb(imdbId);
        String cleanTmdb = MediaIdentity.cleanTmdb(tmdbId);
        String mediaType = "series".equalsIgnoreCase(type) ? "series" : "movie";
        String stateKey = stateFingerprint(progressJson, savedJson, eventsJson, preferredLanguage);
        String simKey = stateKey + "|" + discoveryPoolVersion + "|" + mediaType + "|" + cleanImdb + "|" + cleanTmdb + "|"
            + (title != null ? title.trim().toLowerCase(Locale.ROOT) : "") + "|" + limit;
        List<Map<String, Object>> hit = similarCache.get(simKey);
        if (hit != null) return hit;

        RecommendationEngine.PoolIndex idx = getOrBuildPoolIndex(nowMs);
        RecommendationEngine.MediaItem seed = resolveSeed(idx, mediaType, cleanImdb, cleanTmdb, title,
            null, null, null, nowMs, true);
        if (seed == null) return Collections.emptyList();

        RecommendationEngine.TrainedModel model = getOrTrainModel(idx, progressJson, savedJson, eventsJson, preferredLanguage, nowMs);
        List<RecommendationEngine.ScoredItem> sims = RecommendationEngine.similarTo(
            seed, idx.cleanPool, model, nowMs, limit);
        List<Map<String, Object>> out = new ArrayList<>(sims.size());
        for (RecommendationEngine.ScoredItem si : sims) {
            out.add(si.item.toClientMap(si.matchPercent / 100.0, si.badge, si.reason));
        }
        similarCache.put(simKey, out);
        return out;
    }

    /**
     * Exploratory multi-section similar & discovery recommendations for Detail view.
     * Expands candidates live (director/cast filmography, genre deep pages, same-era catalog),
     * respects session trail exclusions + rolling impression decay, and rotates across refreshes.
     */
    RecommendationEngine.SimilarSections similarSections(
            String type, String imdbId, String tmdbId, String title,
            String genresHint, String yearHint, String langHint,
            String progressJson, String savedJson, String eventsJson,
            String preferredLanguage, int similarLimit, int exploreLimit,
            Set<String> excludeKeys, int refreshEpoch, boolean allowNetwork) {
        awaitDiskCache();
        long nowMs = System.currentTimeMillis();
        String cleanImdb = MediaIdentity.cleanImdb(imdbId);
        String cleanTmdb = MediaIdentity.cleanTmdb(tmdbId);
        String mediaType = "series".equalsIgnoreCase(type) ? "series" : "movie";

        RecommendationEngine.PoolIndex idx = getOrBuildPoolIndex(nowMs);
        RecommendationEngine.MediaItem seed = resolveSeed(idx, mediaType, cleanImdb, cleanTmdb, title,
            genresHint, yearHint, langHint, nowMs, allowNetwork);
        if (seed == null) {
            return new RecommendationEngine.SimilarSections(Collections.emptyList(), Collections.emptyList(), "");
        }

        if (allowNetwork) {
            if (expandSimilarCandidates(seed, mediaType, refreshEpoch, nowMs)) {
                idx = getOrBuildPoolIndex(nowMs);
            }
        }

        String seedKey = seed.canonicalKey();
        int visit = seedVisitCounts.merge(seedKey, 1, Integer::sum);
        int exploreSeed = Math.max(1, visit + refreshEpoch * 7);

        Map<String, Integer> activeImpressions = snapshotActiveImpressions(nowMs);
        RecommendationEngine.TrainedModel model = getOrTrainModel(
            idx, progressJson, savedJson, eventsJson, preferredLanguage, nowMs);

        RecommendationEngine.SimilarSections sections = RecommendationEngine.buildSimilarSections(
            seed, idx.cleanPool, model, nowMs, similarLimit, exploreLimit,
            excludeKeys, activeImpressions, exploreSeed);

        recordImpressions(sections.similar, nowMs);
        recordImpressions(sections.explore, nowMs);
        return sections;
    }

    static Set<String> parseExcludeKeys(String raw) {
        if (raw == null || raw.trim().isEmpty()) return Collections.emptySet();
        Set<String> out = new HashSet<>();
        int count = 0;
        for (String tok : raw.split(",")) {
            String t = tok.trim();
            if (t.isEmpty()) continue;
            out.add(t);
            String imdb = MediaIdentity.cleanImdb(t);
            if (!imdb.isEmpty()) out.add(imdb);
            String tmdb = MediaIdentity.cleanTmdb(t);
            if (!tmdb.isEmpty()) out.add(tmdb);
            if (++count >= 80) break;
        }
        return out;
    }

    private RecommendationEngine.TrainedModel getOrTrainModel(
            RecommendationEngine.PoolIndex idx, String progressJson, String savedJson,
            String eventsJson, String preferredLanguage, long nowMs) {
        String stateKey = stateFingerprint(progressJson, savedJson, eventsJson, preferredLanguage);
        RecommendationEngine.HomeFeed lf = lastFeed;
        if (lf != null && lf.model != null && stateKey.equals(cachedFeedKey)) {
            return lf.model;
        }
        return RecommendationEngine.train(idx,
            RecommendationEngine.parseSignalsFromState(progressJson, savedJson, eventsJson, nowMs),
            preferredLanguage, nowMs);
    }

    private RecommendationEngine.MediaItem resolveSeed(
            RecommendationEngine.PoolIndex idx, String mediaType, String cleanImdb, String cleanTmdb,
            String title, String genresHint, String yearHint, String langHint, long nowMs, boolean allowNetwork) {
        RecommendationEngine.MediaItem seed = idx.find(mediaType, cleanImdb, cleanTmdb, title);
        if (allowNetwork && (seed == null || seed.genres.isEmpty() || seed.cast.isEmpty()) && !cleanImdb.isEmpty()) {
            String missKey = mediaType + ":" + cleanImdb;
            Long missedAt = missedMetaCache.get(missKey);
            if (missedAt == null || (nowMs - missedAt) >= MISSED_META_TTL_MS) {
                RecommendationEngine.MediaItem fetched = fetchCinemetaMeta(mediaType, cleanImdb, langHint);
                if (fetched != null) {
                    enrichedMetaCache.put(cleanImdb, fetched);
                    if (seed != null) {
                        seed = cloneLite(seed);
                        RecommendationEngine.mergeInto(seed, fetched);
                    } else {
                        seed = fetched;
                    }
                } else {
                    missedMetaCache.put(missKey, nowMs);
                }
            }
        }
        if (seed == null && ((title != null && !title.trim().isEmpty()) || !cleanImdb.isEmpty() || !cleanTmdb.isEmpty())) {
            RecommendationEngine.MediaItem synth = new RecommendationEngine.MediaItem();
            synth.type = mediaType;
            synth.imdbId = cleanImdb;
            synth.tmdbId = cleanTmdb;
            synth.id = !cleanImdb.isEmpty() ? cleanImdb : (!cleanTmdb.isEmpty() ? cleanTmdb : (title != null ? title.trim() : ""));
            synth.name = title != null ? title.trim() : "";
            seed = synth;
        }
        if (seed != null) {
            seed = cloneLite(seed);
            if (seed.genres.isEmpty() && genresHint != null && !genresHint.isEmpty()) {
                for (String g : genresHint.split(",")) {
                    String gt = g.trim();
                    if (!gt.isEmpty()) seed.genres.add(gt);
                }
            }
            if (seed.year <= 0 && yearHint != null && !yearHint.isEmpty()) {
                seed.year = RecommendationEngine.extractYear(yearHint, "");
            }
            if (seed.lang.isEmpty() && langHint != null && !langHint.isEmpty()) {
                String canon = StreamSniffer.canonicalLanguage(langHint);
                if (canon != null) seed.lang = canon;
            }
        }
        return seed;
    }

    private static String matchCinemetaGenre(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        if (CINEMETA_GENRES.contains(t)) return t;
        for (String cg : CINEMETA_GENRES) {
            if (cg.equalsIgnoreCase(t)) return cg;
        }
        if ("Science Fiction".equalsIgnoreCase(t)) return "Sci-Fi";
        if ("Action & Adventure".equalsIgnoreCase(t)) return "Action";
        return "";
    }

    /** Expands candidate pool on-demand with fresh genre deep cuts, same-era hits, and director/cast filmography. */
    private boolean expandSimilarCandidates(RecommendationEngine.MediaItem seed, String mediaType,
                                            int refreshEpoch, long nowMs) {
        List<String> urls = new ArrayList<>(6);
        List<String> validGenres = new ArrayList<>(2);
        for (String g : seed.genres) {
            String cg = matchCinemetaGenre(g);
            if (!cg.isEmpty() && !validGenres.contains(cg)) {
                validGenres.add(cg);
                if (validGenres.size() >= 2) break;
            }
        }
        if (!validGenres.isEmpty()) {
            String g1 = encodeUrl(validGenres.get(0));
            int skip1 = 40 + (Math.abs(refreshEpoch) % 5) * 40;
            urls.add(CINE_CAT + "imdbRating/catalog/" + mediaType + "/imdbRating/genre=" + g1 + ".json");
            urls.add(CINE_CAT + "top/catalog/" + mediaType + "/top/genre=" + g1 + "&skip=" + skip1 + ".json");
            if (validGenres.size() >= 2) {
                String g2 = encodeUrl(validGenres.get(1));
                int skip2 = (Math.abs(refreshEpoch) % 4) * 40;
                urls.add(CINE_CAT + "top/catalog/" + mediaType + "/top/genre=" + g2
                    + (skip2 > 0 ? ("&skip=" + skip2) : "") + ".json");
            }
        }
        int curYear = RecommendationEngine.yearOf(nowMs);
        if (seed.year >= 1975 && seed.year <= curYear) {
            int offset = refreshEpoch == 0 ? 0 : ((refreshEpoch % 2 == 1) ? -1 : 1);
            int targetYear = Math.max(1975, Math.min(curYear, seed.year + offset));
            urls.add(CINE_CAT + "year/catalog/" + mediaType + "/year/genre=" + targetYear + ".json");
        }
        if (!seed.directors.isEmpty() && seed.directors.get(0).trim().length() >= 3) {
            urls.add(CINE + "catalog/" + mediaType + "/top/search=" + encodeUrl(seed.directors.get(0).trim()) + ".json");
        }
        if (!seed.cast.isEmpty() && seed.cast.get(0).trim().length() >= 3 && (seed.directors.isEmpty() || refreshEpoch > 0)) {
            int castIdx = Math.abs(refreshEpoch) % Math.min(2, seed.cast.size());
            urls.add(CINE + "catalog/" + mediaType + "/top/search=" + encodeUrl(seed.cast.get(castIdx).trim()) + ".json");
        }

        List<String> toFetch = new ArrayList<>();
        for (String u : urls) {
            Long last = discoveryUrlFetchedAt.get(u);
            if (last == null || (nowMs - last) >= DISCOVERY_URL_TTL_MS) {
                discoveryUrlFetchedAt.put(u, nowMs);
                toFetch.add(u);
            }
        }
        String seedLang = seed.effectiveLang();
        boolean fetchRegional = "movie".equals(mediaType) && !seedLang.isEmpty() && WIKIDATA_LANG_QID.containsKey(seedLang);
        if (fetchRegional) {
            String regKey = "wikidata:" + seedLang;
            Long lastReg = discoveryUrlFetchedAt.get(regKey);
            if (lastReg == null || (nowMs - lastReg) >= DISCOVERY_URL_TTL_MS) {
                discoveryUrlFetchedAt.put(regKey, nowMs);
            } else {
                fetchRegional = false;
            }
        }
        if (toFetch.isEmpty() && !fetchRegional) return false;

        List<Future<List<RecommendationEngine.MediaItem>>> futures = new ArrayList<>(toFetch.size() + (fetchRegional ? 1 : 0));
        for (String u : toFetch) {
            futures.add(FETCH_POOL.submit(() -> fetchCinemetaCatalog(u, mediaType, "discover")));
        }
        if (fetchRegional) {
            futures.add(FETCH_POOL.submit(() -> fetchWikidataRegionalReleases(seedLang, nowMs)));
        }

        int added = 0;
        long deadline = System.currentTimeMillis() + 1900L;
        for (Future<List<RecommendationEngine.MediaItem>> f : futures) {
            long rem = Math.max(80L, deadline - System.currentTimeMillis());
            try {
                List<RecommendationEngine.MediaItem> batch = f.get(rem, TimeUnit.MILLISECONDS);
                if (batch == null) continue;
                for (RecommendationEngine.MediaItem m : batch) {
                    if (m == null || !RecommendationEngine.passesAntiSlop(m, nowMs, false)) continue;
                    String ck = m.canonicalKey();
                    RecommendationEngine.MediaItem ex = discoveryPool.get(ck);
                    if (ex != null) {
                        RecommendationEngine.mergeInto(ex, m);
                    } else if (discoveryPool.size() < MAX_DISCOVERY_POOL) {
                        discoveryPool.put(ck, m);
                        added++;
                    }
                }
            } catch (Exception ignored) {}
        }
        if (added > 0) {
            discoveryPoolVersion++;
            return true;
        }
        return false;
    }

    private Map<String, Integer> snapshotActiveImpressions(long nowMs) {
        Map<String, Integer> out = new HashMap<>();
        synchronized (recentSimilarImpressions) {
            java.util.Iterator<Map.Entry<String, Impression>> it = recentSimilarImpressions.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, Impression> e = it.next();
                if ((nowMs - e.getValue().lastShownMs) > IMPRESSION_DECAY_MS) {
                    it.remove();
                } else {
                    out.put(e.getKey(), e.getValue().count);
                }
            }
        }
        return out;
    }

    private void recordImpressions(List<RecommendationEngine.ScoredItem> items, long nowMs) {
        if (items == null || items.isEmpty()) return;
        synchronized (recentSimilarImpressions) {
            for (RecommendationEngine.ScoredItem si : items) {
                if (si == null || si.item == null) continue;
                String ck = si.item.canonicalKey();
                Impression imp = recentSimilarImpressions.get(ck);
                if (imp == null || (nowMs - imp.lastShownMs) > IMPRESSION_DECAY_MS) {
                    recentSimilarImpressions.put(ck, new Impression(1, nowMs));
                } else {
                    imp.count = Math.min(8, imp.count + 1);
                    imp.lastShownMs = nowMs;
                }
            }
        }
    }

    private List<RecommendationEngine.MediaItem> buildCombinedPool(List<RecommendationEngine.UserSignal> signals) {
        List<RecommendationEngine.MediaItem> combined = new ArrayList<>(localCatalog.size() + livePool.size() + 32);
        for (RecommendationEngine.MediaItem m : localCatalog) combined.add(cloneLite(m));
        for (RecommendationEngine.MediaItem m : livePool) combined.add(cloneLite(m));
        for (RecommendationEngine.MediaItem m : enrichedMetaCache.values()) combined.add(cloneLite(m));
        for (RecommendationEngine.UserSignal sig : signals) {
            if (sig.snapshot != null) combined.add(cloneLite(sig.snapshot));
        }
        return combined;
    }

    private static RecommendationEngine.MediaItem findInPool(
            List<RecommendationEngine.MediaItem> pool, String type, String imdb, String tmdb, String title) {
        for (RecommendationEngine.MediaItem m : pool) {
            if (!m.type.equals(type)) continue;
            if (!imdb.isEmpty() && imdb.equals(m.imdbId)) return m;
            if (!tmdb.isEmpty() && tmdb.equals(m.tmdbId)) return m;
        }
        if (title != null && !title.trim().isEmpty()) {
            String lo = title.trim().toLowerCase(Locale.ROOT);
            for (RecommendationEngine.MediaItem m : pool) {
                if (m.type.equals(type) && m.name.toLowerCase(Locale.ROOT).equals(lo)) return m;
            }
        }
        return null;
    }

    // ==================== Watch-History Metadata Enrichment ====================

    private void enrichSignalMetadata(List<RecommendationEngine.UserSignal> signals) {
        Set<String> toFetch = new LinkedHashSet<>();
        Map<String, String> typeByImdb = new HashMap<>();
        Map<String, String> knownLang = new HashMap<>();

        Set<String> localImdbs = new HashSet<>();
        for (RecommendationEngine.MediaItem m : localCatalog) {
            if (!m.imdbId.isEmpty() && !m.genres.isEmpty() && !m.cast.isEmpty()) localImdbs.add(m.imdbId);
        }
        for (RecommendationEngine.UserSignal sig : signals) {
            String imdb = sig.imdbId;
            if (imdb.isEmpty() || localImdbs.contains(imdb) || enrichedMetaCache.containsKey(imdb)) continue;
            if (sig.snapshot != null && !sig.snapshot.genres.isEmpty() && !sig.snapshot.cast.isEmpty()) continue;
            toFetch.add(imdb);
            typeByImdb.put(imdb, sig.type);
            if (sig.snapshot != null && !sig.snapshot.lang.isEmpty()) knownLang.put(imdb, sig.snapshot.lang);
            if (toFetch.size() >= 10) break;
        }
        if (toFetch.isEmpty()) return;

        List<Future<?>> futures = new ArrayList<>();
        for (String imdb : toFetch) {
            futures.add(FETCH_POOL.submit(() -> {
                RecommendationEngine.MediaItem m = fetchCinemetaMeta(
                    typeByImdb.getOrDefault(imdb, "movie"), imdb, knownLang.get(imdb));
                if (m != null) enrichedMetaCache.put(imdb, m);
            }));
        }
        for (Future<?> f : futures) {
            try { f.get(3500, TimeUnit.MILLISECONDS); } catch (Exception ignored) {}
        }
    }

    // ==================== Multi-Source Live Candidate Refresh ====================

    private void refreshLivePool(List<String> targetLangs, List<String> targetGenres, long nowMs) {
        List<Callable<List<RecommendationEngine.MediaItem>>> tasks = new ArrayList<>();

        // 1. Fast Cinemeta core catalogs (direct host avoids 307 redirect, plus skip=50 deep pages for real exploration!)
        tasks.add(() -> fetchCinemetaCatalog(CINE_CAT + "top/catalog/movie/top.json", "movie", "cinemeta"));
        tasks.add(() -> fetchCinemetaCatalog(CINE_CAT + "top/catalog/movie/top/skip=50.json", "movie", "cinemeta"));
        tasks.add(() -> fetchCinemetaCatalog(CINE_CAT + "imdbRating/catalog/movie/imdbRating.json", "movie", "cinemeta"));
        tasks.add(() -> fetchCinemetaCatalog(CINE_CAT + "imdbRating/catalog/movie/imdbRating/skip=50.json", "movie", "cinemeta"));
        tasks.add(() -> fetchCinemetaCatalog(CINE_CAT + "top/catalog/series/top.json", "series", "cinemeta"));
        tasks.add(() -> fetchCinemetaCatalog(CINE_CAT + "top/catalog/series/top/genre=Animation.json", "series", "cinemeta"));

        // 2. Dynamic genre catalogs matching learned top genres + 1 rotating exploration genre!
        int gAdded = 0;
        Set<String> fetchedGenres = new HashSet<>();
        for (String g : targetGenres) {
            if (gAdded >= 2) break;
            String cg = matchCinemetaGenre(g);
            if (cg.isEmpty() || !fetchedGenres.add(cg)) continue;
            String enc = encodeUrl(cg);
            tasks.add(() -> fetchCinemetaCatalog(CINE_CAT + "top/catalog/movie/top/genre=" + enc + ".json", "movie", "cinemeta"));
            gAdded++;
        }
        int rotIdx = (int) ((nowMs / LIVE_CACHE_TTL_MS) % EXPLORE_GENRE_ROTATION.size());
        for (int tries = 0; tries < EXPLORE_GENRE_ROTATION.size(); tries++) {
            String expGenre = EXPLORE_GENRE_ROTATION.get((rotIdx + tries) % EXPLORE_GENRE_ROTATION.size());
            if (fetchedGenres.add(expGenre)) {
                String enc = encodeUrl(expGenre);
                tasks.add(() -> fetchCinemetaCatalog(CINE_CAT + "imdbRating/catalog/movie/imdbRating/genre=" + enc + ".json", "movie", "discover"));
                break;
            }
        }

        // 3. Real OTT Streaming Catalogs (Indian OTT nfxprm/hstzee + JioHotstar, Netflix, Prime Video, Crunchyroll)
        tasks.add(() -> fetchCinemetaCatalog("https://indiastreams.rdata.in/catalog/movie/nfxprm.json", "movie", "nfxprm"));
        tasks.add(() -> fetchCinemetaCatalog("https://indiastreams.rdata.in/catalog/movie/hstzee.json", "movie", "hstzee"));
        tasks.add(() -> fetchCinemetaCatalog(STREAMING_CAT + "jhs/catalog/movie/jhs.json", "movie", "jhs"));
        tasks.add(() -> fetchCinemetaCatalog(STREAMING_CAT + "nfx/catalog/movie/nfx.json", "movie", "nfx"));
        tasks.add(() -> fetchCinemetaCatalog(STREAMING_CAT + "amp/catalog/movie/amp.json", "movie", "amp"));
        tasks.add(() -> fetchCinemetaCatalog(STREAMING_CAT + "cru/catalog/series/cru.json", "series", "cru"));

        // 4. Wikidata + Cinemeta fresh regional new releases (previous and current year, date <= NOW(), sitelinks >= 4)
        for (int i = 0; i < targetLangs.size() && i < 2; i++) {
            String lang = targetLangs.get(i);
            if (WIKIDATA_LANG_QID.containsKey(lang)) {
                tasks.add(() -> fetchWikidataRegionalReleases(lang, nowMs));
            }
        }

        List<Future<List<RecommendationEngine.MediaItem>>> futures = new ArrayList<>(tasks.size());
        for (Callable<List<RecommendationEngine.MediaItem>> task : tasks) {
            futures.add(FETCH_POOL.submit(task));
        }

        Map<String, RecommendationEngine.MediaItem> merged = new LinkedHashMap<>();
        long deadline = System.currentTimeMillis() + 5500L;
        for (Future<List<RecommendationEngine.MediaItem>> f : futures) {
            long rem = Math.max(200L, deadline - System.currentTimeMillis());
            try {
                List<RecommendationEngine.MediaItem> batch = f.get(rem, TimeUnit.MILLISECONDS);
                if (batch == null) continue;
                for (RecommendationEngine.MediaItem m : batch) {
                    if (m == null) continue;
                    String k = m.canonicalKey();
                    RecommendationEngine.MediaItem ex = merged.get(k);
                    if (ex == null) merged.put(k, m);
                    else RecommendationEngine.mergeInto(ex, m);
                }
            } catch (Exception ignored) {}
        }

        if (!merged.isEmpty()) {
            List<RecommendationEngine.MediaItem> next = new ArrayList<>(merged.values());
            synchronized (poolLock) {
                this.livePool = next;
                this.livePoolFetchedAtMs = nowMs;
                this.livePoolVersion++;
            }
            FETCH_POOL.execute(() -> saveDiskCache(next, nowMs));
        }
    }

    static List<RecommendationEngine.MediaItem> parseCinemetaMetas(String json, String defaultType, String sourceTag) {
        Map<String, Object> root = MiniJson.asObject(MiniJson.parse(json));
        List<Object> metas = root != null ? MiniJson.asArray(root.get("metas")) : null;
        if (metas == null) return Collections.emptyList();
        List<RecommendationEngine.MediaItem> out = new ArrayList<>(metas.size());
        for (Object o : metas) {
            RecommendationEngine.MediaItem m = RecommendationEngine.fromMap(
                MiniJson.asObject(o), defaultType, sourceTag);
            if (m != null) out.add(m);
        }
        return out;
    }

    private List<RecommendationEngine.MediaItem> fetchCinemetaCatalog(String url, String defaultType, String sourceTag) {
        try {
            String json = StreamBackend.httpGet(url, null, 2500, 4200, 1_500_000);
            return parseCinemetaMetas(json, defaultType, sourceTag);
        } catch (IOException ignored) {
            return Collections.emptyList();
        }
    }

    private RecommendationEngine.MediaItem fetchCinemetaMeta(String type, String imdb, String knownLang) {
        try {
            String json = StreamBackend.httpGet(CINE + "meta/" + type + "/" + imdb + ".json",
                null, 2000, 3000, 350_000);
            Map<String, Object> root = MiniJson.asObject(MiniJson.parse(json));
            Map<String, Object> meta = root != null ? MiniJson.asObject(root.get("meta")) : null;
            RecommendationEngine.MediaItem m = RecommendationEngine.fromMap(meta, type, "cinemeta_meta");
            if (m != null && m.lang.isEmpty() && knownLang != null && !knownLang.isEmpty()) {
                String canon = StreamSniffer.canonicalLanguage(knownLang);
                if (canon != null) m.lang = canon;
            }
            return m;
        } catch (IOException ignored) {
            return null;
        }
    }

    private List<RecommendationEngine.MediaItem> fetchWikidataRegionalReleases(String language, long nowMs) {
        String qid = WIKIDATA_LANG_QID.get(language);
        if (qid == null) return Collections.emptyList();
        int curYear = RecommendationEngine.extractYear(
            java.time.Instant.ofEpochMilli(nowMs).toString(), "");
        if (curYear < 2024) curYear = 2026;
        int minYear = curYear - 1;

        String sparql = "SELECT ?imdb ?sitelinks WHERE { "
            + "?item wdt:P31 wd:Q11424; wdt:P364 wd:" + qid + "; wdt:P345 ?imdb; wdt:P577 ?date; wikibase:sitelinks ?sitelinks. "
            + "FILTER(?date <= NOW() && YEAR(?date) >= " + minYear + " && ?sitelinks >= 4) "
            + "} ORDER BY DESC(?date) DESC(?sitelinks) LIMIT 18";

        try {
            String url = "https://query.wikidata.org/sparql?format=json&query=" + encodeUrl(sparql);
            Map<String, String> hdr = new LinkedHashMap<>();
            hdr.put("Accept", "application/sparql-results+json");
            hdr.put("User-Agent", "FreedooomTV/2.0 (Android TV)");
            String json = StreamBackend.httpGet(url, hdr, 2500, 4200, 128_000);
            Map<String, Integer> imdbSitelinks = parseWikidataReleases(json);
            if (imdbSitelinks.isEmpty()) return Collections.emptyList();

            List<Future<RecommendationEngine.MediaItem>> metaFutures = new ArrayList<>();
            int count = 0;
            for (Map.Entry<String, Integer> e : imdbSitelinks.entrySet()) {
                if (count++ >= 12) break;
                String tid = e.getKey();
                int sl = e.getValue();
                metaFutures.add(FETCH_POOL.submit(() -> {
                    RecommendationEngine.MediaItem m = fetchCinemetaMeta("movie", tid, language);
                    if (m != null) {
                        m.lang = language;
                        m.sitelinks = Math.max(m.sitelinks, sl);
                        m.sourceTag = "wikidata";
                    }
                    return m;
                }));
            }
            List<RecommendationEngine.MediaItem> out = new ArrayList<>();
            for (Future<RecommendationEngine.MediaItem> mf : metaFutures) {
                try {
                    RecommendationEngine.MediaItem m = mf.get(2400, TimeUnit.MILLISECONDS);
                    if (m != null) out.add(m);
                } catch (Exception ignored) {}
            }
            return out;
        } catch (IOException ignored) {
            return Collections.emptyList();
        }
    }

    static Map<String, Integer> parseWikidataReleases(String json) {
        Map<String, Integer> out = new LinkedHashMap<>();
        Map<String, Object> root = MiniJson.asObject(MiniJson.parse(json));
        Map<String, Object> results = root != null ? MiniJson.asObject(root.get("results")) : null;
        List<Object> bindings = results != null ? MiniJson.asArray(results.get("bindings")) : null;
        if (bindings == null) return out;
        for (Object item : bindings) {
            Map<String, Object> row = MiniJson.asObject(item);
            if (row == null) continue;
            Map<String, Object> imdbObj = MiniJson.asObject(row.get("imdb"));
            Map<String, Object> slObj = MiniJson.asObject(row.get("sitelinks"));
            String imdb = MediaIdentity.cleanImdb(MiniJson.str(imdbObj, "value"));
            int sl = MiniJson.numInt(slObj, "value", 4);
            if (!imdb.isEmpty()) {
                out.put(imdb, Math.max(sl, out.getOrDefault(imdb, 0)));
            }
        }
        return out;
    }

    private List<String> inferTargetRegionalLanguages(List<RecommendationEngine.UserSignal> signals,
                                                      String preferredLanguage) {
        Map<String, Double> scores = new LinkedHashMap<>();
        String pref = StreamSniffer.canonicalLanguage(preferredLanguage);
        if (pref != null && WIKIDATA_LANG_QID.containsKey(pref)) {
            scores.put(pref, 3.0);
        }
        Map<String, RecommendationEngine.MediaItem> localByImdb = new HashMap<>();
        for (RecommendationEngine.MediaItem m : localCatalog) {
            if (!m.imdbId.isEmpty()) localByImdb.put(m.imdbId, m);
        }
        for (RecommendationEngine.UserSignal sig : signals) {
            if (sig.label <= 0) continue;
            String lang = "";
            if (sig.snapshot != null && !sig.snapshot.lang.isEmpty()) lang = sig.snapshot.lang;
            else if (localByImdb.containsKey(sig.imdbId)) lang = localByImdb.get(sig.imdbId).lang;
            else if (enrichedMetaCache.containsKey(sig.imdbId)) lang = enrichedMetaCache.get(sig.imdbId).lang;
            if (!lang.isEmpty() && WIKIDATA_LANG_QID.containsKey(lang)) {
                scores.put(lang, scores.getOrDefault(lang, 0.0) + sig.label * sig.weight);
            }
        }
        List<Map.Entry<String, Double>> sorted = new ArrayList<>(scores.entrySet());
        sorted.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, Double> e : sorted) {
            out.add(e.getKey());
            if (out.size() >= 2) break;
        }
        // Default regional Indian discovery when cold-start (Telugu + Hindi) so Indian cinema stays fresh
        if (out.isEmpty()) {
            out.add("Telugu");
            out.add("Hindi");
        } else if (out.size() == 1) {
            String backup = "Hindi".equals(out.get(0)) ? "Telugu" : "Hindi";
            out.add(backup);
        }
        return out;
    }

    private List<String> inferTargetGenres(List<RecommendationEngine.UserSignal> signals) {
        Map<String, Double> counts = new HashMap<>();
        Map<String, RecommendationEngine.MediaItem> byImdb = new HashMap<>();
        for (RecommendationEngine.MediaItem m : localCatalog) {
            if (!m.imdbId.isEmpty()) byImdb.put(m.imdbId, m);
        }
        byImdb.putAll(enrichedMetaCache);
        for (RecommendationEngine.UserSignal sig : signals) {
            if (sig.label <= 0) continue;
            RecommendationEngine.MediaItem m = byImdb.get(sig.imdbId);
            if (m == null) m = sig.snapshot;
            if (m == null) continue;
            for (String g : m.genres) {
                counts.put(g, counts.getOrDefault(g, 0.0) + sig.label * sig.weight);
            }
        }
        List<Map.Entry<String, Double>> sorted = new ArrayList<>(counts.entrySet());
        sorted.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, Double> e : sorted) {
            out.add(e.getKey());
            if (out.size() >= 2) break;
        }
        if (out.isEmpty()) {
            out.add("Action");
            out.add("Thriller");
        }
        return out;
    }

    // ==================== Lightweight Disk Cache ====================

    private void loadDiskCache() {
        if (cacheDir == null) return;
        File f = new File(cacheDir, "rec_pool_cache.json");
        if (!f.isFile() || f.length() <= 2 || f.length() > 6_000_000L) return;
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) f.length()];
            int read = 0;
            while (read < buf.length) {
                int n = in.read(buf, read, buf.length - read);
                if (n <= 0) break;
                read += n;
            }
            Map<String, Object> root = MiniJson.asObject(MiniJson.parse(new String(buf, 0, read, StandardCharsets.UTF_8)));
            if (root == null) return;
            long ts = MiniJson.numLong(root, "fetchedAt", 0L);
            if (System.currentTimeMillis() - ts > META_CACHE_TTL_MS) return;
            List<Object> items = MiniJson.asArray(root.get("items"));
            if (items == null || items.isEmpty()) return;
            List<RecommendationEngine.MediaItem> loaded = new ArrayList<>(items.size());
            for (Object o : items) {
                Map<String, Object> mo = MiniJson.asObject(o);
                RecommendationEngine.MediaItem m = RecommendationEngine.fromMap(
                    mo, MiniJson.str(mo, "type"), MiniJson.str(mo, "_src"));
                if (m != null) loaded.add(m);
            }
            if (!loaded.isEmpty()) {
                synchronized (poolLock) {
                    this.livePool = loaded;
                    this.livePoolFetchedAtMs = ts;
                    this.livePoolVersion++;
                }
            }
        } catch (Exception ignored) {}
    }

    private void saveDiskCache(List<RecommendationEngine.MediaItem> pool, long nowMs) {
        if (cacheDir == null || pool.isEmpty()) return;
        try {
            if (!cacheDir.exists()) cacheDir.mkdirs();
            List<Map<String, Object>> serialized = new ArrayList<>(Math.min(400, pool.size()));
            for (RecommendationEngine.MediaItem m : pool) {
                if (serialized.size() >= 400) break;
                Map<String, Object> map = m.toClientMap(0, "", "");
                map.put("_src", m.sourceTag);
                if (m.popularity > 0) map.put("popularity", m.popularity);
                if (m.trakt > 0 || m.moviedbPop > 0) {
                    Map<String, Object> pops = new LinkedHashMap<>();
                    if (m.trakt > 0) pops.put("trakt", m.trakt);
                    if (m.moviedbPop > 0) pops.put("moviedb", m.moviedbPop);
                    map.put("popularities", pops);
                }
                if (m.sitelinks > 0) map.put("sitelinks", m.sitelinks);
                serialized.add(map);
            }
            Map<String, Object> wrapper = new LinkedHashMap<>();
            wrapper.put("fetchedAt", nowMs);
            wrapper.put("items", serialized);
            byte[] bytes = MiniJson.stringify(wrapper).getBytes(StandardCharsets.UTF_8);
            File tmp = new File(cacheDir, "rec_pool_cache.json.tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(bytes);
            }
            File dst = new File(cacheDir, "rec_pool_cache.json");
            if (!tmp.renameTo(dst)) {
                try (FileOutputStream out = new FileOutputStream(dst)) { out.write(bytes); }
                tmp.delete();
            }
        } catch (Exception ignored) {}
    }

    private static RecommendationEngine.MediaItem cloneLite(RecommendationEngine.MediaItem src) {
        RecommendationEngine.MediaItem c = new RecommendationEngine.MediaItem();
        c.id = src.id;
        c.imdbId = src.imdbId;
        c.tmdbId = src.tmdbId;
        c.type = src.type;
        c.name = src.name;
        c.releaseInfo = src.releaseInfo;
        c.year = src.year;
        c.released = src.released;
        c.releasedEpochMs = src.releasedEpochMs;
        c.runtime = src.runtime;
        c.runtimeMin = src.runtimeMin;
        c.imdbRating = src.imdbRating;
        c.lang = src.lang;
        c.inferredLang = src.inferredLang;
        c.country = src.country;
        c.genres = new ArrayList<>(src.genres);
        c.directors = new ArrayList<>(src.directors);
        c.cast = new ArrayList<>(src.cast);
        c.description = src.description;
        c.poster = src.poster;
        c.background = src.background;
        c.popularity = src.popularity;
        c.trakt = src.trakt;
        c.moviedbPop = src.moviedbPop;
        c.sitelinks = src.sitelinks;
        c.sourceTag = src.sourceTag;
        c.curated = src.curated;
        c.cachedTokens = src.cachedTokens;
        c.cachedCanonKey = src.cachedCanonKey;
        return c;
    }

    private static String encodeUrl(String s) {
        try { return URLEncoder.encode(s, StandardCharsets.UTF_8.name()); }
        catch (Exception e) { return s; }
    }
}
