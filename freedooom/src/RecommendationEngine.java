package com.freedooom.tv;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

final class RecommendationEngine {
    static final double BAYES_PRIOR_MEAN = 6.7;
    static final double BAYES_PRIOR_STRENGTH = 35.0;
    static final double MIN_QUALITY_FLOOR = 6.0;
    static final double MIN_NEW_RELEASE_FLOOR = 6.4;
    static final double HALF_LIFE_DAYS = 21.0;
    static final double MMR_LAMBDA = 0.78;

    private static final double LN2 = Math.log(2.0);
    private static final long DAY_MS = 86_400_000L;

    private static final Set<String> SOUTH_INDIAN = new HashSet<>(Arrays.asList(
        "Telugu", "Tamil", "Malayalam", "Kannada"));
    private static final Set<String> INDIAN = new HashSet<>(Arrays.asList(
        "Telugu", "Hindi", "Tamil", "Malayalam", "Kannada", "Marathi", "Bengali", "Punjabi"));
    private static final Set<String> EAST_ASIAN = new HashSet<>(Arrays.asList(
        "Korean", "Japanese"));
    private static final Set<String> WESTERN = new HashSet<>(Arrays.asList(
        "English", "Spanish", "French", "German", "Italian"));

    private static final Set<String> STOPWORDS = new HashSet<>(Arrays.asList(
        "that", "this", "with", "from", "they", "them", "their", "there", "where", "when",
        "what", "which", "while", "whose", "into", "onto", "over", "under", "after", "before",
        "about", "against", "between", "through", "during", "without", "within", "along",
        "following", "across", "behind", "beyond", "plus", "except", "have", "has", "had",
        "having", "been", "being", "will", "would", "could", "should", "must", "might",
        "does", "doing", "done", "make", "made", "find", "finds", "take", "takes", "come",
        "comes", "goes", "going", "just", "only", "very", "more", "most", "some", "such",
        "than", "then", "also", "back", "life", "world", "story", "film", "movie", "series",
        "young", "years", "year", "time", "must", "turns", "becomes", "lives", "himself",
        "herself", "themselves", "another", "other", "both", "each", "every", "same", "first",
        "last", "long", "great", "little", "good", "best", "true", "based", "named", "known"
    ));

    static final class MediaItem {
        String id = "";
        String imdbId = "";
        String tmdbId = "";
        String type = "movie";
        String name = "";
        String releaseInfo = "";
        int year;
        String released = "";
        long releasedEpochMs;
        String runtime = "";
        int runtimeMin;
        double imdbRating;
        String lang = "";
        String inferredLang = "";
        String country = "";
        List<String> genres = new ArrayList<>();
        List<String> directors = new ArrayList<>();
        List<String> cast = new ArrayList<>();
        String description = "";
        String poster = "";
        String background = "";
        double popularity;
        double trakt;
        double moviedbPop;
        int sitelinks;
        String sourceTag = "";
        boolean curated;
        transient Set<String> cachedTokens;
        transient String cachedCanonKey;

        String canonicalKey() {
            String k = cachedCanonKey;
            if (k != null) return k;
            String t = "series".equalsIgnoreCase(type) ? "series" : "movie";
            if (!imdbId.isEmpty()) k = t + ":" + imdbId;
            else if (!tmdbId.isEmpty()) k = t + ":tmdb:" + tmdbId;
            else k = t + ":" + id;
            cachedCanonKey = k;
            return k;
        }

        Set<String> synopsisTokens() {
            Set<String> t = cachedTokens;
            if (t == null) {
                t = extractSynopsisTokens(description);
                cachedTokens = t;
            }
            return t;
        }

        String effectiveLang() {
            return !lang.isEmpty() ? lang : inferredLang;
        }

        boolean isAnime() {
            boolean anim = false;
            for (String g : genres) {
                if ("Animation".equalsIgnoreCase(g)) { anim = true; break; }
            }
            if (!anim) return false;
            String l = effectiveLang();
            return "Japanese".equalsIgnoreCase(l)
                || (country != null && country.toLowerCase(Locale.ROOT).contains("japan"))
                || "cru".equals(sourceTag);
        }

        Map<String, Object> toClientMap(double matchScore, String badge, String reason) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", !imdbId.isEmpty() ? imdbId : (!id.isEmpty() ? id : ("tmdb:" + tmdbId)));
            if (!imdbId.isEmpty()) m.put("imdb_id", imdbId);
            if (!tmdbId.isEmpty()) m.put("moviedb_id", tmdbId);
            m.put("type", "series".equalsIgnoreCase(type) ? "series" : "movie");
            m.put("name", name);
            if (!releaseInfo.isEmpty()) m.put("releaseInfo", releaseInfo);
            else if (year > 0) m.put("releaseInfo", String.valueOf(year));
            if (!released.isEmpty()) m.put("released", released);
            if (!runtime.isEmpty()) m.put("runtime", runtime);
            if (imdbRating > 0) m.put("imdbRating", String.format(Locale.US, "%.1f", imdbRating));
            if (!lang.isEmpty()) m.put("lang", lang);
            if (!country.isEmpty()) m.put("country", country);
            if (!genres.isEmpty()) m.put("genre", new ArrayList<>(genres));
            if (!directors.isEmpty()) m.put("director", new ArrayList<>(directors));
            if (!cast.isEmpty()) m.put("cast", new ArrayList<>(cast.subList(0, Math.min(4, cast.size()))));
            if (!description.isEmpty()) m.put("description", description);
            if (!poster.isEmpty()) m.put("poster", poster);
            if (!background.isEmpty()) m.put("background", background);
            if (matchScore > 0) m.put("_match", (int) Math.round(clamp(matchScore, 0.0, 1.0) * 100.0));
            if (badge != null && !badge.isEmpty()) m.put("_badge", badge);
            if (reason != null && !reason.isEmpty()) m.put("_reason", reason);
            return m;
        }
    }

    static final class UserSignal {
        final String key;
        final String imdbId;
        final String tmdbId;
        final String type;
        final double label; // [-1.0, +1.0]
        final double weight;
        final long timestampMs;
        final String source; // watch, complete, save, detail, dismiss, bounce
        final MediaItem snapshot; // optional metadata for items outside catalog

        UserSignal(String key, String imdbId, String tmdbId, String type,
                   double label, double weight, long timestampMs, String source, MediaItem snapshot) {
            this.key = key != null ? key : "";
            this.imdbId = imdbId != null ? imdbId : "";
            this.tmdbId = tmdbId != null ? tmdbId : "";
            this.type = "series".equalsIgnoreCase(type) ? "series" : "movie";
            this.label = clamp(label, -1.0, 1.0);
            this.weight = Math.max(0.05, weight);
            this.timestampMs = timestampMs;
            this.source = source != null ? source : "";
            this.snapshot = snapshot;
        }

        String canonicalKey() {
            if (!imdbId.isEmpty()) return type + ":" + imdbId;
            if (!tmdbId.isEmpty()) return type + ":tmdb:" + tmdbId;
            if (key.startsWith("movie:") || key.startsWith("series:")) return key;
            return type + ":" + key;
        }
    }

    static final class ScoredItem {
        final MediaItem item;
        final double totalScore;
        final double modelProb;
        final double cosineSim;
        final double bayesianQ;
        final double freshness;
        final int matchPercent;
        final String reason;
        final String badge;

        ScoredItem(MediaItem item, double totalScore, double modelProb, double cosineSim,
                   double bayesianQ, double freshness, int matchPercent, String reason, String badge) {
            this.item = item;
            this.totalScore = totalScore;
            this.modelProb = modelProb;
            this.cosineSim = cosineSim;
            this.bayesianQ = bayesianQ;
            this.freshness = freshness;
            this.matchPercent = matchPercent;
            this.reason = reason;
            this.badge = badge;
        }
    }

    static final class Rail {
        final String id;
        final String title;
        final String subtitle;
        final String mediaType;
        final List<ScoredItem> items;

        Rail(String id, String title, String subtitle, String mediaType, List<ScoredItem> items) {
            this.id = id;
            this.title = title;
            this.subtitle = subtitle;
            this.mediaType = mediaType;
            this.items = items;
        }
    }

    static final class SimilarSections {
        final List<ScoredItem> similar;
        final List<ScoredItem> explore;
        final String exploreTitle;

        SimilarSections(List<ScoredItem> similar, List<ScoredItem> explore, String exploreTitle) {
            this.similar = similar != null ? similar : Collections.emptyList();
            this.explore = explore != null ? explore : Collections.emptyList();
            this.exploreTitle = exploreTitle != null ? exploreTitle : "";
        }

        Map<String, Object> toJsonMap() {
            Map<String, Object> root = new LinkedHashMap<>();
            List<Object> simList = new ArrayList<>(similar.size());
            for (ScoredItem si : similar) {
                simList.add(si.item.toClientMap(si.matchPercent / 100.0, si.badge, si.reason));
            }
            List<Object> expList = new ArrayList<>(explore.size());
            for (ScoredItem si : explore) {
                expList.add(si.item.toClientMap(si.matchPercent / 100.0, si.badge, si.reason));
            }
            root.put("similar", simList);
            root.put("explore", expList);
            root.put("exploreTitle", exploreTitle);
            return root;
        }
    }

    /** Compact sorted integer-indexed L2-normalized sparse vector for L1-cache dot products (no HashMap/Double boxing). */
    static final class SparseVec {
        static final SparseVec EMPTY = new SparseVec(new int[0], new float[0]);
        final int[] idx;
        final float[] val;
        SparseVec(int[] idx, float[] val) {
            this.idx = idx;
            this.val = val;
        }
        boolean isEmpty() { return idx.length == 0; }
    }

    static final class TrainedModel {
        final Map<String, Double> weights;      // L2-regularized SGD logistic regression weights
        final double bias;
        final Map<String, Double> tasteCentroid; // L2-normalized weighted user taste vector
        final Map<String, Double> langAffinity;  // learned language distribution [0..1]
        final Map<String, Double> genreAffinity; // learned genre distribution
        final Map<String, Double> peopleAffinity; // learned director/cast affinity
        final Map<String, Double> idf;
        final double personalizationAlpha;       // [0..1] confidence from interaction count
        final int positiveCount;
        final int negativeCount;
        final Set<String> dismissedKeys;
        final Set<String> completedKeys;
        final Set<String> activeWatchKeys;
        final List<MediaItem> topPositiveSeeds;
        final List<MediaItem> searchSeeds;
        final String preferredLanguage;
        final Map<String, Map<String, Double>> featureCache;
        final Map<String, Integer> vocab;
        final double[] weightsDense;
        final double[] centroidDense;
        final Map<String, SparseVec> sparseCache;

        TrainedModel(Map<String, Double> weights, double bias, Map<String, Double> tasteCentroid,
                     Map<String, Double> langAffinity, Map<String, Double> genreAffinity,
                     Map<String, Double> peopleAffinity, Map<String, Double> idf,
                     double personalizationAlpha, int positiveCount, int negativeCount,
                     Set<String> dismissedKeys, Set<String> completedKeys, Set<String> activeWatchKeys,
                     List<MediaItem> topPositiveSeeds, String preferredLanguage) {
            this(weights, bias, tasteCentroid, langAffinity, genreAffinity, peopleAffinity, idf,
                personalizationAlpha, positiveCount, negativeCount, dismissedKeys, completedKeys,
                activeWatchKeys, topPositiveSeeds, preferredLanguage, new HashMap<>(),
                null, null, null, null);
        }

        TrainedModel(Map<String, Double> weights, double bias, Map<String, Double> tasteCentroid,
                     Map<String, Double> langAffinity, Map<String, Double> genreAffinity,
                     Map<String, Double> peopleAffinity, Map<String, Double> idf,
                     double personalizationAlpha, int positiveCount, int negativeCount,
                     Set<String> dismissedKeys, Set<String> completedKeys, Set<String> activeWatchKeys,
                     List<MediaItem> topPositiveSeeds, String preferredLanguage,
                     Map<String, Map<String, Double>> featureCache,
                     Map<String, Integer> vocab, double[] weightsDense, double[] centroidDense,
                     Map<String, SparseVec> sparseCache) {
            this(weights, bias, tasteCentroid, langAffinity, genreAffinity, peopleAffinity, idf,
                personalizationAlpha, positiveCount, negativeCount, dismissedKeys, completedKeys,
                activeWatchKeys, topPositiveSeeds, Collections.emptyList(), preferredLanguage,
                featureCache, vocab, weightsDense, centroidDense, sparseCache);
        }

        TrainedModel(Map<String, Double> weights, double bias, Map<String, Double> tasteCentroid,
                     Map<String, Double> langAffinity, Map<String, Double> genreAffinity,
                     Map<String, Double> peopleAffinity, Map<String, Double> idf,
                     double personalizationAlpha, int positiveCount, int negativeCount,
                     Set<String> dismissedKeys, Set<String> completedKeys, Set<String> activeWatchKeys,
                     List<MediaItem> topPositiveSeeds, List<MediaItem> searchSeeds, String preferredLanguage,
                     Map<String, Map<String, Double>> featureCache,
                     Map<String, Integer> vocab, double[] weightsDense, double[] centroidDense,
                     Map<String, SparseVec> sparseCache) {
            this.weights = weights;
            this.bias = bias;
            this.tasteCentroid = tasteCentroid;
            this.langAffinity = langAffinity;
            this.genreAffinity = genreAffinity;
            this.peopleAffinity = peopleAffinity;
            this.idf = idf;
            this.personalizationAlpha = personalizationAlpha;
            this.positiveCount = positiveCount;
            this.negativeCount = negativeCount;
            this.dismissedKeys = dismissedKeys;
            this.completedKeys = completedKeys;
            this.activeWatchKeys = activeWatchKeys;
            this.topPositiveSeeds = topPositiveSeeds;
            this.searchSeeds = searchSeeds != null ? searchSeeds : Collections.emptyList();
            this.preferredLanguage = preferredLanguage;
            this.featureCache = featureCache != null ? featureCache : new HashMap<>();
            this.vocab = vocab;
            this.weightsDense = weightsDense;
            this.centroidDense = centroidDense;
            this.sparseCache = sparseCache != null ? sparseCache : new HashMap<>();
        }

        Map<String, Double> featuresFor(MediaItem m, int currentYear) {
            if (m == null) return Collections.emptyMap();
            String k = m.canonicalKey();
            synchronized (featureCache) {
                Map<String, Double> cached = featureCache.get(k);
                if (cached != null) return cached;
            }
            Map<String, Double> computed = extractFeatures(m, idf, currentYear, m.synopsisTokens());
            synchronized (featureCache) {
                featureCache.put(k, computed);
            }
            return computed;
        }

        SparseVec sparseFor(MediaItem m, int currentYear) {
            if (m == null || vocab == null) return SparseVec.EMPTY;
            String k = m.canonicalKey();
            SparseVec cached = sparseCache.get(k);
            if (cached != null) return cached;
            Map<String, Double> f = featuresFor(m, currentYear);
            SparseVec sv = encodeSparse(f, vocab, false);
            synchronized (sparseCache) {
                sparseCache.put(k, sv);
            }
            return sv;
        }

        double predictProbability(Map<String, Double> features) {
            double z = bias;
            for (Map.Entry<String, Double> e : features.entrySet()) {
                Double w = weights.get(e.getKey());
                if (w != null) z += w * e.getValue();
            }
            return sigmoid(z);
        }

        double predictProbability(SparseVec sv) {
            if (weightsDense == null || sv == null || sv.idx.length == 0) return sigmoid(bias);
            double z = bias + dotDense(weightsDense, sv);
            return sigmoid(z);
        }

        List<String> topLanguages(int limit) {
            return topKeys(langAffinity, limit);
        }

        List<String> topGenres(int limit) {
            return topKeys(genreAffinity, limit);
        }

        List<String> topPeople(int limit) {
            return topKeys(peopleAffinity, limit);
        }
    }

    static final class HomeFeed {
        final ScoredItem hero;
        final List<Rail> rails;
        final List<String> languageOrder;
        final TrainedModel model;
        final int rawCandidates;
        final int filteredOutSlop;
        final long computeMs;

        HomeFeed(ScoredItem hero, List<Rail> rails, List<String> languageOrder,
                 TrainedModel model, int rawCandidates, int filteredOutSlop, long computeMs) {
            this.hero = hero;
            this.rails = rails;
            this.languageOrder = languageOrder;
            this.model = model;
            this.rawCandidates = rawCandidates;
            this.filteredOutSlop = filteredOutSlop;
            this.computeMs = computeMs;
        }

        Map<String, Object> toJsonMap() {
            Map<String, Object> out = new LinkedHashMap<>();
            if (hero != null) {
                out.put("hero", hero.item.toClientMap(hero.matchPercent / 100.0, hero.badge, hero.reason));
            }
            List<Map<String, Object>> railList = new ArrayList<>();
            for (Rail r : rails) {
                Map<String, Object> rm = new LinkedHashMap<>();
                rm.put("id", r.id);
                rm.put("title", r.title);
                rm.put("subtitle", r.subtitle);
                rm.put("type", r.mediaType);
                List<Map<String, Object>> items = new ArrayList<>();
                for (ScoredItem si : r.items) {
                    items.add(si.item.toClientMap(si.matchPercent / 100.0, si.badge, si.reason));
                }
                rm.put("items", items);
                railList.add(rm);
            }
            out.put("rails", railList);
            out.put("languageOrder", languageOrder);

            Map<String, Object> profile = new LinkedHashMap<>();
            profile.put("alpha", Math.round(model.personalizationAlpha * 100.0) / 100.0);
            profile.put("positives", model.positiveCount);
            profile.put("negatives", model.negativeCount);
            profile.put("topLanguages", model.topLanguages(4));
            profile.put("topGenres", model.topGenres(5));
            profile.put("topPeople", model.topPeople(4));
            profile.put("candidates", rawCandidates);
            profile.put("slopRejected", filteredOutSlop);
            profile.put("computeMs", computeMs);
            out.put("profile", profile);
            return out;
        }
    }

    // ==================== Parsing & Normalization ====================

    static MediaItem fromMap(Map<String, Object> raw, String defaultType, String sourceTag) {
        if (raw == null) return null;
        String name = MiniJson.str(raw, "name").trim();
        if (name.isEmpty()) name = MiniJson.str(raw, "title").trim();
        String rawId = MiniJson.str(raw, "id").trim();
        String imdb = MediaIdentity.cleanImdb(MiniJson.str(raw, "imdb_id"));
        if (imdb.isEmpty()) imdb = MediaIdentity.cleanImdb(rawId);
        String tmdb = MediaIdentity.cleanTmdb(MiniJson.str(raw, "moviedb_id"));
        if (tmdb.isEmpty() && rawId.startsWith("tmdb:")) tmdb = MediaIdentity.cleanTmdb(rawId.substring(5));
        if (name.isEmpty() || (rawId.isEmpty() && imdb.isEmpty() && tmdb.isEmpty())) return null;

        MediaItem m = new MediaItem();
        m.id = !rawId.isEmpty() ? rawId : (!imdb.isEmpty() ? imdb : ("tmdb:" + tmdb));
        m.imdbId = imdb;
        m.tmdbId = tmdb;
        String t = MiniJson.str(raw, "type").trim();
        m.type = "series".equalsIgnoreCase(t) || ("series".equalsIgnoreCase(defaultType) && t.isEmpty())
            ? "series" : "movie";
        m.name = name;

        String relInfo = MiniJson.str(raw, "releaseInfo").trim();
        if (relInfo.isEmpty()) relInfo = MiniJson.str(raw, "year").trim();
        m.releaseInfo = relInfo;
        m.released = MiniJson.str(raw, "released").trim();
        m.releasedEpochMs = parseReleasedEpochMs(m.released);
        m.year = extractYear(relInfo, m.released);

        m.runtime = MiniJson.str(raw, "runtime").trim();
        m.runtimeMin = parseRuntimeMinutes(m.runtime);
        m.imdbRating = parseRating(raw.get("imdbRating"));

        String explicitLang = MiniJson.str(raw, "lang").trim();
        if (explicitLang.isEmpty()) {
            String l2 = MiniJson.str(raw, "language").trim();
            if (!l2.isEmpty()) explicitLang = l2.split("[,/]")[0].trim();
        }
        String canonLang = StreamSniffer.canonicalLanguage(explicitLang);
        if (canonLang != null) m.lang = canonLang;

        m.country = MiniJson.str(raw, "country").trim();
        if (m.lang.isEmpty()) m.inferredLang = inferLanguageFromCountry(m.country, sourceTag);

        m.genres = parseGenres(raw);
        m.directors = parseStringList(raw.get("director"), 3);
        m.cast = parseStringList(raw.get("cast"), 6);
        m.description = MiniJson.str(raw, "description").trim();
        m.poster = MiniJson.str(raw, "poster").trim();
        m.background = MiniJson.str(raw, "background").trim();

        m.popularity = MiniJson.numDouble(raw, "popularity", 0.0);
        Map<String, Object> pops = MiniJson.asObject(raw.get("popularities"));
        if (pops != null) {
            m.trakt = MiniJson.numDouble(pops, "trakt", 0.0);
            m.moviedbPop = MiniJson.numDouble(pops, "moviedb", 0.0);
            if (m.popularity <= 0) m.popularity = MiniJson.numDouble(pops, "stremio", 0.0);
        }
        m.sitelinks = MiniJson.numInt(raw, "sitelinks", 0);
        m.sourceTag = sourceTag != null ? sourceTag : "";
        m.curated = "local".equals(m.sourceTag);
        return m;
    }

    static void mergeInto(MediaItem target, MediaItem incoming) {
        if (target == null || incoming == null) return;
        if (target.imdbId.isEmpty() && !incoming.imdbId.isEmpty()) target.imdbId = incoming.imdbId;
        if (target.tmdbId.isEmpty() && !incoming.tmdbId.isEmpty()) target.tmdbId = incoming.tmdbId;
        if (target.lang.isEmpty() && !incoming.lang.isEmpty()) target.lang = incoming.lang;
        if (target.inferredLang.isEmpty() && !incoming.inferredLang.isEmpty()) target.inferredLang = incoming.inferredLang;
        if (target.country.isEmpty() && !incoming.country.isEmpty()) target.country = incoming.country;
        if (target.released.isEmpty() && !incoming.released.isEmpty()) {
            target.released = incoming.released;
            target.releasedEpochMs = incoming.releasedEpochMs;
        }
        if (target.year <= 0 && incoming.year > 0) {
            target.year = incoming.year;
            if (target.releaseInfo.isEmpty()) target.releaseInfo = incoming.releaseInfo;
        }
        if (target.runtimeMin <= 0 && incoming.runtimeMin > 0) {
            target.runtimeMin = incoming.runtimeMin;
            target.runtime = incoming.runtime;
        }
        if (target.imdbRating <= 0 && incoming.imdbRating > 0) target.imdbRating = incoming.imdbRating;
        if (target.genres.isEmpty() && !incoming.genres.isEmpty()) target.genres = new ArrayList<>(incoming.genres);
        if (target.directors.isEmpty() && !incoming.directors.isEmpty()) target.directors = new ArrayList<>(incoming.directors);
        if (target.cast.isEmpty() && !incoming.cast.isEmpty()) target.cast = new ArrayList<>(incoming.cast);
        if (target.description.length() < incoming.description.length()) {
            target.description = incoming.description;
            target.cachedTokens = incoming.cachedTokens;
        }
        if (target.poster.isEmpty() && !incoming.poster.isEmpty()) target.poster = incoming.poster;
        if (target.background.isEmpty() && !incoming.background.isEmpty()) target.background = incoming.background;
        target.popularity = Math.max(target.popularity, incoming.popularity);
        target.trakt = Math.max(target.trakt, incoming.trakt);
        target.moviedbPop = Math.max(target.moviedbPop, incoming.moviedbPop);
        target.sitelinks = Math.max(target.sitelinks, incoming.sitelinks);
        target.curated = target.curated || incoming.curated;
    }

    static String canonicalGenre(String raw) {
        if (raw == null) return "";
        String g = raw.trim();
        if (g.isEmpty()) return "";
        String lo = g.toLowerCase(Locale.ROOT);
        if (lo.equals("science fiction") || lo.equals("sci-fi") || lo.equals("scifi")) return "Sci-Fi";
        if (lo.equals("action & adventure")) return "Action";
        if (lo.equals("sci-fi & fantasy")) return "Fantasy";
        if (lo.equals("war & politics")) return "War";
        if (lo.equals("musical")) return "Music";
        if (lo.equals("kids")) return "Family";
        if (lo.equals("biography")) return "Biography";
        return Character.toUpperCase(g.charAt(0)) + g.substring(1);
    }

    private static List<String> parseGenres(Map<String, Object> raw) {
        Set<String> set = new LinkedHashSet<>();
        for (String key : new String[]{"genre", "genres"}) {
            for (String s : parseStringList(raw.get(key), 6)) {
                String cg = canonicalGenre(s);
                if (!cg.isEmpty()) set.add(cg);
            }
        }
        return new ArrayList<>(set);
    }

    private static List<String> parseStringList(Object obj, int max) {
        List<String> out = new ArrayList<>();
        if (obj instanceof List<?>) {
            for (Object item : (List<?>) obj) {
                if (out.size() >= max) break;
                if (item != null) {
                    String s = String.valueOf(item).trim();
                    if (!s.isEmpty() && !out.contains(s)) out.add(s);
                }
            }
        } else if (obj instanceof String) {
            for (String part : ((String) obj).split(",")) {
                if (out.size() >= max) break;
                String s = part.trim();
                if (!s.isEmpty() && !out.contains(s)) out.add(s);
            }
        }
        return out;
    }

    static long parseReleasedEpochMs(String iso) {
        if (iso == null) return 0L;
        int len = iso.length();
        int start = 0;
        while (start < len && iso.charAt(start) <= ' ') start++;
        if (len - start < 10) return 0L;
        if (iso.charAt(start + 4) == '-' && iso.charAt(start + 7) == '-') {
            int y = parseDigits4(iso, start);
            int m = parseDigits2(iso, start + 5);
            int d = parseDigits2(iso, start + 8);
            if (y >= 1900 && y <= 2199 && m >= 1 && m <= 12 && d >= 1 && d <= 31) {
                long days = daysFromCivil(y, m, d);
                return days * DAY_MS;
            }
        }
        try {
            String s = iso.trim();
            if (s.length() > 10 && s.contains("T")) {
                return Instant.parse(s).toEpochMilli();
            }
            LocalDate d = LocalDate.parse(s.substring(0, 10));
            return d.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
        } catch (Exception ignored) {
            return 0L;
        }
    }

    private static int parseDigits4(String s, int o) {
        int a = s.charAt(o) - '0', b = s.charAt(o + 1) - '0', c = s.charAt(o + 2) - '0', d = s.charAt(o + 3) - '0';
        if ((a | b | c | d) < 0 || a > 9 || b > 9 || c > 9 || d > 9) return -1;
        return a * 1000 + b * 100 + c * 10 + d;
    }

    private static int parseDigits2(String s, int o) {
        int a = s.charAt(o) - '0', b = s.charAt(o + 1) - '0';
        if ((a | b) < 0 || a > 9 || b > 9) return -1;
        return a * 10 + b;
    }

    // Howard Hinnant's exact zero-allocation proleptic Gregorian days-since-1970-01-01
    private static long daysFromCivil(int y, int m, int d) {
        int yr = y - (m <= 2 ? 1 : 0);
        long era = (yr >= 0 ? yr : yr - 399) / 400;
        long yoe = yr - era * 400;
        long doy = (153L * (m + (m > 2 ? -3 : 9)) + 2L) / 5L + d - 1L;
        long doe = yoe * 365L + yoe / 4L - yoe / 100L + doy;
        return era * 146097L + doe - 719468L;
    }

    static int extractYear(String releaseInfo, String released) {
        for (String s : new String[]{releaseInfo, released}) {
            if (s == null || s.length() < 4) continue;
            for (int i = 0; i <= s.length() - 4; i++) {
                char c0 = s.charAt(i), c1 = s.charAt(i + 1), c2 = s.charAt(i + 2), c3 = s.charAt(i + 3);
                if ((c0 == '1' || c0 == '2') && Character.isDigit(c1) && Character.isDigit(c2) && Character.isDigit(c3)) {
                    int y = (c0 - '0') * 1000 + (c1 - '0') * 100 + (c2 - '0') * 10 + (c3 - '0');
                    if (y >= 1920 && y <= 2099) return y;
                }
            }
        }
        return 0;
    }

    private static int parseRuntimeMinutes(String rt) {
        return MediaIdentity.parseRuntimeMinutes(rt);
    }

    private static double parseRating(Object obj) {
        if (obj instanceof Number) {
            double v = ((Number) obj).doubleValue();
            return (v > 0 && v <= 10.0) ? v : 0.0;
        }
        if (obj instanceof String) {
            String s = ((String) obj).trim();
            if (s.isEmpty() || "N/A".equalsIgnoreCase(s)) return 0.0;
            try {
                double v = Double.parseDouble(s);
                return (v > 0 && v <= 10.0) ? v : 0.0;
            } catch (NumberFormatException ignored) {}
        }
        return 0.0;
    }

    private static String inferLanguageFromCountry(String country, String sourceTag) {
        if ("cru".equals(sourceTag)) return "Japanese";
        if (country == null || country.isEmpty()) return "";
        String primary = country.split(",")[0].trim().toLowerCase(Locale.ROOT);
        if (primary.contains("india")) return ""; // multi-lingual -> handled via cluster:indian
        if (primary.contains("south korea") || primary.contains("korea")) return "Korean";
        if (primary.contains("japan")) return "Japanese";
        if (primary.equals("spain") || primary.equals("mexico") || primary.equals("argentina")) return "Spanish";
        if (primary.equals("france")) return "French";
        if (primary.equals("germany")) return "German";
        if (primary.contains("united states") || primary.equals("usa") || primary.contains("united kingdom")
            || primary.equals("uk") || primary.equals("canada") || primary.equals("australia")
            || primary.contains("new zealand")) {
            return "English";
        }
        return "";
    }

    // ==================== Stage 1: Strict Anti-Slop Quality Gate ====================

    static double notorietyScore(MediaItem m) {
        if (m == null) return 0.0;
        double v = m.trakt + 2.2 * m.moviedbPop + 6.0 * m.sitelinks + 20.0 * m.popularity;
        if (m.curated) v = Math.max(v, 180.0);
        return v;
    }

    static double bayesianQuality(MediaItem m) {
        if (m == null) return BAYES_PRIOR_MEAN;
        double v = notorietyScore(m);
        double raw = m.imdbRating > 0 ? m.imdbRating : 6.2;
        return (v * raw + BAYES_PRIOR_STRENGTH * BAYES_PRIOR_MEAN) / (v + BAYES_PRIOR_STRENGTH);
    }

    static boolean passesAntiSlop(MediaItem m, long nowMs, boolean strictNewRelease) {
        if (m == null || m.name.isEmpty() || m.poster.isEmpty()) return false;
        if (m.imdbId.isEmpty() && m.tmdbId.isEmpty() && m.id.isEmpty()) return false;

        int currentYear = yearOf(nowMs);

        // 1. Hard reject future / unreleased movies (e.g. Avengers: Doomsday before premiere)
        if (m.releasedEpochMs > 0 && m.releasedEpochMs > nowMs) return false;
        if (m.year > currentYear) return false;

        // 2. Reject brand-new unrated/cam-only placeholders (< 7 days old with no verified rating)
        double notor = notorietyScore(m);
        if (m.releasedEpochMs > 0 && (nowMs - m.releasedEpochMs) < 7L * DAY_MS
                && m.imdbRating <= 0 && notor < 35.0) {
            return false;
        }

        // 3. Hard slop rating floor
        if (strictNewRelease) {
            // New & acclaimed rail: strictly requires verified quality >= 6.4 and recent release
            if (m.year < currentYear - 2) return false;
            if (m.imdbRating < MIN_NEW_RELEASE_FLOOR) return false;
            // Reject future-less/date-missing current-year entries with zero notoriety
            if (m.releasedEpochMs <= 0 && notor < 15.0 && !m.curated) return false;
        } else {
            if (m.imdbRating > 0 && m.imdbRating < MIN_QUALITY_FLOOR) return false;
            if (m.imdbRating <= 0 && !m.curated) {
                // Unrated items only survive if genuinely notable, already released >= 14 days ago, and populated
                boolean oldEnough = m.releasedEpochMs > 0 && (nowMs - m.releasedEpochMs) >= 14L * DAY_MS;
                if (!(oldEnough && notor >= 55.0 && !m.cast.isEmpty() && !m.genres.isEmpty())) {
                    return false;
                }
            }
        }

        // 4. Runtime sanity for feature films (drops short clips, trailers, promo specials)
        if ("movie".equals(m.type) && m.runtimeMin > 0 && m.runtimeMin < 55) {
            boolean okShort = m.genres.contains("Documentary") || m.genres.contains("Animation") || m.curated;
            if (!okShort) return false;
        }

        return true;
    }

    // ==================== Stage 2: Multi-Modal Sparse Feature Representation ====================

    static Map<String, Double> computeIdf(List<MediaItem> pool) {
        return computeIdfWithTokens(pool, null);
    }

    private static Map<String, Double> computeIdfWithTokens(
            List<MediaItem> pool, Map<String, Set<String>> tokenCacheOut) {
        Map<String, Integer> df = new HashMap<>(pool.size() * 2);
        int n = Math.max(1, pool.size());
        for (MediaItem m : pool) {
            Set<String> seen = m.synopsisTokens();
            if (tokenCacheOut != null && !seen.isEmpty()) {
                tokenCacheOut.put(m.canonicalKey(), seen);
            }
            for (String tok : seen) {
                Integer prev = df.get(tok);
                df.put(tok, prev == null ? 1 : prev + 1);
            }
        }
        Map<String, Double> idf = new HashMap<>(df.size());
        int maxDf = Math.max(3, (int) (n * 0.45));
        for (Map.Entry<String, Integer> e : df.entrySet()) {
            int docFreq = e.getValue();
            if (docFreq >= 2 && docFreq <= maxDf) {
                idf.put(e.getKey(), Math.log((n + 1.0) / (docFreq + 1.0)) + 1.0);
            }
        }
        return idf;
    }

    static Map<String, Double> extractFeatures(MediaItem m, Map<String, Double> idf, int currentYear) {
        return extractFeatures(m, idf, currentYear, null);
    }

    private static Map<String, Double> extractFeatures(
            MediaItem m, Map<String, Double> idf, int currentYear, Set<String> precomputedTokens) {
        Map<String, Double> f = new HashMap<>(40);
        if (m == null) return f;

        // 1. Media type
        f.put("type:" + ("series".equals(m.type) ? "series" : "movie"), 0.80);
        if (m.isAnime()) f.put("type:anime", 1.10);

        // 2. Genres + genre cross-pairs (captures combinations like Action+Drama vs Sci-Fi+Horror)
        List<String> gs = new ArrayList<>(m.genres.size());
        for (String g : m.genres) {
            String lo = g.toLowerCase(Locale.ROOT);
            gs.add(lo);
            f.put("g:" + lo, 1.15);
        }
        Collections.sort(gs);
        for (int i = 0; i < gs.size() && i < 4; i++) {
            for (int j = i + 1; j < gs.size() && j < 4; j++) {
                f.put("gp:" + gs.get(i) + "+" + gs.get(j), 0.65);
            }
        }

        // 3. Language + cinema tradition clusters
        String effLang = m.effectiveLang();
        if (!effLang.isEmpty()) {
            double lw = !m.lang.isEmpty() ? 1.65 : 1.15;
            f.put("lang:" + effLang.toLowerCase(Locale.ROOT), lw);
            if (SOUTH_INDIAN.contains(effLang)) f.put("cluster:south_indian", 0.75);
            if (INDIAN.contains(effLang)) f.put("cluster:indian", 0.70);
            if (EAST_ASIAN.contains(effLang)) f.put("cluster:east_asian", 0.65);
            if (WESTERN.contains(effLang)) f.put("cluster:western", 0.50);
        } else if (m.country != null && m.country.toLowerCase(Locale.ROOT).contains("india")) {
            f.put("cluster:indian", 0.85);
            f.put("cluster:south_indian", 0.35);
        }

        // 4. Directors & Lead Cast (strong personal taste graph!)
        for (int i = 0; i < m.directors.size() && i < 2; i++) {
            String key = normEntity(m.directors.get(i));
            if (!key.isEmpty()) f.put("dir:" + key, 1.45);
        }
        for (int i = 0; i < m.cast.size() && i < 4; i++) {
            String key = normEntity(m.cast.get(i));
            if (!key.isEmpty()) f.put("cast:" + key, i < 2 ? 1.10 : 0.85);
        }

        // 5. Release era bucket
        if (m.year > 0) {
            if (m.year >= currentYear - 1) f.put("era:fresh", 0.55);
            else if (m.year >= currentYear - 4) f.put("era:recent", 0.50);
            else if (m.year >= 2015) f.put("era:modern", 0.45);
            else f.put("era:classic", 0.50);
        }

        // 6. Runtime pacing profile
        if ("movie".equals(m.type) && m.runtimeMin > 0) {
            if (m.runtimeMin < 105) f.put("pace:tight", 0.40);
            else if (m.runtimeMin <= 145) f.put("pace:standard", 0.35);
            else f.put("pace:epic", 0.45);
        }

        // 7. Quality tier feature (lets logistic regression learn user's critical-acclaim sensitivity)
        double bq = bayesianQuality(m);
        if (bq >= 8.0) f.put("q:masterpiece", 0.55);
        else if (bq >= 7.3) f.put("q:acclaimed", 0.35);

        // 8. Synopsis TF-IDF content tokens (thematic similarity: heist, revenge, mythology, undercover...)
        if (idf != null && !idf.isEmpty() && !m.description.isEmpty()) {
            Set<String> toks = precomputedTokens != null ? precomputedTokens : extractSynopsisTokens(m.description);
            if (!toks.isEmpty()) {
                List<Map.Entry<String, Double>> scored = new ArrayList<>(Math.min(16, toks.size()));
                for (String tok : toks) {
                    Double w = idf.get(tok);
                    if (w != null) scored.add(new AbstractMapEntry(tok, w));
                }
                if (scored.size() > 1) {
                    scored.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));
                }
                for (int i = 0; i < scored.size() && i < 8; i++) {
                    f.put("kw:" + scored.get(i).getKey(), 0.22 * scored.get(i).getValue());
                }
            }
        }

        return l2NormalizeInPlace(f);
    }

    private static Set<String> extractSynopsisTokens(String text) {
        Set<String> out = new LinkedHashSet<>();
        if (text == null || text.isEmpty()) return out;
        StringBuilder tok = new StringBuilder();
        for (int i = 0; i <= text.length(); i++) {
            char c = i < text.length() ? text.charAt(i) : ' ';
            if (Character.isLetter(c)) {
                tok.append(Character.toLowerCase(c));
            } else if (tok.length() > 0) {
                String w = tok.toString();
                tok.setLength(0);
                if (w.length() >= 4 && !STOPWORDS.contains(w)) {
                    // Light suffix normalization
                    if (w.length() > 6 && w.endsWith("ing")) w = w.substring(0, w.length() - 3);
                    else if (w.length() > 5 && w.endsWith("ies")) w = w.substring(0, w.length() - 3) + "y";
                    else if (w.length() > 5 && w.endsWith("ed")) w = w.substring(0, w.length() - 2);
                    else if (w.length() > 4 && w.endsWith("s") && !w.endsWith("ss")) w = w.substring(0, w.length() - 1);
                    if (w.length() >= 4 && !STOPWORDS.contains(w)) out.add(w);
                }
            }
        }
        return out;
    }

    // ==================== Stage 3: On-Device Hybrid ML Model Training ====================

    /** Signal-independent precomputed index of a candidate pool (reused across signal updates & detail views). */
    static final class PoolIndex {
        final int currentYear;
        final int slopRejected;
        final List<MediaItem> allDedup;
        final List<MediaItem> cleanPool;
        final Map<String, Double> idf;
        final Map<String, Map<String, Double>> featureCache;
        final Map<String, Integer> vocab;
        final Map<String, SparseVec> sparseCache;
        final Map<String, MediaItem> byCanon;
        final Map<String, MediaItem> byImdb;
        final Map<String, MediaItem> byTmdb;
        final Map<String, MediaItem> byRawId;
        final Map<String, MediaItem> byTypeAndTitle;

        PoolIndex(int currentYear, int slopRejected, List<MediaItem> allDedup, List<MediaItem> cleanPool,
                  Map<String, Double> idf, Map<String, Map<String, Double>> featureCache,
                  Map<String, Integer> vocab, Map<String, SparseVec> sparseCache,
                  Map<String, MediaItem> byCanon, Map<String, MediaItem> byImdb,
                  Map<String, MediaItem> byTmdb, Map<String, MediaItem> byRawId,
                  Map<String, MediaItem> byTypeAndTitle) {
            this.currentYear = currentYear;
            this.slopRejected = slopRejected;
            this.allDedup = allDedup;
            this.cleanPool = cleanPool;
            this.idf = idf;
            this.featureCache = featureCache;
            this.vocab = vocab;
            this.sparseCache = sparseCache;
            this.byCanon = byCanon;
            this.byImdb = byImdb;
            this.byTmdb = byTmdb;
            this.byRawId = byRawId;
            this.byTypeAndTitle = byTypeAndTitle;
        }

        MediaItem find(String type, String imdb, String tmdb, String title) {
            if (imdb != null && !imdb.isEmpty()) {
                MediaItem m = byCanon.get(type + ":" + imdb);
                if (m != null) return m;
                m = byImdb.get(imdb);
                if (m != null && type.equals(m.type)) return m;
            }
            if (tmdb != null && !tmdb.isEmpty()) {
                MediaItem m = byCanon.get(type + ":tmdb:" + tmdb);
                if (m != null) return m;
                m = byTmdb.get(tmdb);
                if (m != null && type.equals(m.type)) return m;
            }
            if (title != null && !title.trim().isEmpty()) {
                return byTypeAndTitle.get(type + ":" + title.trim().toLowerCase(Locale.ROOT));
            }
            return null;
        }
    }

    static PoolIndex indexPool(List<MediaItem> rawPool, long nowMs) {
        int currentYear = yearOf(nowMs);
        Map<String, MediaItem> dedup = new LinkedHashMap<>(rawPool.size() * 2);
        for (MediaItem m : rawPool) {
            if (m == null) continue;
            String k = m.canonicalKey();
            MediaItem existing = dedup.get(k);
            if (existing == null) dedup.put(k, m);
            else mergeInto(existing, m);
        }
        List<MediaItem> allDedup = new ArrayList<>(dedup.values());
        List<MediaItem> cleanPool = new ArrayList<>(allDedup.size());
        int slopRejected = 0;
        for (MediaItem m : allDedup) {
            if (passesAntiSlop(m, nowMs, false)) cleanPool.add(m);
            else slopRejected++;
        }
        return indexCleanPool(allDedup, cleanPool, slopRejected, currentYear);
    }

    private static PoolIndex indexCleanPool(List<MediaItem> allDedup, List<MediaItem> cleanPool,
                                            int slopRejected, int currentYear) {
        int sz = Math.max(16, cleanPool.size());
        Map<String, Set<String>> tokenCache = new HashMap<>(sz * 2);
        Map<String, Double> idf = computeIdfWithTokens(cleanPool, tokenCache);
        Map<String, Map<String, Double>> featureCache = new HashMap<>(sz * 2);
        Map<String, Integer> vocab = new HashMap<>(sz * 4);
        Map<String, SparseVec> sparseCache = new HashMap<>(sz * 2);
        Map<String, MediaItem> byCanon = new HashMap<>(allDedup.size() * 2);
        Map<String, MediaItem> byImdb = new HashMap<>(allDedup.size() * 2);
        Map<String, MediaItem> byTmdb = new HashMap<>(allDedup.size() * 2);
        Map<String, MediaItem> byRawId = new HashMap<>(allDedup.size() * 2);
        Map<String, MediaItem> byTypeAndTitle = new HashMap<>(allDedup.size() * 2);
        for (MediaItem m : allDedup) {
            String ck = m.canonicalKey();
            byCanon.put(ck, m);
            if (!m.imdbId.isEmpty()) byImdb.put(m.imdbId, m);
            if (!m.tmdbId.isEmpty()) byTmdb.put(m.tmdbId, m);
            if (!m.id.isEmpty()) byRawId.put(m.id, m);
            if (m.name != null && !m.name.isEmpty()) {
                byTypeAndTitle.putIfAbsent(m.type + ":" + m.name.trim().toLowerCase(Locale.ROOT), m);
            }
        }
        for (MediaItem m : cleanPool) {
            String ck = m.canonicalKey();
            Map<String, Double> fmap = extractFeatures(m, idf, currentYear, tokenCache.get(ck));
            featureCache.put(ck, fmap);
            sparseCache.put(ck, encodeSparse(fmap, vocab, true));
        }
        return new PoolIndex(currentYear, slopRejected, allDedup, cleanPool, idf,
            featureCache, vocab, sparseCache, byCanon, byImdb, byTmdb, byRawId, byTypeAndTitle);
    }

    static TrainedModel train(List<MediaItem> pool, List<UserSignal> signals,
                              String preferredLanguage, long nowMs) {
        return train(indexCleanPool(pool, pool, 0, yearOf(nowMs)), signals, preferredLanguage, nowMs);
    }

    static TrainedModel train(PoolIndex idx, List<UserSignal> signals,
                              String preferredLanguage, long nowMs) {
        int currentYear = idx.currentYear;
        List<MediaItem> pool = idx.cleanPool;
        Map<String, Double> idf = idx.idf;
        Map<String, Map<String, Double>> featureCache = idx.featureCache;
        Map<String, Integer> vocab = idx.vocab;
        Map<String, SparseVec> sparseCache = idx.sparseCache;
        Map<String, MediaItem> byCanon = idx.byCanon;
        Map<String, MediaItem> byImdb = idx.byImdb;
        Map<String, MediaItem> byTmdb = idx.byTmdb;
        Map<String, MediaItem> byRawId = idx.byRawId;

        // Collapse multiple signals for the same item, preferring explicit dismiss / highest-evidence watch
        Map<String, UserSignal> mergedSignals = new LinkedHashMap<>();
        Set<String> dismissed = new HashSet<>();
        Set<String> completed = new HashSet<>();
        Set<String> activeWatch = new HashSet<>();

        for (UserSignal sig : signals) {
            if (sig == null) continue;
            MediaItem resolved = resolveSignalItem(sig, byCanon, byImdb, byTmdb, byRawId);
            String ck = resolved != null ? resolved.canonicalKey() : sig.canonicalKey();
            if ("dismiss".equals(sig.source)) dismissed.add(ck);
            if ("complete".equals(sig.source)) completed.add(ck);
            if ("watch".equals(sig.source) && sig.label > 0.15) activeWatch.add(ck);

            UserSignal prev = mergedSignals.get(ck);
            if (prev == null) {
                mergedSignals.put(ck, sig);
            } else if ("dismiss".equals(sig.source)) {
                mergedSignals.put(ck, sig);
            } else if (!"dismiss".equals(prev.source)) {
                // Keep strongest absolute signal, breaking ties by recency
                double prevStrength = Math.abs(prev.label) * prev.weight;
                double curStrength = Math.abs(sig.label) * sig.weight;
                if (curStrength > prevStrength || (Math.abs(curStrength - prevStrength) < 0.05 && sig.timestampMs > prev.timestampMs)) {
                    mergedSignals.put(ck, sig);
                }
            }
        }

        // Build training examples + exponentially decayed user taste centroid + affinity profiles
        Map<String, Double> centroid = new HashMap<>();
        Map<String, Double> langAff = new HashMap<>();
        Map<String, Double> genreAff = new HashMap<>();
        Map<String, Double> peopleAff = new HashMap<>();

        List<TrainExample> examples = new ArrayList<>();
        List<SeedEntry> positiveSeeds = new ArrayList<>();
        int posCount = 0;
        int negCount = 0;
        double effectiveInteractions = 0.0;
        List<SeedEntry> searchSeedEntries = new ArrayList<>();

        for (Map.Entry<String, UserSignal> e : mergedSignals.entrySet()) {
            UserSignal sig = e.getValue();
            MediaItem item = resolveSignalItem(sig, byCanon, byImdb, byTmdb, byRawId);
            if (item == null) continue;

            double ageDays = sig.timestampMs > 0 ? Math.max(0.0, (nowMs - sig.timestampMs) / (double) DAY_MS) : 7.0;
            double recencyDecay = clamp(Math.exp(-LN2 * ageDays / HALF_LIFE_DAYS), 0.15, 1.0);
            double sampleWeight = sig.weight * recencyDecay;
            String itemKey = item.canonicalKey();
            Map<String, Double> feat = featureCache.get(itemKey);
            SparseVec svec = sparseCache.get(itemKey);
            if (feat == null) {
                feat = extractFeatures(item, idf, currentYear, item.synopsisTokens());
                svec = encodeSparse(feat, vocab, false);
            }
            if (feat.isEmpty()) continue;

            if (sig.label > 0) {
                posCount++;
                effectiveInteractions += sig.label * sampleWeight;
                double targetP = 0.5 + 0.5 * sig.label; // (0.5..1.0]
                examples.add(new TrainExample(svec, targetP, sampleWeight));
                addScaled(centroid, feat, sig.label * sampleWeight);
                positiveSeeds.add(new SeedEntry(item, sig.label * sampleWeight, sig.timestampMs));
                if ("search".equals(sig.source)) {
                    searchSeedEntries.add(new SeedEntry(item, sig.label * sampleWeight, sig.timestampMs));
                }

                String l = item.effectiveLang();
                if (!l.isEmpty()) langAff.put(l, langAff.getOrDefault(l, 0.0) + sig.label * sampleWeight);
                for (String g : item.genres) {
                    genreAff.put(g, genreAff.getOrDefault(g, 0.0) + sig.label * sampleWeight);
                }
                for (String d : item.directors) {
                    peopleAff.put(d, peopleAff.getOrDefault(d, 0.0) + 1.3 * sig.label * sampleWeight);
                }
                for (int i = 0; i < item.cast.size() && i < 3; i++) {
                    String c = item.cast.get(i);
                    peopleAff.put(c, peopleAff.getOrDefault(c, 0.0) + 0.9 * sig.label * sampleWeight);
                }
            } else if (sig.label < 0) {
                negCount++;
                effectiveInteractions += 0.5 * Math.abs(sig.label) * sampleWeight;
                double targetP = Math.max(0.0, 0.5 + 0.5 * sig.label); // [0.0..0.5)
                double negBoost = "dismiss".equals(sig.source) ? 1.45 : 1.0;
                examples.add(new TrainExample(svec, targetP, sampleWeight * negBoost));
                addScaled(centroid, feat, 0.75 * sig.label * sampleWeight * negBoost);
            }
        }

        // Incorporate explicit audio language preference into language affinity & soft prior
        String cleanPref = StreamSniffer.canonicalLanguage(preferredLanguage);
        if (cleanPref != null) {
            langAff.put(cleanPref, langAff.getOrDefault(cleanPref, 0.0) + 1.8);
            String lk = "lang:" + cleanPref.toLowerCase(Locale.ROOT);
            centroid.put(lk, centroid.getOrDefault(lk, 0.0) + 0.65);
            if (SOUTH_INDIAN.contains(cleanPref)) {
                centroid.put("cluster:south_indian", centroid.getOrDefault("cluster:south_indian", 0.0) + 0.25);
            }
            if (INDIAN.contains(cleanPref)) {
                centroid.put("cluster:indian", centroid.getOrDefault("cluster:indian", 0.0) + 0.25);
            }
            effectiveInteractions = Math.max(effectiveInteractions, 0.9);
        }

        Map<String, Double> normCentroid = l2Normalize(centroid);
        for (String ck : normCentroid.keySet()) {
            if (!vocab.containsKey(ck)) vocab.put(ck, vocab.size());
        }
        int vocabSize = vocab.size();
        double[] centroidDense = new double[vocabSize];
        for (Map.Entry<String, Double> ce : normCentroid.entrySet()) {
            Integer id = vocab.get(ce.getKey());
            if (id != null) centroidDense[id] = ce.getValue();
        }

        // Calibrated background negative sampling so SGD logistic regression stays sharply discriminative
        if (posCount > 0 && negCount < posCount * 2) {
            int needed = Math.min(18, Math.max(4, posCount * 2 - negCount));
            List<BgEntry> scoredBg = new ArrayList<>(pool.size());
            for (MediaItem m : pool) {
                String ck = m.canonicalKey();
                if (mergedSignals.containsKey(ck)) continue;
                SparseVec sv = sparseCache.get(ck);
                if (sv == null) continue;
                double sim = dotDense(centroidDense, sv);
                if (sim < 0.16) scoredBg.add(new BgEntry(sv, sim, ck));
            }
            scoredBg.sort((a, b) -> {
                int c = Double.compare(a.sim, b.sim);
                return c != 0 ? c : a.key.compareTo(b.key);
            });
            for (int i = 0; i < scoredBg.size() && i < needed; i++) {
                examples.add(new TrainExample(scoredBg.get(i).feat, 0.12, 0.22));
            }
        }

        // Train on-device L2-regularized Logistic Regression via flat-array SGD (zero HashMap/Double boxing!)
        double[] weightsDense = new double[vocabSize];
        double bias = 0.0;
        if (!examples.isEmpty() && vocabSize > 0) {
            final int epochs = 30;
            final double l2 = 0.08;
            for (int ep = 0; ep < epochs; ep++) {
                double lr = 0.36 / (1.0 + 0.045 * ep);
                double decayFactor = Math.max(0.0, 1.0 - lr * l2);
                for (int j = 0; j < vocabSize; j++) {
                    weightsDense[j] *= decayFactor;
                }
                for (int eIdx = 0; eIdx < examples.size(); eIdx++) {
                    TrainExample ex = examples.get(eIdx);
                    int[] fIdx = ex.features.idx;
                    float[] fVal = ex.features.val;
                    double z = bias;
                    for (int k = 0; k < fIdx.length; k++) {
                        z += weightsDense[fIdx[k]] * fVal[k];
                    }
                    double pred = sigmoid(z);
                    double err = (pred - ex.targetProb) * ex.weight;
                    bias -= lr * 0.45 * err;
                    double step = lr * err;
                    for (int k = 0; k < fIdx.length; k++) {
                        weightsDense[fIdx[k]] -= step * fVal[k];
                    }
                }
            }
        }
        Map<String, Double> weights = new HashMap<>();
        for (Map.Entry<String, Integer> ve : vocab.entrySet()) {
            double wv = weightsDense[ve.getValue()];
            if (Math.abs(wv) > 1e-6) weights.put(ve.getKey(), wv);
        }

        // Normalize language affinity to [0..1]
        normalizeMax(langAff);
        normalizeMax(genreAff);
        normalizeMax(peopleAff);

        // Sort positive seeds by recency-weighted signal strength (for "Because you watched X")
        positiveSeeds.sort((a, b) -> {
            int c = Double.compare(b.score, a.score);
            return c != 0 ? c : Long.compare(b.ts, a.ts);
        });
        List<MediaItem> topSeeds = new ArrayList<>();
        for (SeedEntry se : positiveSeeds) {
            if (se.score >= 0.28) topSeeds.add(se.item);
            if (topSeeds.size() >= 4) break;
        }
        searchSeedEntries.sort((a, b) -> Long.compare(b.ts, a.ts));
        List<MediaItem> recentSearchSeeds = new ArrayList<>();
        for (SeedEntry se : searchSeedEntries) {
            recentSearchSeeds.add(se.item);
            if (recentSearchSeeds.size() >= 3) break;
        }

        double alpha = clamp(effectiveInteractions / 4.2, 0.0, 1.0);
        return new TrainedModel(
            weights, bias, normCentroid, langAff, genreAff, peopleAff, idf,
            alpha, posCount, negCount, dismissed, completed, activeWatch, topSeeds, recentSearchSeeds,
            cleanPref != null ? cleanPref : "Original", featureCache,
            vocab, weightsDense, centroidDense, sparseCache
        );
    }

    // ==================== Stage 4: Hybrid Scoring + MMR Diversity Reranking ====================

    static ScoredItem scoreItem(MediaItem m, TrainedModel model, long nowMs, boolean emphasizeFreshness) {
        int currentYear = yearOf(nowMs);
        double bq = bayesianQuality(m);
        double qNorm = clamp((bq - 5.8) / 3.2, 0.0, 1.0);
        double popNorm = clamp(Math.log1p(notorietyScore(m)) / Math.log1p(650.0), 0.0, 1.0);
        double fresh = freshnessScore(m, nowMs);

        double prob;
        double cos;
        if (model.vocab != null) {
            SparseVec sv = model.sparseFor(m, currentYear);
            prob = model.positiveCount > 0 ? model.predictProbability(sv) : 0.5;
            cos = (model.centroidDense == null || model.tasteCentroid.isEmpty()) ? 0.0
                : clamp((dotDense(model.centroidDense, sv) + 0.15) / 0.85, 0.0, 1.0);
        } else {
            Map<String, Double> feat = model.featuresFor(m, currentYear);
            prob = model.positiveCount > 0 ? model.predictProbability(feat) : 0.5;
            cos = model.tasteCentroid.isEmpty() ? 0.0 : clamp((dot(model.tasteCentroid, feat) + 0.15) / 0.85, 0.0, 1.0);
        }

        double langBoost = computeLanguageBoost(m, model);
        double alpha = model.personalizationAlpha;

        double coldScore = 0.58 * qNorm + 0.24 * popNorm + (emphasizeFreshness ? 0.34 : 0.18) * fresh;
        double warmScore = 0.40 * prob + 0.26 * cos + 0.22 * qNorm
            + (emphasizeFreshness ? 0.24 : 0.08) * fresh + 0.04 * popNorm;
        double total = (1.0 - alpha) * coldScore + alpha * warmScore + langBoost;

        // Slight de-boost for already-completed titles if they ever enter a general rail
        if (model.completedKeys.contains(m.canonicalKey())) total -= 0.45;

        // Compute intuitive Netflix-style match % when personalized
        int matchPct = 0;
        if (alpha >= 0.18) {
            double blended = 0.48 * prob + 0.30 * cos + 0.22 * qNorm + Math.max(0.0, langBoost) * 0.45;
            matchPct = (int) Math.round(clamp(0.55 + 0.44 * blended, 0.55, 0.99) * 100.0);
        }

        String reason = buildReason(m, model, matchPct);
        String badge = buildBadge(m, matchPct, emphasizeFreshness, currentYear);
        return new ScoredItem(m, total, prob, cos, bq, fresh, matchPct, reason, badge);
    }

    static List<ScoredItem> mmrDiversify(List<ScoredItem> ranked, TrainedModel model, int limit,
                                         double lambda, int currentYear) {
        if (ranked.size() <= 1 || limit <= 0) {
            return ranked.size() <= limit ? new ArrayList<>(ranked) : new ArrayList<>(ranked.subList(0, limit));
        }
        int poolCap = Math.min(ranked.size(), Math.max(limit * 4, 48));
        List<ScoredItem> pool = new ArrayList<>(ranked.subList(0, poolCap));
        int n = pool.size();
        boolean useSparse = model != null && model.vocab != null;
        SparseVec[] sparseFeats = useSparse ? new SparseVec[n] : null;
        List<Map<String, Double>> mapFeats = useSparse ? null : new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            if (useSparse) sparseFeats[i] = model.sparseFor(pool.get(i).item, currentYear);
            else mapFeats.add(model.featuresFor(pool.get(i).item, currentYear));
        }

        List<ScoredItem> selected = new ArrayList<>(limit);
        boolean[] used = new boolean[n];
        double[] maxSimSoFar = new double[n]; // Incremental MMR: O(limit * poolCap) instead of O(limit^2 * poolCap)!

        double maxS = pool.get(0).totalScore;
        double minS = pool.get(n - 1).totalScore;
        double span = Math.max(1e-6, maxS - minS);
        double[] normRel = new double[n];
        for (int i = 0; i < n; i++) normRel[i] = (pool.get(i).totalScore - minS) / span;

        for (int step = 0; step < limit && step < n; step++) {
            int bestIdx = -1;
            double bestVal = Double.NEGATIVE_INFINITY;
            for (int i = 0; i < n; i++) {
                if (used[i]) continue;
                double mmr = step == 0 ? normRel[i] : (lambda * normRel[i] - (1.0 - lambda) * maxSimSoFar[i]);
                if (mmr > bestVal) {
                    bestVal = mmr;
                    bestIdx = i;
                }
            }
            if (bestIdx < 0) break;
            used[bestIdx] = true;
            selected.add(pool.get(bestIdx));
            if (step + 1 < limit) {
                if (useSparse) {
                    SparseVec picked = sparseFeats[bestIdx];
                    for (int i = 0; i < n; i++) {
                        if (used[i]) continue;
                        double sim = dotSparse(sparseFeats[i], picked);
                        if (sim > maxSimSoFar[i]) maxSimSoFar[i] = sim;
                    }
                } else {
                    Map<String, Double> picked = mapFeats.get(bestIdx);
                    for (int i = 0; i < n; i++) {
                        if (used[i]) continue;
                        double sim = dot(mapFeats.get(i), picked);
                        if (sim > maxSimSoFar[i]) maxSimSoFar[i] = sim;
                    }
                }
            }
        }
        return selected;
    }

    private static boolean matchesExcludeSet(MediaItem m, Set<String> excludeKeys) {
        if (m == null || excludeKeys == null || excludeKeys.isEmpty()) return false;
        if (excludeKeys.contains(m.canonicalKey())) return true;
        if (!m.imdbId.isEmpty() && (excludeKeys.contains(m.imdbId) || excludeKeys.contains(m.type + ":" + m.imdbId))) return true;
        if (!m.tmdbId.isEmpty() && (excludeKeys.contains(m.tmdbId) || excludeKeys.contains(m.type + ":tmdb:" + m.tmdbId))) return true;
        if (!m.id.isEmpty() && excludeKeys.contains(m.id)) return true;
        return false;
    }

    private static double explorationHash01(String seedKey, String itemKey, int exploreSeed) {
        long h = 0x9E3779B97F4A7C15L;
        h ^= (long) seedKey.hashCode() * 0xBF58476D1CE4E5B9L;
        h = Long.rotateLeft(h, 27) ^ ((long) itemKey.hashCode() * 0x94D049BB133111EBL);
        h = Long.rotateLeft(h, 31) ^ ((long) exploreSeed * 0xD6E8FEB86659FD93L);
        h ^= (h >>> 30);
        h *= 0xBF58476D1CE4E5B9L;
        h ^= (h >>> 27);
        h *= 0x94D049BB133111EBL;
        h ^= (h >>> 31);
        return ((h >>> 11) & 0x1FFFFFL) / (double) 0x200000L;
    }

    private static boolean isHiddenGem(MediaItem m) {
        if (m == null || m.imdbRating < 7.0 || m.curated) return false;
        double notor = notorietyScore(m);
        return notor > 0.0 && notor < 160.0;
    }

    private static String sharedEntity(List<String> a, List<String> b) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) return "";
        for (String x : a) {
            String nx = normEntity(x);
            if (nx.isEmpty()) continue;
            for (String y : b) {
                if (nx.equals(normEntity(y))) return x;
            }
        }
        return "";
    }

    private static String sharedGenre(List<String> a, List<String> b) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) return "";
        for (String x : a) {
            for (String y : b) {
                if (x.equalsIgnoreCase(y)) return x;
            }
        }
        return "";
    }

    static List<ScoredItem> similarTo(MediaItem seed, List<MediaItem> pool, TrainedModel model,
                                      long nowMs, int limit) {
        return similarTo(seed, pool, model, nowMs, limit, null, null, 0);
    }

    static List<ScoredItem> similarTo(MediaItem seed, List<MediaItem> pool, TrainedModel model,
                                      long nowMs, int limit, Set<String> excludeKeys,
                                      Map<String, Integer> recentImpressions, int exploreSeed) {
        if (seed == null || pool == null || pool.isEmpty() || limit <= 0) return Collections.emptyList();
        int currentYear = yearOf(nowMs);
        boolean useSparse = model != null && model.vocab != null;
        Map<String, Double> idf = model != null && !model.idf.isEmpty() ? model.idf : computeIdf(pool);
        SparseVec seedSparse = useSparse ? model.sparseFor(seed, currentYear) : null;
        Map<String, Double> seedFeat = useSparse ? null : (model != null ? model.featuresFor(seed, currentYear) : extractFeatures(seed, idf, currentYear));
        String seedKey = seed.canonicalKey();
        String seedLang = seed.effectiveLang();

        List<ScoredItem> freshCandidates = new ArrayList<>();
        List<ScoredItem> excludedFallback = new ArrayList<>();
        for (MediaItem m : pool) {
            if (m == null) continue;
            String ck = m.canonicalKey();
            if (seedKey.equals(ck)) continue;
            if (!seed.imdbId.isEmpty() && seed.imdbId.equals(m.imdbId) && seed.type.equals(m.type)) continue;
            if (model != null && model.dismissedKeys.contains(ck)) continue;
            if (!passesAntiSlop(m, nowMs, false)) continue;
            // Match same media type primarily, allow strong crossover only if both anime
            if (!m.type.equals(seed.type) && !(m.isAnime() && seed.isAnime())) continue;

            double sim;
            if (useSparse) {
                sim = dotSparse(seedSparse, model.sparseFor(m, currentYear));
            } else {
                Map<String, Double> feat = model != null ? model.featuresFor(m, currentYear) : extractFeatures(m, idf, currentYear);
                sim = dot(seedFeat, feat);
            }
            if (sim < 0.08) continue;

            double bq = bayesianQuality(m);
            double qNorm = clamp((bq - 5.8) / 3.2, 0.0, 1.0);
            double fresh = freshnessScore(m, nowMs);
            String mLang = m.effectiveLang();
            String sameDir = sharedEntity(seed.directors, m.directors);
            String sameActor = sharedEntity(seed.cast, m.cast);
            double langAdjust = 0.0;
            if (!seedLang.isEmpty()) {
                if (seedLang.equalsIgnoreCase(mLang)) {
                    langAdjust = 0.26;
                } else if (!"English".equalsIgnoreCase(seedLang) && sameDir.isEmpty() && sameActor.isEmpty()) {
                    boolean bothSouth = SOUTH_INDIAN.contains(seedLang) && SOUTH_INDIAN.contains(mLang);
                    boolean bothIndian = INDIAN.contains(seedLang) && INDIAN.contains(mLang);
                    langAdjust = bothSouth ? 0.03 : (bothIndian ? -0.05 : -0.16);
                }
            }
            int sharedGenreCount = 0;
            if (!seed.genres.isEmpty() && !m.genres.isEmpty()) {
                for (String sg : seed.genres) {
                    for (String mg : m.genres) {
                        if (sg.equalsIgnoreCase(mg)) { sharedGenreCount++; break; }
                    }
                }
            }
            double genreAdjust = 0.0;
            if (!seed.genres.isEmpty() && !m.genres.isEmpty()) {
                if (sharedGenreCount >= 2) genreAdjust = 0.22;
                else if (sharedGenreCount == 1) genreAdjust = 0.14;
                else if (sameDir.isEmpty() && sameActor.isEmpty()) genreAdjust = -0.18;
            }
            double peopleBonus = (!sameDir.isEmpty() ? 0.14 : 0.0) + (!sameActor.isEmpty() ? 0.09 : 0.0);
            double eraBonus = (seed.year > 0 && m.year > 0 && Math.abs(seed.year - m.year) <= 4) ? 0.035 : 0.0;
            boolean gem = isHiddenGem(m);
            double gemBonus = gem ? 0.06 : 0.0;
            double blockbusterDamper = (!m.curated && notorietyScore(m) > 420.0 && sameDir.isEmpty() && sameActor.isEmpty()) ? -0.05 : 0.0;

            double total = 0.56 * sim + 0.12 * qNorm + 0.04 * fresh + langAdjust + genreAdjust + peopleBonus + eraBonus + gemBonus + blockbusterDamper;

            if (model != null && (model.completedKeys.contains(ck) || model.activeWatchKeys.contains(ck))) {
                total -= 0.34;
            }
            if (recentImpressions != null) {
                Integer shown = recentImpressions.get(ck);
                if (shown != null && shown > 0) {
                    total -= 0.15 * Math.min(4, shown);
                }
            }
            if (exploreSeed != 0 && sim >= 0.12) {
                double jitter = (explorationHash01(seedKey, ck, exploreSeed) - 0.5) * 0.20;
                total += jitter;
            }

            int matchPct = (int) Math.round(clamp(0.58 + 0.40 * (0.74 * sim + 0.26 * qNorm), 0.58, 0.99) * 100.0);
            String badge;
            String reason;
            if (!sameDir.isEmpty()) {
                badge = m.imdbRating > 0 ? String.format(Locale.US, "Same director · ★%.1f", m.imdbRating) : "Same director";
                reason = "Dir. " + sameDir;
            } else if (!sameActor.isEmpty()) {
                badge = m.imdbRating > 0 ? String.format(Locale.US, "%d%% · ★%.1f", matchPct, m.imdbRating) : ("With " + sameActor);
                reason = "With " + sameActor;
            } else if (gem) {
                badge = String.format(Locale.US, "Hidden gem · ★%.1f", m.imdbRating);
                String sg = sharedGenre(seed.genres, m.genres);
                reason = sg.isEmpty() ? ("Hidden gem like " + seed.name) : ("Hidden gem · " + sg);
            } else {
                badge = m.imdbRating > 0
                    ? String.format(Locale.US, "%d%% · ★%.1f", matchPct, m.imdbRating)
                    : (matchPct + "% match");
                String sg = sharedGenre(seed.genres, m.genres);
                reason = sg.isEmpty() ? ("Similar to " + seed.name) : (sg + " · like " + seed.name);
            }

            boolean excluded = matchesExcludeSet(m, excludeKeys);
            if (excluded) {
                excludedFallback.add(new ScoredItem(m, total - 0.65, sim, sim, bq, fresh, matchPct, reason, badge));
            } else {
                freshCandidates.add(new ScoredItem(m, total, sim, sim, bq, fresh, matchPct, reason, badge));
            }
        }

        TrainedModel dummy = model != null ? model : train(pool, Collections.emptyList(), "Original", nowMs);
        double mmrLambda = exploreSeed != 0 ? 0.64 : 0.70;
        freshCandidates.sort((a, b) -> Double.compare(b.totalScore, a.totalScore));
        List<ScoredItem> picked = mmrDiversify(freshCandidates, dummy, limit, mmrLambda, currentYear);
        if (picked.size() < limit && !excludedFallback.isEmpty()) {
            excludedFallback.sort((a, b) -> Double.compare(b.totalScore, a.totalScore));
            List<ScoredItem> extra = mmrDiversify(excludedFallback, dummy, limit - picked.size(), 0.72, currentYear);
            picked.addAll(extra);
        }
        return picked;
    }

    static SimilarSections buildSimilarSections(
            MediaItem seed, List<MediaItem> pool, TrainedModel model, long nowMs,
            int similarLimit, int exploreLimit, Set<String> excludeKeys,
            Map<String, Integer> recentImpressions, int exploreSeed) {
        if (seed == null || pool == null || pool.isEmpty()) {
            return new SimilarSections(Collections.emptyList(), Collections.emptyList(), "");
        }
        List<ScoredItem> tight = similarTo(seed, pool, model, nowMs, similarLimit,
            excludeKeys, recentImpressions, exploreSeed);

        Set<String> usedKeys = new HashSet<>();
        if (excludeKeys != null) usedKeys.addAll(excludeKeys);
        usedKeys.add(seed.canonicalKey());
        if (!seed.imdbId.isEmpty()) usedKeys.add(seed.imdbId);
        for (ScoredItem si : tight) {
            usedKeys.add(si.item.canonicalKey());
            if (!si.item.imdbId.isEmpty()) usedKeys.add(si.item.imdbId);
        }

        int currentYear = yearOf(nowMs);
        boolean useSparse = model != null && model.vocab != null;
        Map<String, Double> idf = model != null && !model.idf.isEmpty() ? model.idf : computeIdf(pool);
        SparseVec seedSparse = useSparse ? model.sparseFor(seed, currentYear) : null;
        Map<String, Double> seedFeat = useSparse ? null : (model != null ? model.featuresFor(seed, currentYear) : extractFeatures(seed, idf, currentYear));
        String seedKey = seed.canonicalKey();
        String seedLang = seed.effectiveLang();
        int exploreWave = exploreSeed + 17;

        List<ScoredItem> exploreScored = new ArrayList<>();
        for (MediaItem m : pool) {
            if (m == null) continue;
            String ck = m.canonicalKey();
            if (matchesExcludeSet(m, usedKeys)) continue;
            if (model != null && model.dismissedKeys.contains(ck)) continue;
            if (model != null && (model.completedKeys.contains(ck) || model.activeWatchKeys.contains(ck))) continue;
            if (!passesAntiSlop(m, nowMs, false)) continue;
            if (!m.type.equals(seed.type) && !(m.isAnime() && seed.isAnime())) continue;

            double sim;
            if (useSparse) {
                sim = dotSparse(seedSparse, model.sparseFor(m, currentYear));
            } else {
                Map<String, Double> feat = model != null ? model.featuresFor(m, currentYear) : extractFeatures(m, idf, currentYear);
                sim = dot(seedFeat, feat);
            }
            // Sweet-spot exploration band: related enough to belong, acclaimed enough to be worth watching!
            if (sim < 0.11) continue;
            if (m.imdbRating > 0 && m.imdbRating < 6.5) continue;

            double bq = bayesianQuality(m);
            double qNorm = clamp((bq - 5.8) / 3.2, 0.0, 1.0);
            double fresh = freshnessScore(m, nowMs);
            double notor = notorietyScore(m);
            // Novelty rewards acclaimed lesser-seen titles rather than the same top-10 blockbusters
            double novelty = 1.0 - clamp(Math.log1p(notor) / Math.log1p(550.0), 0.0, 1.0);
            if (m.curated) novelty *= 0.25;
            double langHint = (!seedLang.isEmpty() && seedLang.equalsIgnoreCase(m.effectiveLang())) ? 0.06 : 0.0;
            double jitter = (explorationHash01(seedKey + ":exp", ck, exploreWave) - 0.5) * 0.24;

            double total = 0.34 * sim + 0.26 * qNorm + 0.24 * novelty + 0.08 * fresh + langHint + jitter;
            if (recentImpressions != null) {
                Integer shown = recentImpressions.get(ck);
                if (shown != null && shown > 0) total -= 0.16 * Math.min(4, shown);
            }

            int matchPct = (int) Math.round(clamp(0.56 + 0.38 * (0.55 * sim + 0.45 * qNorm), 0.56, 0.96) * 100.0);
            String badge = (novelty >= 0.45 && m.imdbRating >= 6.8)
                ? String.format(Locale.US, "Discover · ★%.1f", m.imdbRating)
                : (m.imdbRating > 0 ? String.format(Locale.US, "★%.1f", m.imdbRating) : "Discover");
            String sg = sharedGenre(seed.genres, m.genres);
            String reason = !sg.isEmpty() ? ("Explore " + sg) : "Fresh discovery";
            exploreScored.add(new ScoredItem(m, total, sim, sim, bq, fresh, matchPct, reason, badge));
        }

        TrainedModel dummy = model != null ? model : train(pool, Collections.emptyList(), "Original", nowMs);
        exploreScored.sort((a, b) -> Double.compare(b.totalScore, a.totalScore));
        List<ScoredItem> explore = mmrDiversify(exploreScored, dummy, exploreLimit, 0.58, currentYear);

        String title;
        if (!seed.genres.isEmpty()) {
            String g0 = seed.genres.get(0);
            title = seed.genres.size() >= 2
                ? ("Explore new " + g0 + " & " + seed.genres.get(1))
                : ("Explore new " + g0);
        } else if (!seedLang.isEmpty()) {
            title = "Explore more " + seedLang + " cinema";
        } else {
            title = "Discover something new";
        }
        return new SimilarSections(tight, explore, title);
    }

    // ==================== Stage 5: Complete Netflix-Grade Home Feed Builder ====================

    static HomeFeed buildHomeFeed(List<MediaItem> rawPool, List<UserSignal> signals,
                                  String preferredLanguage, List<String> allLanguages, long nowMs) {
        return buildHomeFeed(indexPool(rawPool, nowMs), signals, preferredLanguage, allLanguages, nowMs);
    }

    static HomeFeed buildHomeFeed(PoolIndex idx, List<UserSignal> signals,
                                  String preferredLanguage, List<String> allLanguages, long nowMs) {
        long t0 = System.nanoTime();
        int currentYear = idx.currentYear;
        List<MediaItem> allDedup = idx.allDedup;
        List<MediaItem> cleanPool = idx.cleanPool;
        int slopRejected = idx.slopRejected;

        TrainedModel model = train(idx, signals, preferredLanguage, nowMs);

        List<MediaItem> movies = new ArrayList<>();
        List<MediaItem> series = new ArrayList<>();
        List<MediaItem> anime = new ArrayList<>();
        for (MediaItem m : cleanPool) {
            if (model.dismissedKeys.contains(m.canonicalKey())) continue;
            if (m.isAnime()) {
                anime.add(m);
            } else if ("series".equals(m.type)) {
                series.add(m);
            } else {
                movies.add(m);
            }
        }

        // Score all movies
        List<ScoredItem> scoredMovies = new ArrayList<>(movies.size());
        for (MediaItem m : movies) scoredMovies.add(scoreItem(m, model, nowMs, false));
        scoredMovies.sort((a, b) -> Double.compare(b.totalScore, a.totalScore));

        // 1. Personalized Hero (only replaces default cold-start hero when user has history or language pref)
        ScoredItem hero = null;
        boolean hasPref = model.positiveCount > 0 || !"Original".equalsIgnoreCase(model.preferredLanguage);
        if (hasPref) {
            for (ScoredItem si : scoredMovies) {
                String ck = si.item.canonicalKey();
                if (model.completedKeys.contains(ck) || model.activeWatchKeys.contains(ck)) continue;
                if (si.item.background.isEmpty() && si.item.poster.isEmpty()) continue;
                if (si.item.imdbRating > 0 && si.item.imdbRating < 6.8) continue;
                hero = si;
                break;
            }
        }
        if (hero == null && !scoredMovies.isEmpty()) {
            // Cold-start: prefer curated #1 (RRR) if present, else highest scored
            for (ScoredItem si : scoredMovies) {
                if ("tt8178634".equals(si.item.imdbId)) { hero = si; break; }
            }
            if (hero == null) hero = scoredMovies.get(0);
        }

        List<Rail> rails = new ArrayList<>();
        Set<String> shownOnHome = new HashSet<>();

        // 2. "Top picks for you" — personalized ML + MMR diversified unwatched movies
        List<ScoredItem> unwatchedMovies = new ArrayList<>();
        for (ScoredItem si : scoredMovies) {
            String ck = si.item.canonicalKey();
            if (model.completedKeys.contains(ck) || model.activeWatchKeys.contains(ck)) continue;
            unwatchedMovies.add(si);
        }
        List<ScoredItem> topPicks = mmrDiversify(unwatchedMovies, model, 18, MMR_LAMBDA, currentYear);
        if (!topPicks.isEmpty()) {
            String title = hasPref ? "Top picks for you" : "Recommended for you";
            String subtitle = buildProfileSubtitle(model);
            rails.add(new Rail("top_picks", title, subtitle, "movie", topPicks));
            for (int i = 0; i < Math.min(12, topPicks.size()); i++) {
                shownOnHome.add(topPicks.get(i).item.canonicalKey());
            }
        }

        // 3. "New & acclaimed" — STRICTLY actually released (2024–currentYear, released <= now, ★ >= 6.4), zero slop!
        List<ScoredItem> freshPool = new ArrayList<>();
        for (MediaItem m : movies) {
            if (!passesAntiSlop(m, nowMs, true)) continue;
            ScoredItem si = scoreItem(m, model, nowMs, true);
            if (shownOnHome.contains(m.canonicalKey())) {
                si = new ScoredItem(si.item, si.totalScore - 0.14, si.modelProb, si.cosineSim,
                    si.bayesianQ, si.freshness, si.matchPercent, si.reason, si.badge);
            }
            freshPool.add(si);
        }
        freshPool.sort((a, b) -> Double.compare(b.totalScore, a.totalScore));
        List<ScoredItem> newAcclaimed = mmrDiversify(freshPool, model, 18, 0.76, currentYear);
        if (!newAcclaimed.isEmpty()) {
            rails.add(new Rail("new_acclaimed", "New & acclaimed",
                "Verified releases · ★6.4+ only · zero unreleased slop", "movie", newAcclaimed));
            for (int i = 0; i < Math.min(10, newAcclaimed.size()); i++) {
                shownOnHome.add(newAcclaimed.get(i).item.canonicalKey());
            }
        }

        // 4. "Because you watched <Title>" — dynamic item-item ML similarity rail from user's top seed!
        String watchedSeedKey = "";
        if (!model.topPositiveSeeds.isEmpty()) {
            MediaItem seed = model.topPositiveSeeds.get(0);
            watchedSeedKey = seed.canonicalKey();
            List<ScoredItem> sim = similarTo(seed, cleanPool, model, nowMs, 16, shownOnHome, null, 0);
            if (sim.size() >= 4) {
                rails.add(new Rail("because_watched", "Because you watched " + seed.name,
                    "Matched by genre, cast, director & cinema style", seed.type, sim));
                for (int i = 0; i < Math.min(10, sim.size()); i++) {
                    shownOnHome.add(sim.get(i).item.canonicalKey());
                }
            }
        }

        // 4b. "Because you searched <Title>" — surfaces related titles for recent searches!
        if (!model.searchSeeds.isEmpty()) {
            MediaItem searchSeed = null;
            for (MediaItem cand : model.searchSeeds) {
                if (!cand.canonicalKey().equals(watchedSeedKey)) {
                    searchSeed = cand;
                    break;
                }
            }
            if (searchSeed != null) {
                List<ScoredItem> sim = similarTo(searchSeed, cleanPool, model, nowMs, 16, shownOnHome, null, 0);
                if (sim.size() >= 4) {
                    rails.add(new Rail("because_searched", "Because you searched " + searchSeed.name,
                        "Related picks tuned to your recent search", searchSeed.type, sim));
                    for (int i = 0; i < Math.min(10, sim.size()); i++) {
                        shownOnHome.add(sim.get(i).item.canonicalKey());
                    }
                }
            }
        }

        // 5. "Hidden gems to explore" — acclaimed lesser-seen movies rotating across sessions for real discovery
        int homeExploreBucket = movies.size() >= 30 ? (int) ((nowMs / (20L * 60L * 1000L)) & 0x7FFF) : 0;
        List<ScoredItem> gemPool = new ArrayList<>();
        for (ScoredItem si : unwatchedMovies) {
            MediaItem m = si.item;
            String ck = m.canonicalKey();
            if (shownOnHome.contains(ck)) continue;
            if (m.imdbRating < 6.7) continue;
            double notor = notorietyScore(m);
            double novelty = 1.0 - clamp(Math.log1p(notor) / Math.log1p(550.0), 0.0, 1.0);
            if (m.curated) novelty *= 0.20;
            double jitter = homeExploreBucket != 0 ? (explorationHash01("home:gems", ck, homeExploreBucket) - 0.5) * 0.18 : 0.0;
            double gemScore = 0.45 * si.totalScore + 0.35 * novelty + 0.20 * clamp((si.bayesianQ - 6.0) / 2.8, 0.0, 1.0) + jitter;
            String badge = String.format(Locale.US, "Hidden gem · ★%.1f", m.imdbRating);
            gemPool.add(new ScoredItem(m, gemScore, si.modelProb, si.cosineSim, si.bayesianQ, si.freshness,
                si.matchPercent, "Acclaimed discovery", badge));
        }
        gemPool.sort((a, b) -> Double.compare(b.totalScore, a.totalScore));
        List<ScoredItem> hiddenGems = mmrDiversify(gemPool, model, 18, 0.62, currentYear);
        if (hiddenGems.size() >= 5) {
            rails.add(new Rail("hidden_gems", "Hidden gems to explore",
                "Acclaimed discoveries outside the usual top hits", "movie", hiddenGems));
            for (int i = 0; i < Math.min(10, hiddenGems.size()); i++) {
                shownOnHome.add(hiddenGems.get(i).item.canonicalKey());
            }
        }

        // 6. Personalized top language rail (e.g. "Telugu picks for you") when learned or selected
        List<String> topLangs = model.topLanguages(2);
        if (!topLangs.isEmpty()) {
            String primaryLang = topLangs.get(0);
            List<ScoredItem> langMovies = new ArrayList<>();
            for (ScoredItem si : scoredMovies) {
                if (primaryLang.equalsIgnoreCase(si.item.effectiveLang())) {
                    double adj = shownOnHome.contains(si.item.canonicalKey()) ? -0.18 : 0.0;
                    langMovies.add(adj == 0.0 ? si : new ScoredItem(si.item, si.totalScore + adj,
                        si.modelProb, si.cosineSim, si.bayesianQ, si.freshness, si.matchPercent, si.reason, si.badge));
                }
            }
            if (langMovies.size() >= 4) {
                langMovies.sort((a, b) -> Double.compare(b.totalScore, a.totalScore));
                List<ScoredItem> langDiv = mmrDiversify(langMovies, model, 18, 0.76, currentYear);
                rails.add(new Rail("lang_primary", primaryLang + " picks for you",
                    "Ranked for your taste · no low-rated filler", "movie", langDiv));
            }
        }

        // 7. "Watch free now" — anti-slop filtered popular/OTT movies (replaces raw TMDB trending slop!)
        List<ScoredItem> freeNow = new ArrayList<>();
        for (ScoredItem si : scoredMovies) {
            String ck = si.item.canonicalKey();
            if (shownOnHome.contains(ck) || model.activeWatchKeys.contains(ck) || model.completedKeys.contains(ck)) continue;
            if (notorietyScore(si.item) >= 25.0 || si.item.curated) freeNow.add(si);
        }
        if (freeNow.size() < 8) {
            for (ScoredItem si : scoredMovies) {
                String ck = si.item.canonicalKey();
                if (model.activeWatchKeys.contains(ck) || model.completedKeys.contains(ck)) continue;
                if (notorietyScore(si.item) >= 25.0 || si.item.curated) freeNow.add(si);
            }
        }
        List<ScoredItem> watchFree = mmrDiversify(freeNow, model, 18, 0.72, currentYear);
        if (!watchFree.isEmpty()) {
            rails.add(new Rail("watch_free", "Watch free now", "", "movie", watchFree));
        }

        // 8. "Shows" — anti-slop filtered + ML-ranked series
        List<ScoredItem> scoredSeries = new ArrayList<>(series.size());
        for (MediaItem s : series) scoredSeries.add(scoreItem(s, model, nowMs, false));
        scoredSeries.sort((a, b) -> Double.compare(b.totalScore, a.totalScore));
        List<ScoredItem> topShows = mmrDiversify(scoredSeries, model, 18, 0.74, currentYear);
        if (!topShows.isEmpty()) {
            rails.add(new Rail("shows", "Shows", "", "series", topShows));
        }

        // 9. "Anime" — anti-slop filtered + ML-ranked anime
        List<ScoredItem> scoredAnime = new ArrayList<>(anime.size());
        for (MediaItem a : anime) scoredAnime.add(scoreItem(a, model, nowMs, false));
        scoredAnime.sort((a, b) -> Double.compare(b.totalScore, a.totalScore));
        List<ScoredItem> topAnime = mmrDiversify(scoredAnime, model, 18, 0.74, currentYear);
        if (!topAnime.isEmpty()) {
            rails.add(new Rail("anime", "Anime", "", "series", topAnime));
        }

        // 10. "Top rated" — Empirical-Bayes highest acclaimed classics & modern hits (deprioritizing repeats)
        List<ScoredItem> byBayes = new ArrayList<>(scoredMovies.size());
        for (ScoredItem si : scoredMovies) {
            double bonus = 0.35 * computeLanguageBoost(si.item, model)
                - (shownOnHome.contains(si.item.canonicalKey()) ? 0.35 : 0.0);
            byBayes.add(new ScoredItem(si.item, si.bayesianQ + bonus, si.modelProb, si.cosineSim,
                si.bayesianQ, si.freshness, si.matchPercent, si.reason, si.badge));
        }
        byBayes.sort((a, b) -> Double.compare(b.totalScore, a.totalScore));
        List<ScoredItem> topRated = mmrDiversify(byBayes, model, 18, 0.76, currentYear);
        if (!topRated.isEmpty()) {
            rails.add(new Rail("top_rated", "Top rated", "", "movie", topRated));
        }

        // Dynamic language rail ordering (learned/preferred languages first!)
        List<String> langOrder = new ArrayList<>();
        for (String l : model.topLanguages(6)) {
            if (allLanguages.contains(l) && !langOrder.contains(l)) langOrder.add(l);
        }
        for (String l : allLanguages) {
            if (!langOrder.contains(l)) langOrder.add(l);
        }

        long computeMs = (System.nanoTime() - t0) / 1_000_000L;
        return new HomeFeed(hero, rails, langOrder, model, allDedup.size(), slopRejected, computeMs);
    }

    // ==================== Signal Extraction from Existing Progress & Feedback ====================

    static List<UserSignal> parseSignalsFromState(String progressJson, String savedJson,
                                                  String eventsJson, long nowMs) {
        List<UserSignal> out = new ArrayList<>();

        // 1. Existing watch progress ("positions" map) -> continuous implicit completion labels!
        Map<String, Object> posMap = MiniJson.asObject(MiniJson.parse(progressJson));
        if (posMap != null) {
            for (Map.Entry<String, Object> e : posMap.entrySet()) {
                Map<String, Object> rec = MiniJson.asObject(e.getValue());
                if (rec == null) continue;
                long seconds = MiniJson.numLong(rec, "seconds", 0);
                long duration = MiniJson.numLong(rec, "duration", 0);
                long updated = MiniJson.numLong(rec, "updated", nowMs - 3L * DAY_MS);
                boolean completed = MiniJson.bool(rec, "completed", false);
                Map<String, Object> meta = MiniJson.asObject(rec.get("meta"));

                String type = meta != null && "series".equalsIgnoreCase(MiniJson.str(meta, "type"))
                    ? "series" : (e.getKey().startsWith("series:") ? "series" : "movie");
                String imdb = meta != null ? MediaIdentity.cleanImdb(MiniJson.str(meta, "imdb_id")) : "";
                if (imdb.isEmpty()) imdb = MediaIdentity.cleanImdb(e.getKey());
                String tmdb = meta != null ? MediaIdentity.cleanTmdb(MiniJson.str(meta, "moviedb_id")) : "";
                MediaItem snap = meta != null ? fromMap(meta, type, "history") : null;

                double frac = duration > 0 ? clamp(seconds / (double) duration, 0.0, 1.0) : 0.0;
                double label;
                double weight;
                String source;
                if (completed || frac >= 0.80) {
                    label = 1.0; weight = 1.25; source = "complete";
                } else if (frac >= 0.35 || seconds >= 2400) {
                    label = 0.78; weight = 1.05; source = "watch";
                } else if (frac >= 0.10 || seconds >= 480) {
                    label = 0.50; weight = 0.85; source = "watch";
                } else if (seconds >= 120) {
                    label = 0.25; weight = 0.55; source = "watch";
                } else if (seconds > 10 && duration > 1800 && frac < 0.03) {
                    // Quick abandon / bounce -> mild implicit negative
                    label = -0.30; weight = 0.50; source = "bounce";
                } else {
                    continue;
                }
                out.add(new UserSignal(e.getKey(), imdb, tmdb, type, label, weight, updated, source, snap));
            }
        }

        // 2. Explicit My List saves -> strong positive (+0.85)
        List<Object> savedArr = MiniJson.asArray(MiniJson.parse(savedJson));
        if (savedArr != null) {
            for (Object obj : savedArr) {
                Map<String, Object> m = MiniJson.asObject(obj);
                if (m == null) continue;
                MediaItem snap = fromMap(m, MiniJson.str(m, "type"), "saved");
                if (snap == null) continue;
                out.add(new UserSignal(snap.canonicalKey(), snap.imdbId, snap.tmdbId, snap.type,
                    0.85, 1.0, nowMs - DAY_MS, "save", snap));
            }
        }

        // 3. Explicit ML feedback events (dismiss / detail / play / save)
        List<Object> evArr = MiniJson.asArray(MiniJson.parse(eventsJson));
        if (evArr != null) {
            for (Object obj : evArr) {
                Map<String, Object> ev = MiniJson.asObject(obj);
                if (ev == null) continue;
                String action = MiniJson.str(ev, "action");
                long ts = MiniJson.numLong(ev, "ts", nowMs);
                Map<String, Object> meta = MiniJson.asObject(ev.get("meta"));
                String type = MiniJson.str(ev, "type");
                if (type.isEmpty() && meta != null) type = MiniJson.str(meta, "type");
                String imdb = MediaIdentity.cleanImdb(MiniJson.str(ev, "imdb"));
                String tmdb = MediaIdentity.cleanTmdb(MiniJson.str(ev, "tmdb"));
                String id = MiniJson.str(ev, "id");
                MediaItem snap = meta != null ? fromMap(meta, type, "event") : null;
                if (snap != null) {
                    if (imdb.isEmpty()) imdb = snap.imdbId;
                    if (tmdb.isEmpty()) tmdb = snap.tmdbId;
                }
                if ("dismiss".equals(action)) {
                    out.add(new UserSignal(id, imdb, tmdb, type, -1.0, 1.35, ts, "dismiss", snap));
                } else if ("save".equals(action)) {
                    out.add(new UserSignal(id, imdb, tmdb, type, 0.85, 1.0, ts, "save", snap));
                } else if ("detail".equals(action)) {
                    out.add(new UserSignal(id, imdb, tmdb, type, 0.20, 0.45, ts, "detail", snap));
                } else if ("search".equals(action)) {
                    out.add(new UserSignal(id, imdb, tmdb, type, 0.42, 0.65, ts, "search", snap));
                } else if ("play".equals(action)) {
                    out.add(new UserSignal(id, imdb, tmdb, type, 0.45, 0.70, ts, "watch", snap));
                }
            }
        }
        return out;
    }

    // ==================== Scoring Helpers ====================

    private static double computeLanguageBoost(MediaItem m, TrainedModel model) {
        String lang = m.effectiveLang();
        if (!lang.isEmpty()) {
            Double aff = model.langAffinity.get(lang);
            if (aff != null && aff > 0) return 0.16 * aff;
            // Warm cinema-cluster transfer (e.g. Telugu watcher -> Tamil/Malayalam/Hindi)
            if (INDIAN.contains(lang)) {
                double maxIndian = 0.0;
                for (String il : INDIAN) {
                    Double a = model.langAffinity.get(il);
                    if (a != null && a > maxIndian) maxIndian = a;
                }
                if (maxIndian > 0) {
                    boolean bothSouth = SOUTH_INDIAN.contains(lang) && hasAny(model.langAffinity, SOUTH_INDIAN);
                    return (bothSouth ? 0.09 : 0.05) * maxIndian;
                }
            }
            if (EAST_ASIAN.contains(lang) && hasAny(model.langAffinity, EAST_ASIAN)) {
                return 0.05;
            }
        } else if (m.country != null && m.country.toLowerCase(Locale.ROOT).contains("india")) {
            if (hasAny(model.langAffinity, INDIAN)) return 0.06;
        }
        return 0.0;
    }

    private static boolean hasAny(Map<String, Double> map, Set<String> keys) {
        for (String k : keys) {
            Double v = map.get(k);
            if (v != null && v > 0.25) return true;
        }
        return false;
    }

    static double freshnessScore(MediaItem m, long nowMs) {
        if (m.releasedEpochMs > 0) {
            double ageDays = Math.max(0.0, (nowMs - m.releasedEpochMs) / (double) DAY_MS);
            // Exponential freshness decay: ~1.0 at 0-30d, ~0.75 at 6mo, ~0.50 at 1y, ~0.25 at 2y
            return clamp(Math.exp(-ageDays / 520.0), 0.05, 1.0);
        }
        if (m.year > 0) {
            int delta = Math.max(0, yearOf(nowMs) - m.year);
            return clamp(Math.exp(-delta / 1.8), 0.05, 0.95);
        }
        return 0.20;
    }

    private static String buildReason(MediaItem m, TrainedModel model, int matchPct) {
        List<String> parts = new ArrayList<>();
        if (matchPct >= 70) parts.add(matchPct + "% Match");
        String l = m.effectiveLang();
        if (!l.isEmpty() && model.langAffinity.getOrDefault(l, 0.0) >= 0.45) parts.add(l);
        for (String d : m.directors) {
            if (model.peopleAffinity.getOrDefault(d, 0.0) >= 0.40) {
                parts.add("Dir. " + d);
                break;
            }
        }
        if (parts.size() < 3) {
            for (String c : m.cast) {
                if (model.peopleAffinity.getOrDefault(c, 0.0) >= 0.40) {
                    parts.add(c);
                    break;
                }
            }
        }
        if (parts.size() < 3) {
            for (String g : m.genres) {
                if (model.genreAffinity.getOrDefault(g, 0.0) >= 0.45) {
                    parts.add(g);
                    if (parts.size() >= 3) break;
                }
            }
        }
        if (m.imdbRating >= 7.0) parts.add(String.format(Locale.US, "★%.1f", m.imdbRating));
        return String.join(" · ", parts);
    }

    private static String buildBadge(MediaItem m, int matchPct, boolean emphasizeFresh, int currentYear) {
        if (emphasizeFresh && m.year >= currentYear - 1 && m.imdbRating >= 6.4) {
            return String.format(Locale.US, "New · ★%.1f", m.imdbRating);
        }
        if (matchPct >= 80 && m.imdbRating > 0) {
            return String.format(Locale.US, "%d%% · ★%.1f", matchPct, m.imdbRating);
        }
        if (matchPct >= 80) return matchPct + "% Match";
        if (m.imdbRating >= 7.5) return String.format(Locale.US, "★%.1f", m.imdbRating);
        return "";
    }

    private static String buildProfileSubtitle(TrainedModel model) {
        List<String> bits = new ArrayList<>();
        List<String> langs = model.topLanguages(2);
        List<String> genres = model.topGenres(2);
        if (!langs.isEmpty()) bits.add(String.join(" & ", langs));
        if (!genres.isEmpty()) bits.add(String.join(" · ", genres));
        if (bits.isEmpty()) return "Bayesian quality-ranked · zero slop";
        return "Tuned for your taste: " + String.join(" · ", bits);
    }

    private static MediaItem resolveSignalItem(UserSignal sig, Map<String, MediaItem> byCanon,
                                               Map<String, MediaItem> byImdb, Map<String, MediaItem> byTmdb,
                                               Map<String, MediaItem> byRawId) {
        MediaItem found = byCanon.get(sig.canonicalKey());
        if (found == null && !sig.imdbId.isEmpty()) found = byImdb.get(sig.imdbId);
        if (found == null && !sig.tmdbId.isEmpty()) found = byTmdb.get(sig.tmdbId);
        if (found == null && !sig.key.isEmpty()) found = byRawId.get(sig.key);
        if (found != null) {
            if (sig.snapshot != null) mergeInto(found, sig.snapshot);
            return found;
        }
        return sig.snapshot;
    }

    private static Map<String, Double> l2NormalizeInPlace(Map<String, Double> v) {
        double normSq = 0.0;
        for (double val : v.values()) normSq += val * val;
        if (normSq <= 1e-12) return Collections.emptyMap();
        double inv = 1.0 / Math.sqrt(normSq);
        for (Map.Entry<String, Double> e : v.entrySet()) {
            e.setValue(e.getValue() * inv);
        }
        return v;
    }

    private static Map<String, Double> l2Normalize(Map<String, Double> v) {
        double normSq = 0.0;
        for (double val : v.values()) normSq += val * val;
        if (normSq <= 1e-12) return Collections.emptyMap();
        double inv = 1.0 / Math.sqrt(normSq);
        Map<String, Double> out = new HashMap<>(v.size() * 2);
        for (Map.Entry<String, Double> e : v.entrySet()) {
            out.put(e.getKey(), e.getValue() * inv);
        }
        return out;
    }

    private static void addScaled(Map<String, Double> acc, Map<String, Double> v, double scale) {
        for (Map.Entry<String, Double> e : v.entrySet()) {
            acc.put(e.getKey(), acc.getOrDefault(e.getKey(), 0.0) + e.getValue() * scale);
        }
    }

    private static double dot(Map<String, Double> a, Map<String, Double> b) {
        if (a.isEmpty() || b.isEmpty()) return 0.0;
        Map<String, Double> small = a.size() <= b.size() ? a : b;
        Map<String, Double> big = a.size() <= b.size() ? b : a;
        double sum = 0.0;
        for (Map.Entry<String, Double> e : small.entrySet()) {
            Double ov = big.get(e.getKey());
            if (ov != null) sum += e.getValue() * ov;
        }
        return sum;
    }

    private static void normalizeMax(Map<String, Double> map) {
        double max = 0.0;
        for (double v : map.values()) if (v > max) max = v;
        if (max <= 1e-9) return;
        for (Map.Entry<String, Double> e : map.entrySet()) {
            e.setValue(e.getValue() / max);
        }
    }

    private static List<String> topKeys(Map<String, Double> map, int limit) {
        List<Map.Entry<String, Double>> list = new ArrayList<>(map.entrySet());
        list.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));
        List<String> out = new ArrayList<>();
        for (int i = 0; i < list.size() && i < limit; i++) {
            if (list.get(i).getValue() > 0.05) out.add(list.get(i).getKey());
        }
        return out;
    }

    private static String normEntity(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLetterOrDigit(c)) sb.append(Character.toLowerCase(c));
        }
        return sb.toString();
    }

    private static double sigmoid(double z) {
        if (z >= 20.0) return 1.0 - 1e-9;
        if (z <= -20.0) return 1e-9;
        return 1.0 / (1.0 + Math.exp(-z));
    }

    static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    // Zero-allocation exact proleptic Gregorian UTC year from Unix epoch milliseconds (Howard Hinnant civil_from_days)
    static int yearOf(long epochMs) {
        long z = Math.floorDiv(epochMs, DAY_MS) + 719468L;
        long era = (z >= 0 ? z : z - 146096L) / 146097L;
        long doe = z - era * 146097L;
        long yoe = (doe - doe / 1460L + doe / 36524L - doe / 146096L) / 365L;
        long y = yoe + era * 400L;
        long doy = doe - (365L * yoe + yoe / 4L - yoe / 100L);
        long mp = (5L * doy + 2L) / 153L;
        long m = mp + (mp < 10 ? 3 : -9);
        return (int) (y + (m <= 2 ? 1 : 0));
    }

    private static SparseVec encodeSparse(Map<String, Double> feat, Map<String, Integer> vocab, boolean growVocab) {
        if (feat == null || feat.isEmpty()) return SparseVec.EMPTY;
        int n = feat.size();
        int[] rawIdx = new int[n];
        float[] rawVal = new float[n];
        int count = 0;
        for (Map.Entry<String, Double> e : feat.entrySet()) {
            String k = e.getKey();
            Integer id = vocab.get(k);
            if (id == null) {
                if (!growVocab) continue;
                id = vocab.size();
                vocab.put(k, id);
            }
            rawIdx[count] = id;
            rawVal[count] = e.getValue().floatValue();
            count++;
        }
        if (count == 0) return SparseVec.EMPTY;
        // Insertion sort (tiny ~20-element vectors -> fastest possible, zero Comparator allocations!)
        for (int i = 1; i < count; i++) {
            int key = rawIdx[i];
            float v = rawVal[i];
            int j = i - 1;
            while (j >= 0 && rawIdx[j] > key) {
                rawIdx[j + 1] = rawIdx[j];
                rawVal[j + 1] = rawVal[j];
                j--;
            }
            rawIdx[j + 1] = key;
            rawVal[j + 1] = v;
        }
        if (count == n) return new SparseVec(rawIdx, rawVal);
        return new SparseVec(Arrays.copyOf(rawIdx, count), Arrays.copyOf(rawVal, count));
    }

    private static double dotDense(double[] dense, SparseVec sv) {
        int[] idx = sv.idx;
        float[] val = sv.val;
        int len = idx.length;
        int dlen = dense.length;
        double sum = 0.0;
        for (int i = 0; i < len; i++) {
            int k = idx[i];
            if (k < dlen) sum += dense[k] * val[i];
        }
        return sum;
    }

    private static double dotSparse(SparseVec a, SparseVec b) {
        int[] ai = a.idx, bi = b.idx;
        float[] av = a.val, bv = b.val;
        int i = 0, j = 0, an = ai.length, bn = bi.length;
        double sum = 0.0;
        while (i < an && j < bn) {
            int ka = ai[i], kb = bi[j];
            if (ka == kb) {
                sum += av[i] * bv[j];
                i++;
                j++;
            } else if (ka < kb) {
                i++;
            } else {
                j++;
            }
        }
        return sum;
    }

    private static final class TrainExample {
        final SparseVec features;
        final double targetProb;
        final double weight;
        TrainExample(SparseVec features, double targetProb, double weight) {
            this.features = features;
            this.targetProb = targetProb;
            this.weight = weight;
        }
    }

    private static final class SeedEntry {
        final MediaItem item;
        final double score;
        final long ts;
        SeedEntry(MediaItem item, double score, long ts) {
            this.item = item;
            this.score = score;
            this.ts = ts;
        }
    }

    private static final class BgEntry {
        final SparseVec feat;
        final double sim;
        final String key;
        BgEntry(SparseVec feat, double sim, String key) {
            this.feat = feat;
            this.sim = sim;
            this.key = key;
        }
    }

    private static final class AbstractMapEntry implements Map.Entry<String, Double> {
        private final String k;
        private Double v;
        AbstractMapEntry(String k, Double v) { this.k = k; this.v = v; }
        @Override public String getKey() { return k; }
        @Override public Double getValue() { return v; }
        @Override public Double setValue(Double value) { Double o = v; v = value; return o; }
    }
}
