package com.runealytics;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;
import okhttp3.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.inject.Inject;
import javax.inject.Singleton;
import java.io.IOException;
import java.lang.reflect.Type;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static com.runealytics.RuneAlyticsHttp.JSON;

@Singleton
public class RunealyticsApiClient {
    private static final Logger log = LoggerFactory.getLogger(RunealyticsApiClient.class);

    private final OkHttpClient  httpClient;
    private final Gson          gson;
    private final RunealyticsConfig config;
    private final RuneAlyticsState  state;

    @Inject
    public RunealyticsApiClient(OkHttpClient httpClient, RunealyticsConfig config,
                                RuneAlyticsState state, Gson gson) {
        this.config = config;
        this.gson   = gson;
        this.state  = state;

        this.httpClient = httpClient.newBuilder()
                .connectTimeout(config.syncTimeout(), TimeUnit.SECONDS)
                .readTimeout(config.syncTimeout(),    TimeUnit.SECONDS)
                .writeTimeout(config.syncTimeout(),   TimeUnit.SECONDS)
                .build();
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  XP BATCH SYNC
    // ═════════════════════════════════════════════════════════════════════════

    /** XP ready to send. Character, login and time are the ones it was gained with, however late it arrives. */
    static final class XpBatch {
        final String  id = UUID.randomUUID().toString();
        final long    madeAt = System.currentTimeMillis();
        final Request request;

        XpBatch(java.util.function.Function<XpBatch, Request> request) {
            this.request = request.apply(this);
        }
    }

    enum XpBatchResult {
        /** Saved, and the website recognises this batch if it is ever sent again. */
        COUNTED_ONCE,
        /** Saved by a website that doesn't know batch ids: sending again would count twice. */
        COUNTED,
        REFUSED,
        /** No usable answer: it may or may not have been saved. */
        NO_ANSWER
    }

    /**
     * Prepares a {@code /xp/batch} upload.
     *
     * @param xpGains  skill-name (lowercase) → total XP gained in the window
     * @param xpTotals skill-name (lowercase) → XP the game shows, for the skills where that is known
     * @return {@code null} when this character isn't linked or there is nothing to send
     */
    XpBatch xpBatch(Map<String, Integer> xpGains, Map<String, Integer> xpTotals) {
        String token    = state.getVerificationCode();
        String username = state.getVerifiedUsername();
        if (token == null || token.isEmpty() || username == null || username.isEmpty() || xpGains.isEmpty()) return null;

        JsonObject skillsObj = new JsonObject();
        xpGains.forEach(skillsObj::addProperty);
        JsonObject totalsObj = new JsonObject();
        xpTotals.forEach(totalsObj::addProperty);

        JsonObject payload = new JsonObject();
        payload.addProperty("username",     username);
        payload.add("xp_gains",             skillsObj);
        if (!xpTotals.isEmpty()) payload.add("xp_totals", totalsObj);
        payload.addProperty("game_mode",    state.getCurrentGameMode()    != null ? state.getCurrentGameMode()    : "regular");
        payload.addProperty("account_type", state.getCurrentAccountSubtype() != null ? state.getCurrentAccountSubtype() : "normal");

        // Optional shared location object for the batch; omitted when unavailable.
        PlayerLocationSnapshot location = state.getCurrentLocation();
        if (location != null) payload.add("location", location.toJson());

        return new XpBatch(batch -> {
            payload.addProperty("batch_id",  batch.id);
            payload.addProperty("timestamp", batch.madeAt / 1000);
            return new Request.Builder()
                    .url(config.apiUrl() + "/xp/batch")
                    .post(RequestBody.create(JSON, gson.toJson(payload)))
                    .addHeader("Authorization", "Bearer " + token)
                    .addHeader("Accept",        "application/json")
                    .build();
        });
    }

    /** Sends {@code batch}; {@code done} gets the outcome on an OkHttp thread. */
    void sendXpBatch(XpBatch batch, Consumer<XpBatchResult> done) {
        httpClient.newCall(batch.request).enqueue(new Callback() {
            @Override
            @SuppressWarnings("NullableProblems")
            public void onFailure(Call call, IOException e) {
                log.debug("[XP Batch] Network failure: {}", e.getMessage());
                done.accept(XpBatchResult.NO_ANSWER);
            }

            @Override
            @SuppressWarnings("NullableProblems")
            public void onResponse(Call call, Response response) {
                XpBatchResult result = XpBatchResult.NO_ANSWER;
                try (Response r = response) {
                    String body = r.body() != null ? r.body().string() : "";
                    if (r.isSuccessful()) {
                        result = body.contains(batch.id) ? XpBatchResult.COUNTED_ONCE : XpBatchResult.COUNTED;
                    } else {
                        if (!RuneAlyticsHttp.isTemporary(r.code())) result = XpBatchResult.REFUSED;
                        state.uploadRefused(r.code(), body);
                        log.debug("[XP Batch] FAILED HTTP {} — {}", r.code(), body);
                    }
                } catch (IOException e) {
                    log.debug("[XP Batch] Could not read response body: {}", e.getMessage());
                }
                done.accept(result);
            }
        });
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  XP SESSION SNAPSHOT SYNC
    // ═════════════════════════════════════════════════════════════════════════

    /**
     * Sends a full XP-session snapshot to {@code /plugin/xp/session}.
     *
     * <p>Carries only the account named in the payload (built by
     * {@link RuneAlyticsXpSessionManager#buildPayload}, which is scoped to a
     * single account key). Fails gracefully — network / HTTP errors are logged at
     * debug and never propagate. The auth token is attached as a {@code Bearer}
     * header (same token used for the heartbeat and loot sync), never logged.</p>
     *
     * @param payload the session snapshot to send
     * @param done    told whether the website saved it (on an OkHttp thread)
     */
    public void syncXpSession(RuneAlyticsXpSyncPayload payload, Consumer<Boolean> done) {
        String token    = state.getVerificationCode();
        String username = state.getVerifiedUsername();

        if (token == null || token.isEmpty()) {
            done.accept(false);
            return;
        }
        if (username == null || username.isEmpty()) {
            done.accept(false);
            return;
        }
        if (payload == null || payload.skills.isEmpty()) {
            done.accept(false);
            return;
        }

        String payloadJson = gson.toJson(payload.toJson());
        String url         = config.apiUrl() + "/plugin/xp/session";

        // Log the payload for debugging, but never the token.

        RequestBody body    = RequestBody.create(JSON, payloadJson);
        Request     request = new Request.Builder()
                .url(url)
                .post(body)
                .addHeader("Authorization", "Bearer " + token)   // same token as heartbeat / loot sync
                .addHeader("Content-Type",  "application/json")
                .addHeader("Accept",        "application/json")
                .build();

        httpClient.newCall(request).enqueue(new Callback() {
            @Override
            @SuppressWarnings("NullableProblems")
            public void onFailure(Call call, IOException e) {
                log.debug("[XP Session] Network failure: {}", e.getMessage());
                done.accept(false);
            }

            @Override
            @SuppressWarnings("NullableProblems")
            public void onResponse(Call call, Response response) {
                try {
                    String responseBody = response.body() != null ? response.body().string() : "";
                    if (!response.isSuccessful()) {
                        state.uploadRefused(response.code(), responseBody);
                        log.debug("[XP Session] FAILED HTTP {} — {}", response.code(), responseBody);
                    }
                } catch (IOException e) {
                    log.debug("[XP Session] Could not read response body: {}", e.getMessage());
                } finally {
                    response.close();
                }
                done.accept(response.isSuccessful());
            }
        });
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  PRIVACY SETTINGS
    // ═════════════════════════════════════════════════════════════════════════

    /**
     * Pushes the player's current privacy preferences to {@code /plugin/privacy}
     * so the website knows whether the account wants to be visible.
     *
     * <p>Sent whenever a privacy toggle changes and once on login, so the site's
     * stored visibility always mirrors the in-client setting. {@code bank_privacy}
     * controls who can see bank/wealth; {@code player_visibility} controls who can
     * see online status and map location ({@code public}/{@code friends}/{@code private}).</p>
     */
    public void syncPrivacySettings(PrivacySetting bankPrivacy, PrivacySetting playerVisibility) {
        syncPrivacySettings(bankPrivacy, playerVisibility, null);
    }

    /**
     * As {@link #syncPrivacySettings(PrivacySetting, PrivacySetting)}, then reports
     * the outcome to {@code done} (on an OkHttp thread): {@code true} only for a
     * 2xx response. A skipped call (account not linked) reports {@code false}.
     */
    public void syncPrivacySettings(PrivacySetting bankPrivacy, PrivacySetting playerVisibility,
                                    java.util.function.Consumer<Boolean> done) {
        final java.util.function.Consumer<Boolean> report = done != null ? done : ok -> { };
        String token    = state.getVerificationCode();
        String username = state.getVerifiedUsername();

        if (token == null || token.isEmpty()) {
            report.accept(false);
            return;
        }
        if (username == null || username.isEmpty()) {
            report.accept(false);
            return;
        }

        JsonObject payload = new JsonObject();
        payload.addProperty("username",          username);
        payload.addProperty("bank_privacy",      wireValue(bankPrivacy));
        payload.addProperty("player_visibility", wireValue(playerVisibility));
        payload.addProperty("timestamp",         System.currentTimeMillis() / 1000);

        String payloadJson = gson.toJson(payload);
        String url         = config.apiUrl() + "/plugin/privacy";

        RequestBody body    = RequestBody.create(JSON, payloadJson);
        Request     request = new Request.Builder()
                .url(url)
                .post(body)
                .addHeader("Authorization", "Bearer " + token)
                .addHeader("Content-Type",  "application/json")
                .addHeader("Accept",        "application/json")
                .build();

        httpClient.newCall(request).enqueue(new Callback() {
            @Override
            @SuppressWarnings("NullableProblems")
            public void onFailure(Call call, IOException e) {
                log.debug("[Privacy] Network failure: {}", e.getMessage());
                report.accept(false);
            }

            @Override
            @SuppressWarnings("NullableProblems")
            public void onResponse(Call call, Response response) {
                boolean ok = response.isSuccessful();
                try {
                    String responseBody = response.body() != null ? response.body().string() : "";
                    if (!ok) {
                        state.uploadRefused(response.code(), responseBody);
                        log.debug("[Privacy] FAILED HTTP {} — {}", response.code(), responseBody);
                    }
                } catch (IOException e) {
                    log.debug("[Privacy] Could not read response body: {}", e.getMessage());
                } finally {
                    response.close();
                }
                report.accept(ok);
            }
        });
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  HEARTBEAT  (live map location)
    // ═════════════════════════════════════════════════════════════════════════

    /**
     * Sends a periodic heartbeat to {@code /plugin/heartbeat} while the player is
     * logged in, carrying the live map location plus the player's friends and
     * ignore lists so the website can render the player and enforce visibility:
     *
     * <ul>
     *   <li>{@code public}  — anyone can see the location.</li>
     *   <li>{@code friends} — only friends and mutually-tracking players.</li>
     *   <li>{@code private} — nobody.</li>
     * </ul>
     *
     * <p>The {@code ignores} list hides the player from anyone they have ignored.
     * {@code public}/{@code friends} access is enforced server-side from the raw
     * inputs. For {@code private}, the caller substitutes
     * {@link PlayerLocationSnapshot#privacyDecoy()} before calling this method, so
     * {@code location} is already a fake Grand Exchange position on world
     * {@link PlayerLocationSnapshot#PRIVACY_DECOY_WORLD} when it arrives.</p>
     *
     * <p>Also carries worn equipment and inventory. {@code gear_visibility}
     * mirrors {@code bank_privacy} from {@link #syncPrivacySettings} and gates who
     * may see equipment/inventory; the plugin always uploads and the server
     * honors the flag.</p>
     *
     * @param location      current world location (omitted when {@code null})
     * @param friends       in-game friends list names
     * @param ignores       in-game ignore list names
     * @param visibility    the player's map/online {@link PrivacySetting}
     * @param equipment     worn equipment as {@code [{slot, id, qty}, ...]}
     * @param inventory     inventory contents as {@code [{slot, id, qty}, ...]}
     * @param gearVisibility the player's bank/gear {@link PrivacySetting}, reused to gate equipment/inventory
     * @param xpPreview     non-authoritative snapshot of XP gained so far in the open
     *                      30s batch window (skill name → XP), from
     *                      {@link XpTrackerManager#peekPendingGains()}; may be empty/null.
     *                      The authoritative totals come from {@link #syncXpBatch}; the
     *                      server must not add these values to a player's XP totals.
     * @param newsChanges   news settings changed in the plugin, for the website to save
     * @param followedNews  given the reply, with news of followed players and its settings
     * @param membershipDays whole days of membership left (0 = free-to-play); omitted when {@code null}
     */
    public void sendHeartbeat(PlayerLocationSnapshot location, List<String> friends,
                              List<String> ignores, PrivacySetting visibility,
                              JsonArray equipment, JsonArray inventory, PrivacySetting gearVisibility,
                              Map<String, Integer> xpPreview, Integer membershipDays,
                              Map<String, String> newsChanges, Consumer<String> followedNews) {
        String token    = state.getVerificationCode();
        String username = state.getVerifiedUsername();

        if (token == null || token.isEmpty()) {
            return;
        }
        if (username == null || username.isEmpty()) {
            return;
        }

        JsonObject payload = new JsonObject();
        payload.addProperty("username",        username);
        payload.addProperty("visibility",      wireValue(visibility));
        payload.addProperty("gear_visibility", wireValue(gearVisibility));
        payload.add("friends",                 toJsonArray(friends));
        payload.add("ignores",                 toJsonArray(ignores));
        payload.add("equipment",               equipment != null ? equipment : new JsonArray());
        payload.add("inventory",               inventory != null ? inventory : new JsonArray());

        // Non-authoritative preview; omitted entirely when empty.
        if (xpPreview != null && !xpPreview.isEmpty()) {
            JsonObject xpPreviewJson = new JsonObject();
            for (Map.Entry<String, Integer> e : xpPreview.entrySet()) {
                xpPreviewJson.addProperty(e.getKey(), e.getValue());
            }
            payload.add("xp_preview", xpPreviewJson);
        }

        payload.addProperty("timestamp",       System.currentTimeMillis() / 1000);

        if (membershipDays != null) payload.addProperty("membership_days", membershipDays);
        payload.addProperty("followed_news", true);
        if (!newsChanges.isEmpty()) payload.add("news_settings", gson.toJsonTree(newsChanges));

        // Location is optional; omitted when unavailable.
        if (location != null) {
            payload.add("location", location.toJson());
        }

        String payloadJson = gson.toJson(payload);
        String url         = config.apiUrl() + "/plugin/heartbeat";

        RequestBody body    = RequestBody.create(JSON, payloadJson);
        Request     request = new Request.Builder()
                .url(url)
                .post(body)
                .addHeader("Authorization", "Bearer " + token)
                .addHeader("Content-Type",  "application/json")
                .addHeader("Accept",        "application/json")
                .build();

        httpClient.newCall(request).enqueue(new Callback() {
            @Override
            @SuppressWarnings("NullableProblems")
            public void onFailure(Call call, IOException e) {
                log.debug("[Heartbeat] Network failure: {}", e.getMessage());
            }

            @Override
            @SuppressWarnings("NullableProblems")
            public void onResponse(Call call, Response response) {
                try {
                    String responseBody = response.body() != null ? response.body().string() : "";
                    if (response.isSuccessful()) {
                        // The website replies with the players this account is
                        // allowed to see; cache them for the minimap overlay.
                        List<MapPlayer> players = parseVisiblePlayers(responseBody);
                        state.setVisibleMapPlayers(players);
                        // Server-controlled debug logging; anything other than an
                        // explicit `"debug_logging": true` means off.
                        RuneAlyticsLogGate.setVerbose(RuneAlyticsLogGate.parseDebugLogging(gson, responseBody));
                        followedNews.accept(responseBody);
                    } else {
                        state.uploadRefused(response.code(), responseBody);
                        log.debug("[Heartbeat] FAILED HTTP {} — {}", response.code(), responseBody);
                    }
                } catch (IOException | RuntimeException e) {
                    log.debug("[Heartbeat] Could not read response body: {}", e.getMessage());
                } finally {
                    response.close();
                }
            }
        });
    }

    /**
     * Parses the {@code players} array from a heartbeat response into the list of
     * players the local account may see on the live map. Tolerant of a missing /
     * malformed array (returns an empty list) so a bad response never throws.
     */
    private List<MapPlayer> parseVisiblePlayers(String responseBody) {
        try {
            JsonObject json = gson.fromJson(responseBody, JsonObject.class);
            if (json == null || !json.has("players") || !json.get("players").isJsonArray()) {
                return new java.util.ArrayList<>();
            }
            Type listType = new TypeToken<List<MapPlayer>>() {}.getType();
            List<MapPlayer> players = gson.fromJson(json.get("players"), listType);
            return players != null ? players : new java.util.ArrayList<>();
        } catch (RuntimeException e) {
            log.debug("[Heartbeat] Could not parse visible players: {}", e.getMessage());
            return new java.util.ArrayList<>();
        }
    }

    /** Normalizes a {@link PrivacySetting} to its lowercase wire token. */
    private static String wireValue(PrivacySetting setting) {
        return (setting != null ? setting : PrivacySetting.PUBLIC).name().toLowerCase();
    }

    /** Builds a JSON string array, tolerating a {@code null} input list. */
    private static JsonArray toJsonArray(List<String> values) {
        JsonArray arr = new JsonArray();
        if (values != null) {
            for (String v : values) {
                if (v != null && !v.isEmpty()) arr.add(v);
            }
        }
        return arr;
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  FEATURE FLAGS
    // ═════════════════════════════════════════════════════════════════════════

    /**
     * What the website has switched on for this player. Blocking.
     *
     * @return {@code null} when the website gave no usable answer; keep the last known flags then
     */
    public Map<String, Boolean> fetchFeatureFlags(String username) {
        HttpUrl url = Objects.requireNonNull(HttpUrl.parse(config.apiUrl() + "/plugin/features"))
                .newBuilder()
                .addQueryParameter("username", username.toLowerCase())
                .build();

        Request request = new Request.Builder()
                .url(url)
                .addHeader("Accept",               "application/json")
                .addHeader("X-RuneAlytics-Client", "RuneLite")
                .get()
                .build();

        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                log.debug("Feature-flag request failed: HTTP {}", response.code());
                return null;
            }

            String     body = response.body() != null ? response.body().string() : "";
            JsonObject json = gson.fromJson(body, JsonObject.class);

            if (json == null || !json.has("flags") || !json.get("flags").isJsonObject()) {
                log.debug("Feature-flag response missing or invalid 'flags' object");
                return null;
            }

            Type                 mapType = new TypeToken<Map<String, Boolean>>() {}.getType();
            Map<String, Boolean> flags   = gson.fromJson(json.get("flags"), mapType);

            return flags;
        } catch (IOException e) {
            log.debug("Failed to fetch feature flags for {}: {}", username, e.getMessage());
            return null;
        } catch (com.google.gson.JsonSyntaxException e) {
            // Malformed body / unexpected JSON shape must not bubble out of the
            // 60s feature-flag poll or the login executor task.
            log.debug("Feature-flag response was not valid JSON for {}: {}", username, e.getMessage());
            return null;
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  VERIFICATION
    // ═════════════════════════════════════════════════════════════════════════

    /**
     * Checks whether {@code token} is a valid verification code for {@code osrsRsn}.
     *
     * @return {@code true} if the server confirms verification
     */
    public boolean verifyToken(String token, String osrsRsn) throws IOException {
        return verifyTokenWithDetail(token, osrsRsn) == null;
    }

    /**
     * Like {@link #verifyToken} but returns the server's human-readable error
     * message on failure instead of a plain boolean, so the UI can show the
     * exact reason rather than a generic fallback string.
     *
     * @return {@code null} on success; a non-empty error string when the website rejects the code
     * @throws IOException when the website couldn't check it now; a saved login must be kept then
     */
    public String verifyTokenWithDetail(String token, String osrsRsn) throws IOException {
        if (token == null || token.isEmpty()) {
            return "No verification code provided.";
        }

        String normCode = token.trim().toUpperCase();
        String normRsn  = (osrsRsn != null) ? osrsRsn.trim().toLowerCase() : "";

        JsonObject payload = new JsonObject();
        payload.addProperty("verification_code", normCode);
        if (!normRsn.isEmpty())
            payload.addProperty("osrs_rsn", normRsn);

        RequestBody body    = RequestBody.create(JSON, gson.toJson(payload));
        Request     request = new Request.Builder()
                .url(config.apiUrl() + "/verify-runelite")
                .post(body)
                .addHeader("Content-Type", "application/json")
                .addHeader("Accept",       "application/json")
                .build();

        try (Response response = httpClient.newCall(request).execute()) {
            String responseBody = response.body() != null ? response.body().string() : "";
            if (response.isSuccessful()) return null;

            // Surface the server's own message so the user sees the real reason.
            String serverMsg = RuneAlyticsJson.extractMessage(responseBody);
            String error = (serverMsg != null && !serverMsg.isEmpty())
                    ? serverMsg
                    : "Verification failed (HTTP " + response.code() + ").";
            String contentType = response.header("Content-Type", "");
            boolean htmlPage = (contentType != null
                    && contentType.toLowerCase(java.util.Locale.ROOT).contains("text/html"))
                    || responseBody.trim().startsWith("<");
            if (RuneAlyticsHttp.isTemporary(response.code()) || htmlPage) throw new IOException(error);
            return error;
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  BANK SYNC
    // ═════════════════════════════════════════════════════════════════════════

    public boolean syncBankData(String token, JsonObject bankData) throws IOException {
        RequestBody body    = RequestBody.create(JSON, gson.toJson(bankData));
        Request     request = new Request.Builder()
                .url(config.apiUrl() + "/bank/sync")
                .post(body)
                .addHeader("Authorization", "Bearer " + token)
                .build();

        try (Response response = httpClient.newCall(request).execute()) {
            if (response.isSuccessful()) {
                return true;
            }
            state.uploadRefused(response.code(), response.body() != null ? response.body().string() : "");
            log.debug("Failed to sync bank data. Status: {}", response.code());
            return false;
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  CLAN SYNC
    // ═════════════════════════════════════════════════════════════════════════

    /**
     * Sends the full clan roster to {@code /plugin/clan/members}, then the player's own rank to
     * {@code /plugin/clan}. Blocking: call from the executor.
     *
     * @param roster from {@link ClanRosterSync#next}
     * @return whether the website stored the roster
     */
    public boolean syncClanRoster(JsonObject roster) {
        long now = System.currentTimeMillis() / 1000;
        JsonObject members = new JsonObject();
        members.add("clan_name",    roster.get("clan_name"));
        members.add("member_count", roster.get("member_count"));
        members.add("members",      roster.get("members"));
        if (!postClan("/plugin/clan/members", members, now)) return false;

        JsonObject clan = new JsonObject();
        clan.add("clan_name",        roster.get("clan_name"));
        clan.add("player_rank",      roster.get("player_rank"));
        clan.add("member_count",     roster.get("member_count"));
        clan.addProperty("joined_at",   roster.has("joined_at") ? roster.get("joined_at").getAsLong() : now);
        clan.addProperty("last_update", now);
        JsonObject own = new JsonObject();
        own.add("clan", clan);
        return postClan("/plugin/clan", own, now);
    }

    /**
     * Sends one automatic screenshot. Blocks: call it on the web worker.
     *
     * @return null when it is saved, "" when it may work later, otherwise why the website refused it
     */
    String sendScreenshot(String token, String kind, String caption, byte[] jpg) {
        Request request = new Request.Builder()
                .url(config.apiUrl() + "/plugin/v1/accounts/me/screenshots")
                .post(new MultipartBody.Builder().setType(MultipartBody.FORM)
                        .addFormDataPart("kind", kind)
                        .addFormDataPart("caption", caption)
                        .addFormDataPart("image", "screenshot.jpg", RequestBody.create(MediaType.parse("image/jpeg"), jpg))
                        .build())
                .addHeader("Authorization", "Bearer " + token)
                .addHeader("Accept",        "application/json")
                .build();
        try (Response response = httpClient.newCall(request).execute()) {
            if (response.isSuccessful()) return null;
            log.debug("[Screenshot] FAILED HTTP {}", response.code());
            if (RuneAlyticsHttp.isTemporary(response.code())) return "";
            String reason = RuneAlyticsJson.extractMessage(response.body() != null ? response.body().string() : "");
            return reason == null || reason.isEmpty() ? "it answered with error " + response.code() : reason;
        } catch (IOException e) {
            log.debug("[Screenshot] Network failure: {}", e.getMessage());
            return "";
        }
    }

    private boolean postClan(String path, JsonObject payload, long now) {
        String token    = state.getVerificationCode();
        String username = state.getVerifiedUsername();
        if (token == null || token.isEmpty() || username == null || username.isEmpty()) return false;

        payload.addProperty("username",  username);
        payload.addProperty("timestamp", now);
        Request request = new Request.Builder()
                .url(config.apiUrl() + path)
                .post(RequestBody.create(JSON, gson.toJson(payload)))
                .addHeader("Authorization", "Bearer " + token)
                .addHeader("Accept",        "application/json")
                .build();
        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                String body = response.body() != null ? response.body().string() : "";
                state.uploadRefused(response.code(), body);
                log.debug("[Clan] {} FAILED HTTP {}", path, response.code());
            }
            return response.isSuccessful();
        } catch (IOException e) {
            log.debug("[Clan] {} network failure: {}", path, e.getMessage());
            return false;
        }
    }
}
