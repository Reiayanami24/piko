/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.profilecapture;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Turns a page of X's timeline JSON into the posts the archive stores. */
final class XParser {
    static final String KIND_POST = "post";
    static final String KIND_REPLY = "reply";
    static final String KIND_REPOST = "repost";
    /** A post of another account, kept because a saved reply answers it. */
    static final String KIND_CONTEXT = "context";
    static final String KIND_OTHER = "other";

    private static final Pattern SIZE = Pattern.compile("/(\\d{2,5})x(\\d{2,5})/");
    private static final Pattern REPOSTED = Pattern.compile("RT @(\\w{1,20}): (.*)", Pattern.DOTALL);
    private static final long SNOWFLAKE_EPOCH = 1288834974657L;

    private XParser() {
    }

    static final class Page {
        final List<JSONObject> posts = new ArrayList<>();
        /** Posts X mentions without showing them, by their number, with what X says about them. */
        final Map<String, String> hidden = new LinkedHashMap<>();
        String cursor;
        boolean hasTimeline;
        boolean ended;
        /** Error text of X, if there is one. */
        String error;
        boolean rateLimited;
        boolean signInRefused;
        /** X does not show this profile: suspended, deleted, or it blocks the user. */
        boolean unavailable;
        /** The author as last seen in the page. */
        JSONObject author;
        /** How X answered, for the log. */
        String note = "";

        boolean nothing() {
            return posts.isEmpty() && hidden.isEmpty();
        }
    }

    static Page parse(String body, String userId) throws JSONException {
        Page page = new Page();
        JSONObject root = new JSONObject(body);
        // An explicit null would be read as the text "null".
        dropNulls(root);
        JSONArray errors = root.optJSONArray("errors");
        if (errors != null && errors.length() > 0) {
            StringBuilder text = new StringBuilder();
            for (int i = 0; i < errors.length(); i++) {
                JSONObject error = errors.optJSONObject(i);
                if (error == null) continue;
                JSONObject extensions = error.optJSONObject("extensions");
                int code = error.optInt("code", extensions == null ? 0 : extensions.optInt("code"));
                if (code == 88) page.rateLimited = true;
                if (code == 32 || code == 64 || code == 89 || code == 326) page.signInRefused = true;
                if (text.length() < 300) text.append(code).append(' ').append(error.optString("message")).append("; ");
            }
            page.error = text.toString();
        }
        JSONObject data = root.optJSONObject("data");
        JSONArray numbers = data == null ? null : data.optJSONArray("tweet_results_by_rest_ids");
        if (numbers != null) {
            page.hasTimeline = true;
            page.ended = true;
            for (int i = 0; i < numbers.length(); i++) result(numbers.optJSONObject(i), page, userId);
            return page;
        }
        JSONObject profile = child(data, "user_result", "result");
        if (profile != null && profile.optString("__typename").equals("UserUnavailable")) page.unavailable = true;
        JSONArray instructions = findInstructions(data, 0);
        if (instructions == null) return page;
        page.hasTimeline = true;
        for (int i = 0; i < instructions.length(); i++) {
            JSONObject instruction = instructions.optJSONObject(i);
            if (instruction == null) continue;
            String type = instruction.optString("__typename");
            if (type.equals("TimelineTerminateTimeline")) {
                String direction = instruction.optString("direction");
                if (!direction.equalsIgnoreCase("Top")) page.ended = true;
            }
            JSONArray entries = instruction.optJSONArray("entries");
            if (entries != null) for (int j = 0; j < entries.length(); j++) entry(entries.optJSONObject(j), page, userId);
            entry(instruction.optJSONObject("entry"), page, userId);
            JSONArray items = instruction.optJSONArray("module_items");
            if (items != null) moduleItems(items, page, userId);
        }
        return page;
    }

    private static void dropNulls(Object node) {
        if (node instanceof JSONObject) {
            JSONObject object = (JSONObject) node;
            List<String> empty = new ArrayList<>();
            for (java.util.Iterator<String> keys = object.keys(); keys.hasNext(); ) {
                String key = keys.next();
                if (object.isNull(key)) empty.add(key);
                else dropNulls(object.opt(key));
            }
            for (String key : empty) object.remove(key);
        } else if (node instanceof JSONArray) {
            JSONArray array = (JSONArray) node;
            for (int i = 0; i < array.length(); i++) dropNulls(array.opt(i));
        }
    }

    private static JSONArray findInstructions(JSONObject node, int depth) {
        if (node == null || depth > 8) return null;
        JSONArray direct = node.optJSONArray("instructions");
        if (direct != null) return direct;
        for (java.util.Iterator<String> keys = node.keys(); keys.hasNext(); ) {
            JSONArray found = findInstructions(node.optJSONObject(keys.next()), depth + 1);
            if (found != null) return found;
        }
        return null;
    }

    private static void entry(JSONObject entry, Page page, String userId) {
        if (entry == null) return;
        JSONObject content = entry.optJSONObject("content");
        if (content == null) return;
        if (cursor(content, page)) return;
        JSONArray items = content.optJSONArray("items");
        if (items != null) moduleItems(items, page, userId);
        else item(content, page, userId);
    }

    private static void moduleItems(JSONArray items, Page page, String userId) {
        for (int i = 0; i < items.length(); i++) {
            JSONObject module = items.optJSONObject(i);
            if (module != null) item(module.optJSONObject("item"), page, userId);
        }
    }

    private static boolean cursor(JSONObject content, Page page) {
        String type = content.optString("cursor_type");
        if (type.isEmpty()) return false;
        if (type.equalsIgnoreCase("Bottom")) page.cursor = text(content, "value");
        return true;
    }

    private static void item(JSONObject item, Page page, String userId) {
        JSONObject content = item == null ? null : item.optJSONObject("content");
        if (content == null || cursor(content, page)) return;
        JSONObject results = content.optJSONObject("tweet_results");
        if (content.optJSONObject("promoted_metadata") == null) result(results, page, userId);
    }

    private static void result(JSONObject results, Page page, String userId) {
        if (results == null) return;
        JSONObject source = results.optJSONObject("result");
        JSONObject tweet = unwrap(source);
        String id = tweet == null ? results.optString("rest_id") : tweet.optString("rest_id");
        try {
            JSONObject post = tweet == null ? null : post(tweet, userId);
            if (post == null) {
                if (!id.isEmpty()) page.hidden.put(id, reason(source));
                return;
            }
            // Posts for paying followers only come with the start of their text.
            if (source.optString("__typename").equals("TweetPreviewDisplay")) post.put("preview", true);
            page.posts.add(post);
            JSONObject author = user(tweet);
            if (author != null && userId.equals(author.optString("id"))) page.author = author;
        } catch (JSONException | RuntimeException ex) {
            page.hidden.put(id, "");
            CaptureLog.e("PARSE", "Post skipped: " + id, ex);
        }
    }

    /** Why X does not show a post, in the words of X, or an empty text. */
    private static String reason(JSONObject result) {
        if (result == null) return "";
        String text = childText(result, "tombstone", "text", "text");
        if (text.isEmpty()) text = result.optString("message");
        return text.replaceFirst("\\s*Learn more\\.?$", "").trim();
    }

    private static JSONObject unwrap(JSONObject result) {
        if (result == null) return null;
        JSONObject inner = result.optJSONObject("tweet");
        if (inner != null && result.optString("rest_id").isEmpty()) return inner;
        return result.optString("rest_id").isEmpty() ? null : result;
    }

    static JSONObject post(JSONObject tweet, String userId) throws JSONException {
        JSONObject author = user(tweet);
        String id = tweet.optString("rest_id");
        if (author == null || id.isEmpty()) return null;
        boolean own = userId.equals(author.optString("id"));

        JSONObject legacy = tweet.optJSONObject("legacy");
        JSONObject reposted = legacy == null ? null : legacy.optJSONObject("repostedStatusResults");
        if (reposted != null && reposted.length() > 0) {
            JSONObject original = unwrap(reposted.optJSONObject("result"));
            JSONObject post = original == null ? null : post(original, "");
            if (post == null) {
                post = goneRepost(tweet, reposted);
            } else {
                post.put("oid", original.optString("rest_id"));
                post.put("ot", created(original));
            }
            post.put("id", id);
            post.put("t", created(tweet));
            post.put("kind", own ? KIND_REPOST : KIND_OTHER);
            return post;
        }

        JSONObject post = new JSONObject();
        post.put("id", id);
        post.put("t", created(tweet));
        post.put("u", author);
        String text = fullText(tweet);
        JSONArray urls = tweet.optJSONArray("url_entities");
        JSONObject note = child(tweet, "note_tweet", "note_tweet_results", "result");
        if (note != null && !note.optString("text").isEmpty()) {
            text = note.optString("text");
            JSONObject set = note.optJSONObject("entity_set");
            if (set != null && set.optJSONArray("urls") != null) urls = set.optJSONArray("urls");
        }
        JSONArray media = media(tweet.optJSONArray("media_entities"));
        for (int i = 0; i < media.length(); i++) {
            String link = media.getJSONObject(i).optString("link");
            if (!link.isEmpty()) text = text.replace(link, "");
            media.getJSONObject(i).remove("link");
        }
        post.put("text", clean(text));
        JSONArray links = new JSONArray();
        if (urls != null) {
            for (int i = 0; i < urls.length(); i++) {
                JSONObject url = urls.optJSONObject(i);
                if (url == null || url.optString("url").isEmpty()) continue;
                links.put(new JSONObject().put("u", url.optString("url"))
                        .put("e", url.optString("expanded_url", url.optString("url")))
                        .put("d", url.optString("display_url", url.optString("expanded_url"))));
            }
        }
        if (links.length() > 0) post.put("urls", links);
        if (media.length() > 0) post.put("media", media);

        JSONObject counts = tweet.optJSONObject("counts");
        JSONObject views = tweet.optJSONObject("views");
        JSONObject numbers = new JSONObject();
        if (counts != null) {
            numbers.put("l", counts.optLong("favorite_count")).put("r", counts.optLong("reply_count"))
                    .put("s", counts.optLong("retweet_count")).put("q", counts.optLong("quote_count"))
                    .put("b", counts.optLong("bookmark_count"));
        }
        if (views != null) numbers.put("v", views.optLong("count"));
        post.put("n", numbers);

        String parent = childText(tweet, "reply_to_results", "rest_id");
        if (!parent.isEmpty()) {
            JSONObject target = child(tweet, "reply_to_user_results", "result", "core");
            post.put("re", new JSONObject().put("id", parent)
                    .put("sn", target == null ? "" : target.optString("screen_name")));
        }
        String quoted = childText(tweet, "quoted_tweet_results", "rest_id");
        if (!quoted.isEmpty()) {
            JSONObject link = legacy == null ? null : legacy.optJSONObject("quoted_status_permalink");
            String expanded = link == null ? "" : link.optString("expanded");
            post.put("qu", expanded.isEmpty() ? "https://x.com/i/status/" + quoted : expanded);
        }
        JSONObject article = child(tweet, "article", "article_results", "result");
        if (article != null && !article.optString("title").isEmpty()) {
            post.put("article", new JSONObject().put("title", article.optString("title"))
                    .put("text", article.optString("preview_text")));
        }
        JSONObject poll = poll(child(tweet, "card", "legacy"));
        if (poll != null) post.put("poll", poll);
        post.put("kind", !own ? KIND_OTHER : parent.isEmpty() ? KIND_POST : KIND_REPLY);
        return post;
    }

    /** A repost whose original is deleted or locked. X still gives the start of its text. */
    private static JSONObject goneRepost(JSONObject tweet, JSONObject reposted) throws JSONException {
        String text = fullText(tweet);
        Matcher match = REPOSTED.matcher(text);
        String author = match.matches() ? match.group(1) : "";
        String reason = reason(reposted.optJSONObject("result"));
        JSONObject post = new JSONObject().put("u", new JSONObject().put("sn", author).put("n", author.isEmpty() ? "Unknown" : author))
                .put("text", clean(match.matches() ? match.group(2) : text)).put("n", new JSONObject())
                .put("gone", reason.isEmpty() ? "X no longer shows this post" : reason);
        if (!reposted.optString("rest_id").isEmpty()) post.put("oid", reposted.optString("rest_id"));
        return post;
    }

    private static String fullText(JSONObject tweet) {
        JSONObject details = tweet.optJSONObject("details");
        return details == null ? tweet.optString("text") : details.optString("full_text");
    }

    private static String clean(String text) {
        return text.replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&").trim();
    }

    private static JSONObject user(JSONObject tweet) {
        JSONObject user = child(tweet, "core", "user_results", "result");
        JSONObject core = user == null ? null : user.optJSONObject("core");
        if (core == null) return null;
        try {
            JSONObject result = new JSONObject().put("id", user.optString("rest_id"))
                    .put("sn", core.optString("screen_name")).put("n", core.optString("name"))
                    .put("a", childText(user, "avatar", "image_url"));
            JSONObject bio = user.optJSONObject("profile_bio");
            if (bio != null) result.put("bio", bio.optString("description"));
            JSONObject banner = user.optJSONObject("banner");
            if (banner != null) result.put("banner", banner.optString("image_url"));
            JSONObject relations = user.optJSONObject("relationship_counts");
            if (relations != null) {
                result.put("followers", relations.optLong("followers")).put("following", relations.optLong("following"));
            }
            JSONObject counts = user.optJSONObject("tweet_counts");
            if (counts != null && counts.optLong("tweets") > 0) result.put("posts", counts.optLong("tweets"));
            JSONObject verification = user.optJSONObject("verification");
            if (verification != null) {
                result.put("verified", verification.optBoolean("is_blue_verified") || verification.optBoolean("verified"));
            }
            JSONObject privacy = user.optJSONObject("privacy");
            if (privacy != null) result.put("protected", privacy.optBoolean("protected"));
            if (core.optLong("created_at_ms") > 0) result.put("joined", core.optLong("created_at_ms"));
            return result;
        } catch (JSONException ex) {
            return null;
        }
    }

    private static JSONArray media(JSONArray entities) throws JSONException {
        JSONArray result = new JSONArray();
        if (entities == null) return result;
        for (int i = 0; i < entities.length(); i++) {
            JSONObject entity = entities.optJSONObject(i);
            JSONObject api = child(entity, "media_results", "result");
            JSONObject info = api == null ? null : api.optJSONObject("media_info");
            if (info == null) continue;
            JSONObject media = new JSONObject();
            media.put("link", entity.optString("url"));
            String key = api.optString("media_id", entity.optString("id_str"));
            media.put("key", key.isEmpty() ? entity.optString("id_str") : key);
            if (info.optString("alt_text").length() > 0 && !info.isNull("alt_text")) media.put("alt", info.optString("alt_text"));
            String image = text(info, "original_img_url");
            JSONArray variants = info.optJSONArray("variants");
            if (image != null) {
                media.put("type", "image").put("url", image)
                        .put("w", info.optInt("original_img_width")).put("h", info.optInt("original_img_height"));
            } else if (variants != null) {
                String type = info.optString("__typename");
                media.put("type", type.toLowerCase(java.util.Locale.ROOT).contains("gif") ? "gif" : "video");
                media.put("thumb", childText(info, "preview_image", "original_img_url"));
                media.put("ms", info.optLong("duration_millis"));
                media.put("variants", variants);
            } else {
                continue;
            }
            result.put(media);
        }
        return result;
    }

    private static JSONObject poll(JSONObject card) throws JSONException {
        if (card == null || !card.optString("name").startsWith("poll")) return null;
        JSONArray values = card.optJSONArray("binding_values");
        if (values == null) return null;
        JSONArray labels = new JSONArray();
        for (int choice = 1; choice <= 4; choice++) {
            String label = binding(values, "choice" + choice + "_label");
            if (label.isEmpty()) continue;
            labels.put(new JSONObject().put("t", label).put("c", binding(values, "choice" + choice + "_count")));
        }
        return labels.length() == 0 ? null : new JSONObject().put("choices", labels);
    }

    private static String binding(JSONArray values, String key) {
        for (int i = 0; i < values.length(); i++) {
            JSONObject binding = values.optJSONObject(i);
            if (binding != null && key.equals(binding.optString("key"))) return childText(binding, "value", "string_value");
        }
        return "";
    }

    /** One downloadable version of a video. */
    static final class Variant {
        final String url;
        final int width;
        final int height;
        final long bitrate;

        Variant(String url, int width, int height, long bitrate) {
            this.url = url;
            this.width = width;
            this.height = height;
            this.bitrate = bitrate;
        }
    }

    /**
     * MP4 versions of one video, best first: the most pixels, then the highest bitrate.
     * Every video has its own list, so each one is chosen on its own.
     *
     * @param maxSide Longest allowed shorter side, or 0 for no limit.
     */
    static List<Variant> variants(JSONArray source, int maxSide) {
        List<Variant> all = new ArrayList<>();
        for (int i = 0; source != null && i < source.length(); i++) {
            JSONObject variant = source.optJSONObject(i);
            if (variant == null) continue;
            String url = variant.optString("url");
            String type = variant.optString("content_type");
            if (url.isEmpty() || type.contains("mpegurl") || url.contains(".m3u8")) continue;
            Matcher size = SIZE.matcher(url);
            boolean known = size.find();
            all.add(new Variant(url, known ? Integer.parseInt(size.group(1)) : 0,
                    known ? Integer.parseInt(size.group(2)) : 0, variant.optLong("bit_rate")));
        }
        all.sort((a, b) -> {
            int pixels = Long.compare((long) b.width * b.height, (long) a.width * a.height);
            return pixels != 0 ? pixels : Long.compare(b.bitrate, a.bitrate);
        });
        if (maxSide > 0) {
            List<Variant> allowed = new ArrayList<>();
            for (Variant variant : all) if (Math.min(variant.width, variant.height) <= maxSide) allowed.add(variant);
            if (!allowed.isEmpty()) return allowed;
        }
        return all;
    }

    private static long created(JSONObject tweet) {
        JSONObject details = tweet.optJSONObject("details");
        long time = details == null ? 0 : details.optLong("created_at_ms");
        if (time > 0) return time;
        try {
            // Post IDs hold their creation time.
            return (Long.parseLong(tweet.optString("rest_id")) >> 22) + SNOWFLAKE_EPOCH;
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    private static JSONObject child(JSONObject node, String... path) {
        for (String key : path) {
            if (node == null) return null;
            node = node.optJSONObject(key);
        }
        return node;
    }

    private static String childText(JSONObject node, String... path) {
        for (int i = 0; i < path.length - 1; i++) {
            if (node == null) return "";
            node = node.optJSONObject(path[i]);
        }
        String value = node == null ? null : text(node, path[path.length - 1]);
        return value == null ? "" : value;
    }

    private static String text(JSONObject node, String key) {
        if (node.isNull(key)) return null;
        String value = node.optString(key);
        return value.isEmpty() ? null : value;
    }
}
