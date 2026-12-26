/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.morphe.extension.newx.profilecapture;

import android.content.Context;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Asks X for more pages of a profile with the app's own network client.
 *
 * <p>The app loads the first page of a profile itself. That request is kept, without the sign-in the
 * client adds later, and repeated for other pages and tabs. The client signs every request as it
 * does for the app, so no token or cookie is read or stored here.</p>
 */
public final class XApi {
    static final String POSTS = "UserProfileOriginalsTimelineQuery";
    static final String POSTS_FALLBACK = "UserWithProfileTweetsQueryV2";
    static final String REPLIES = "UserProfileNewRepliesTimelineQuery";
    static final String REPLIES_FALLBACK = "UserProfileRepliesTimelineQuery";
    static final String REPOSTS = "UserProfileRepostsTimelineQuery";
    static final String MEDIA = "UserProfileMediaTimelineQuery";
    static final String SEARCH = "SearchTimelineQuery";

    /** Changed by tests only. */
    static String host = "api.x.com";

    private static final ThreadLocal<Boolean> OWN_REQUEST = new ThreadLocal<>();
    private static volatile OkHttpClient client;
    private static volatile Request template;
    private static volatile boolean logged;

    private XApi() {
    }

    static final class Result {
        final int code;
        final String body;
        /** When X accepts requests again, or 0. */
        final long resetAt;

        Result(int code, String body, long resetAt) {
            this.code = code;
            this.body = body;
            this.resetAt = resetAt;
        }
    }

    /** Injection point. Called for every request of the app, so it returns as early as possible. */
    public static void onNewCall(OkHttpClient source, Request request) {
        try {
            HttpUrl url = request.url();
            if (!host.equals(url.host())) return;
            String path = url.encodedPath();
            if (!path.startsWith("/graphql/") || OWN_REQUEST.get() != null) return;
            boolean first = client == null;
            client = source;
            if (first) CaptureService.recover(CaptureLog.context());
            String operation = path.substring(path.lastIndexOf('/') + 1);
            if (!operation.startsWith("UserProfile") && !operation.equals(POSTS_FALLBACK)) return;
            if (operation(operation) == null) return;
            template = request;
            remember(request);
            if (!logged) {
                logged = true;
                CaptureLog.i("API", "Profile request seen: " + operation + " " + request.method());
            }
        } catch (Throwable ex) {
            CaptureLog.e("API", "Request hook failed", ex);
        }
    }

    static boolean ready() {
        if (client == null) return false;
        if (template == null) template = remembered();
        return template != null;
    }

    /**
     * Keeps the shape of the request, so a capture can go on after a restart without a profile being
     * opened again. It has no sign-in: the client adds that when it sends a request.
     */
    private static void remember(Request request) throws IOException, JSONException {
        Context context = CaptureLog.context();
        if (context == null) return;
        JSONObject shape = new JSONObject().put("version", CaptureLog.appVersion()).put("url", request.url().toString());
        if ("POST".equals(request.method())) {
            shape.put("body", bodyText(request.body())).put("type", String.valueOf(request.body().contentType()));
        }
        CapturePrefs.put(context, "request", shape.toString());
    }

    private static Request remembered() {
        Context context = CaptureLog.context();
        if (context == null) return null;
        try {
            JSONObject shape = new JSONObject(CapturePrefs.string(context, "request", "{}"));
            if (!shape.optString("version").equals(CaptureLog.appVersion())) return null;
            Request.Builder request = new Request.Builder().url(HttpUrl.get(shape.getString("url")))
                    .header("Accept", "application/json");
            if (shape.has("body")) request.post(RequestBody.create(shape.getString("body"), MediaType.get(shape.getString("type"))));
            return request.build();
        } catch (JSONException | RuntimeException ex) {
            return null;
        }
    }

    static void forgetForTest() {
        template = null;
    }

    /** Changed during patching: {@code name=id;name=id} for the queries above. */
    private static String operationTable() {
        return "";
    }

    private static Map<String, String> operations;

    static synchronized String operation(String name) {
        if (operations == null) {
            Map<String, String> table = new HashMap<>();
            for (String entry : operationTable().split(";")) {
                int split = entry.indexOf('=');
                if (split > 0) table.put(entry.substring(0, split), entry.substring(split + 1));
            }
            operations = table;
        }
        return operations.get(name);
    }

    static synchronized void setOperationsForTest(Map<String, String> table) {
        operations = table;
    }

    static Result page(String name, String userId, String cursor, String search) throws IOException, JSONException {
        Request source = template;
        OkHttpClient sender = client;
        String id = operation(name);
        if (source == null || sender == null) throw new IOException("X has not loaded a profile yet");
        if (id == null) return new Result(404, "Unknown query " + name, 0);

        HttpUrl url = source.url();
        boolean post = "POST".equals(source.method());
        JSONObject body = post ? new JSONObject(bodyText(source.body())) : null;
        Object rawVariables = post ? body.opt("variables") : url.queryParameter("variables");
        JSONObject variables = rawVariables instanceof JSONObject
                ? new JSONObject(rawVariables.toString())
                : new JSONObject(rawVariables == null ? "{}" : rawVariables.toString());

        variables.put("cursor", cursor == null ? JSONObject.NULL : cursor);
        if (search != null) {
            variables.remove("rest_id");
            variables.put("query", search);
            variables.put("timeline_type", "Latest");
            variables.put("query_source", "typed_query");
        } else {
            variables.put("rest_id", userId);
        }
        if (!name.equals(POSTS) && !name.equals(POSTS_FALLBACK)) {
            // Only the queries of the posts tab have these.
            variables.remove("dsp_client_context");
            variables.remove("sort_by_most_liked");
        }

        HttpUrl.Builder target = url.newBuilder().encodedPath("/graphql/" + id + "/" + name);
        Request.Builder request = source.newBuilder().removeHeader("x-network-request-metrics-call-id");
        if (post) {
            body.put("variables", rawVariables instanceof JSONObject ? variables : variables.toString());
            request.url(target.build()).post(RequestBody.create(body.toString(), source.body().contentType()));
        } else {
            request.url(target.setQueryParameter("variables", variables.toString()).build());
        }

        OWN_REQUEST.set(Boolean.TRUE);
        try (Response response = sender.newCall(request.build()).execute()) {
            ResponseBody content = response.body();
            return new Result(response.code(), content == null ? "" : content.string(), resetAt(response));
        } finally {
            OWN_REQUEST.remove();
        }
    }

    private static long resetAt(Response response) {
        long now = System.currentTimeMillis();
        try {
            String retry = response.header("retry-after");
            if (retry != null) return now + Long.parseLong(retry.trim()) * 1000;
        } catch (NumberFormatException ignored) {
            // A date instead of seconds. The other header is more precise.
        }
        try {
            String reset = response.header("x-rate-limit-reset");
            if (reset != null) return Long.parseLong(reset.trim()) * 1000;
        } catch (NumberFormatException ignored) {
            // Not given.
        }
        return 0;
    }

    /**
     * Reads a request body. X renames the classes of Okio, so the buffer is taken from a response
     * body made here instead of being created by name.
     */
    private static String bodyText(RequestBody body) throws IOException {
        try {
            Object buffer = ResponseBody.class.getMethod("source")
                    .invoke(ResponseBody.create("", body.contentType()));
            for (Method method : RequestBody.class.getMethods()) {
                if (method.getName().equals("writeTo") && method.getParameterTypes()[0].isInstance(buffer)) {
                    method.invoke(body, buffer);
                    for (Method create : ResponseBody.class.getMethods()) {
                        Class<?>[] types = create.getParameterTypes();
                        if (create.getName().equals("create") && types.length == 3 && types[0].isInstance(buffer)) {
                            return ((ResponseBody) create.invoke(null, buffer, body.contentType(), -1L)).string();
                        }
                    }
                }
            }
        } catch (ReflectiveOperationException ex) {
            throw new IOException("Cannot read the request of the app", ex);
        }
        throw new IOException("Cannot read the request of the app");
    }
}
