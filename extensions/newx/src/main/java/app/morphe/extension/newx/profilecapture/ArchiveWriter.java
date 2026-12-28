/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.profilecapture;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** Writes the offline page, its data and the report. The media is already in the folder. */
final class ArchiveWriter {
    /** Since 2, reposts of deleted posts are marked, and posts X does not show are listed. */
    private static final int FORMAT = 2;

    private final CaptureJob job;
    private final ArchiveTree tree;

    ArchiveWriter(CaptureJob job, ArchiveTree tree) {
        this.job = job;
        this.tree = tree;
    }

    void write(Map<String, JSONObject> saved) throws IOException, JSONException {
        // The last line about a post counts.
        Map<String, JSONObject> hidden = new LinkedHashMap<>();
        job.read("hidden.jsonl", post -> {
            if (!post.optBoolean("unwanted")) hidden.put(post.optString("id"), post);
        });
        Map<String, JSONObject> contexts = new HashMap<>();
        job.read("posts.jsonl", post -> {
            if (post.optString("kind").equals(XParser.KIND_CONTEXT)) contexts.put(post.optString("id"), prepare(post, saved));
        });
        Map<Integer, List<JSONObject>> years = new TreeMap<>(java.util.Collections.reverseOrder());
        SimpleDateFormat year = new SimpleDateFormat("yyyy", Locale.US);
        long[] kinds = new long[3];
        job.read("posts.jsonl", post -> {
            String kind = post.optString("kind");
            if (kind.equals(XParser.KIND_CONTEXT)) return;
            kinds[kind.equals(XParser.KIND_REPOST) ? 2 : kind.equals(XParser.KIND_REPLY) ? 1 : 0]++;
            prepare(post, saved);
            hidden.remove(post.optString("id"));
            JSONObject reply = post.optJSONObject("re");
            if (reply != null) {
                JSONObject parent = contexts.get(reply.optString("id")), reason = hidden.get(reply.optString("id"));
                if (parent != null) post.put("parent", parent);
                else if (reason != null && !reason.optString("why").isEmpty()) reply.put("gone", reason.optString("why"));
            }
            int key = Integer.parseInt(year.format(new Date(post.optLong("t"))));
            List<JSONObject> posts = years.get(key);
            if (posts == null) years.put(key, posts = new ArrayList<>());
            posts.add(post);
        });

        JSONArray files = new JSONArray();
        for (Map.Entry<Integer, List<JSONObject>> entry : years.entrySet()) {
            String name = "posts-" + entry.getKey() + ".js";
            files.put(name);
            try (OutputStream output = tree.write("data/" + name)) {
                StringBuilder text = new StringBuilder("PROFILE_CAPTURE_POSTS([\n");
                boolean first = true;
                for (JSONObject post : entry.getValue()) {
                    if (!first) text.append(",\n");
                    first = false;
                    text.append(post);
                    if (text.length() > 256 * 1024) {
                        output.write(text.toString().getBytes(StandardCharsets.UTF_8));
                        text.setLength(0);
                    }
                }
                output.write(text.append("\n]);\n").toString().getBytes(StandardCharsets.UTF_8));
            }
        }

        JSONObject author = job.data.optJSONObject("author");
        JSONObject profile = author == null ? new JSONObject() : new JSONObject(author.toString());
        if (profile.optString("sn").isEmpty()) profile.put("sn", job.screenName());
        if (profile.optString("n").isEmpty()) profile.put("n", job.data.optString("name", job.screenName()));
        profile.remove("a");
        profile.put("av", path(saved.get("avatar:" + job.userId())));
        profile.put("banner", path(saved.get("banner")));
        JSONArray missing = new JSONArray();
        for (JSONObject post : hidden.values()) {
            if (post.optBoolean("own")) missing.put(new JSONObject().put("id", post.optString("id")).put("why", post.optString("why")));
        }
        JSONObject check = job.data.optJSONObject("check"), compared = null;
        if (check != null && check.has("when")) {
            compared = new JSONObject().put("when", check.optLong("when")).put("finished", check.optBoolean("finished"))
                    .put("known", check.optLong("known")).put("seen", check.optLong("seen"));
        }
        JSONObject index = new JSONObject().put("v", FORMAT).put("hidden", missing).put("check", compared).put("profile", profile).put("files", files).put("count", kinds[0] + kinds[1] + kinds[2])
                .put("saved", job.data.optLong("finished", System.currentTimeMillis())).put("summary", job.summary());

        text("data/index.js", "window.PROFILE_CAPTURE = " + index + ";\n");
        text("viewer/style.css", ViewerAssets.STYLE);
        text("viewer/app.js", ViewerAssets.SCRIPT);
        text("index.html", ViewerAssets.INDEX);
        report(saved, kinds, contexts.size(), missing);
        if (job.option("hide", true)) text(".nomedia", "");
        else tree.delete(".nomedia");
    }

    /** Replaces links to X's servers with the saved files. */
    private JSONObject prepare(JSONObject post, Map<String, JSONObject> saved) throws JSONException {
        JSONObject user = post.optJSONObject("u");
        if (user != null) {
            JSONObject small = new JSONObject().put("sn", user.optString("sn")).put("n", user.optString("n"))
                    .put("av", path(saved.get("avatar:" + user.optString("id"))));
            post.put("u", small);
        }
        JSONArray media = post.optJSONArray("media");
        if (media == null) return post;
        JSONArray result = new JSONArray();
        for (int i = 0; i < media.length(); i++) {
            JSONObject source = media.getJSONObject(i);
            JSONObject state = saved.get(source.optString("key"));
            JSONObject entry = new JSONObject().put("type", source.optString("type")).put("p", path(state));
            for (String key : new String[]{"alt", "w", "h", "ms"}) if (source.has(key)) entry.put(key, source.get(key));
            entry.put("th", path(saved.get(source.optString("key") + ":thumb")));
            if (state == null) {
                entry.put("why", "not included");
            } else {
                if (state.has("q")) entry.put("q", state.optString("q"));
                if (state.has("g")) entry.put("g", state.optString("g"));
                if (state.has("why")) entry.put("why", state.optString("why").startsWith("HTTP 4") ? "removed from X" : "download failed");
                String size = state.optString("q");
                int split = size.indexOf('×');
                if (!entry.has("w") && split > 0) {
                    entry.put("w", size.substring(0, split)).put("h", size.substring(split + 1));
                }
            }
            result.put(entry);
        }
        post.put("media", result);
        return post;
    }

    private static String path(JSONObject state) {
        return state != null && state.optString("s").equals("ok") ? state.optString("p") : null;
    }

    private void text(String path, String value) throws IOException {
        try (OutputStream output = tree.write(path)) {
            output.write(value.getBytes(StandardCharsets.UTF_8));
        }
    }

    private void report(Map<String, JSONObject> saved, long[] kinds, int contexts, JSONArray missing) throws IOException {
        StringBuilder text = new StringBuilder();
        text.append("Profile capture of @").append(job.screenName()).append('\n')
                .append(new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date())).append("\n\n")
                .append(job.summary()).append("\n\n")
                .append("Posts:            ").append(kinds[0]).append('\n')
                .append("Replies:          ").append(kinds[1]).append('\n')
                .append("Reposts:          ").append(kinds[2]).append('\n')
                .append("Replied-to posts: ").append(contexts).append('\n')
                .append("Files:            ").append(job.count("files_done")).append(" of ").append(job.count("files")).append('\n')
                .append("Size:             ").append(job.count("bytes") / 1024 / 1024).append(" MB\n");
        if (missing.length() > 0) text.append("\nPosts X counts but does not show:\n");
        for (int i = 0; i < missing.length(); i++) {
            JSONObject post = missing.optJSONObject(i);
            text.append("https://x.com/i/status/").append(post.optString("id")).append("  ")
                    .append(post.optString("why").isEmpty() ? "X gives no reason" : post.optString("why")).append('\n');
        }
        StringBuilder failed = new StringBuilder(), reduced = new StringBuilder(), gifs = new StringBuilder();
        for (JSONObject state : new java.util.ArrayList<>(saved.values())) {
            if (state.optString("k").endsWith(":thumb") || state.optString("k").startsWith("avatar:")) continue;
            if (state.optString("s").equals("fail")) {
                failed.append(state.optString("p")).append("  ").append(state.optString("why")).append('\n');
            }
            if (state.optBoolean("reduced")) {
                reduced.append(state.optString("p")).append("  saved as ").append(state.optString("q")).append('\n');
            }
            if (state.has("gifError")) gifs.append(state.optString("p")).append("  ").append(state.optString("gifError")).append('\n');
        }
        if (failed.length() > 0) text.append("\nFailed files:\n").append(failed);
        if (reduced.length() > 0) text.append("\nBest version not available:\n").append(reduced);
        if (gifs.length() > 0) text.append("\nKept as MP4, not converted to GIF:\n").append(gifs);
        text("report.txt", text.toString());
    }
}
