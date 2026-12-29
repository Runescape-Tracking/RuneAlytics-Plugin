package com.runealytics;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Request-building and response-parsing coverage for the general API client,
 * driven by a real OkHttp stack against MockWebServer. Covers verification,
 * feature flags, bank sync, and the async XP/privacy/heartbeat payloads.
 */
public class RunealyticsApiClientTest {
    private MockWebServer server;
    private RuneAlyticsState state;
    private RunealyticsApiClient client;

    @Before
    public void setUp() throws Exception {
        server = new MockWebServer();
        server.start();

        RunealyticsConfig config = org.mockito.Mockito.mock(RunealyticsConfig.class);
        org.mockito.Mockito.when(config.apiUrl()).thenReturn(server.url("/api").toString());
        org.mockito.Mockito.when(config.syncTimeout()).thenReturn(5);

        state = new RuneAlyticsState();
        state.setVerificationCode("TOKEN");
        state.setVerifiedUsername("Zezima");

        client = new RunealyticsApiClient(new OkHttpClient(), config, state, new Gson());
    }

    @After
    public void tearDown() throws Exception {
        server.shutdown();
    }

    private RecordedRequest awaitRequest() throws InterruptedException {
        RecordedRequest req = server.takeRequest(3, TimeUnit.SECONDS);
        assertNotNull("expected an HTTP request to be sent", req);
        return req;
    }

    // ── verifyTokenWithDetail ────────────────────────────────────────────────

    @Test
    public void verifyToken_noToken_returnsMessageWithoutHttpCall() throws Exception {
        assertEquals("No verification code provided.", client.verifyTokenWithDetail(null, "rsn"));
        assertEquals("No verification code provided.", client.verifyTokenWithDetail("", "rsn"));
        assertEquals(0, server.getRequestCount());
    }

    @Test
    public void verifyToken_success_returnsNullAndNormalizesPayload() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        assertNull(client.verifyTokenWithDetail("abc123", "Zezima"));

        RecordedRequest req = awaitRequest();
        assertTrue(req.getPath().endsWith("/api/verify-runelite"));
        JsonObject sent = new Gson().fromJson(req.getBody().readUtf8(), JsonObject.class);
        assertEquals("ABC123", sent.get("verification_code").getAsString());
        assertEquals("zezima", sent.get("osrs_rsn").getAsString());
    }

    @Test
    public void verifyToken_failure_returnsServerMessage() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(400).setBody("{\"message\":\"Bad code\"}"));
        assertEquals("Bad code", client.verifyTokenWithDetail("abc", "rsn"));
    }

    @Test
    public void verifyToken_failureWithoutMessage_usesHttpFallback() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(403).setBody(""));
        assertEquals("Verification failed (HTTP 403).", client.verifyTokenWithDetail("abc", "rsn"));
    }

    @Test
    public void verifyToken_busyWebsite_isNotARejectedCode() throws Exception {
        for (int code : new int[]{429, 500, 503}) {
            server.enqueue(new MockResponse().setResponseCode(code).setBody("{\"message\":\"Please wait\"}"));
            try {
                client.verifyToken("abc", "rsn");
                org.junit.Assert.fail("HTTP " + code + " must not count as a wrong code");
            } catch (java.io.IOException e) {
                assertEquals("Please wait", e.getMessage());
            }
        }
    }

    @Test
    public void verifyToken_htmlFirewallPage_isNotARejectedCode() throws Exception {
        server.enqueue(new MockResponse()
                .setResponseCode(403)
                .addHeader("Content-Type", "text/html; charset=utf-8")
                .setBody("<html><body>Access denied</body></html>"));
        try {
            client.verifyToken("abc", "rsn");
            org.junit.Assert.fail("HTML firewall 403 must not count as a wrong code");
        } catch (java.io.IOException e) {
            assertTrue(e.getMessage().contains("403"));
        }
    }

    @Test
    public void refusedUpload_isShownOncePerLogin() throws Exception {
        java.util.List<String> shown = new java.util.ArrayList<>();
        state.setLoggedIn(true);
        state.setRefusalListener(shown::add);
        for (int code : new int[]{500, 403, 401}) {
            server.enqueue(new MockResponse().setResponseCode(code).setBody("{\"message\":\"Verify again.\"}"));
            assertFalse(client.syncBankData("TOKEN", new JsonObject()));
        }
        assertEquals(Collections.singletonList("Verify again."), shown);
        state.nextSessionGeneration();
        state.uploadRefused(403, "<html>blocked</html>");
        assertEquals(1, shown.size());
        state.uploadRefused(403, "{\"message\":\"Verify again.\"}");
        assertEquals(2, shown.size());
    }

    @Test
    public void verifyToken_booleanWrapperDelegates() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        assertTrue(client.verifyToken("abc", "rsn"));

        server.enqueue(new MockResponse().setResponseCode(400).setBody("{}"));
        assertFalse(client.verifyToken("abc", "rsn"));
    }

    @Test
    public void verifyToken_omitsRsnWhenBlank() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        client.verifyTokenWithDetail("abc", "   ");

        JsonObject sent = new Gson().fromJson(awaitRequest().getBody().readUtf8(), JsonObject.class);
        assertFalse(sent.has("osrs_rsn"));
    }

    // ── fetchFeatureFlags ────────────────────────────────────────────────────

    @Test
    public void fetchFeatureFlags_success_parsesMapAndLowercasesUsername() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"flags\":{\"live_map\":true,\"beta\":false}}"));

        Map<String, Boolean> flags = client.fetchFeatureFlags("Zezima");
        assertEquals(Boolean.TRUE, flags.get("live_map"));
        assertEquals(Boolean.FALSE, flags.get("beta"));

        RecordedRequest req = awaitRequest();
        assertTrue(req.getPath().contains("username=zezima"));
    }

    @Test
    public void fetchFeatureFlags_nonSuccess_returnsNull() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(500).setBody("{}"));
        assertNull(client.fetchFeatureFlags("Zezima"));
    }

    @Test
    public void fetchFeatureFlags_missingFlagsObject_returnsNull() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{\"other\":1}"));
        assertNull(client.fetchFeatureFlags("Zezima"));
    }

    @Test
    public void fetchFeatureFlags_malformedJson_returnsNull() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("not json at all"));
        assertNull(client.fetchFeatureFlags("Zezima"));
    }

    // ── syncBankData ─────────────────────────────────────────────────────────

    @Test
    public void syncBankData_successAndFailureStatuses() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        assertTrue(client.syncBankData("tok", new JsonObject()));

        RecordedRequest req = awaitRequest();
        assertEquals("Bearer tok", req.getHeader("Authorization"));

        server.enqueue(new MockResponse().setResponseCode(500).setBody("{}"));
        assertFalse(client.syncBankData("tok", new JsonObject()));
    }

    // ── async: XP batch ──────────────────────────────────────────────────────

    private RunealyticsApiClient.XpBatchResult send(RunealyticsApiClient.XpBatch batch) throws Exception {
        java.util.concurrent.BlockingQueue<RunealyticsApiClient.XpBatchResult> got = new java.util.concurrent.LinkedBlockingQueue<>();
        client.sendXpBatch(batch, got::add);
        return got.poll(5, TimeUnit.SECONDS);
    }

    @Test
    public void xpBatch_keepsTheCharacterAndLoginItWasGainedWith() throws Exception {
        RunealyticsApiClient.XpBatch batch = client.xpBatch(Collections.singletonMap("attack", 25), Collections.singletonMap("attack", 1025));
        // Another character logs in before it is sent.
        state.playing("someone else");
        state.link("someone else", "OTHER");

        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        assertEquals(RunealyticsApiClient.XpBatchResult.COUNTED, send(batch));

        RecordedRequest req = awaitRequest();
        assertTrue(req.getPath().endsWith("/api/xp/batch"));
        assertEquals("Bearer TOKEN", req.getHeader("Authorization"));
        JsonObject sent = new Gson().fromJson(req.getBody().readUtf8(), JsonObject.class);
        assertEquals(25, sent.getAsJsonObject("xp_gains").get("attack").getAsInt());
        assertEquals(1025, sent.getAsJsonObject("xp_totals").get("attack").getAsInt());
        assertEquals("Zezima", sent.get("username").getAsString());
        assertEquals(batch.id, sent.get("batch_id").getAsString());
        assertEquals(batch.madeAt / 1000, sent.get("timestamp").getAsLong());
    }

    @Test
    public void sendXpBatch_tellsApartWhatTheWebsiteDidWithIt() throws Exception {
        RunealyticsApiClient.XpBatch batch = client.xpBatch(Collections.singletonMap("attack", 25), new HashMap<>());
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{\"batch_id\":\"" + batch.id + "\"}"));
        assertEquals(RunealyticsApiClient.XpBatchResult.COUNTED_ONCE, send(batch));
        for (int code : new int[]{500, 503, 429}) {
            server.enqueue(new MockResponse().setResponseCode(code).setBody("{}"));
            assertEquals(RunealyticsApiClient.XpBatchResult.NO_ANSWER, send(batch));
        }
        for (int code : new int[]{403, 422}) {
            server.enqueue(new MockResponse().setResponseCode(code).setBody("{}"));
            assertEquals(RunealyticsApiClient.XpBatchResult.REFUSED, send(batch));
        }
        server.shutdown();
        assertEquals(RunealyticsApiClient.XpBatchResult.NO_ANSWER, send(batch));
    }

    @Test
    public void xpBatch_isNullWhenNotLinkedOrEmpty() {
        assertNull(client.xpBatch(new HashMap<>(), new HashMap<>()));
        state.unlink();
        assertNull(client.xpBatch(Collections.singletonMap("attack", 10), new HashMap<>()));
    }

    @Test
    public void syncXpSession_reportsOnlyWhatTheWebsiteAnswered() throws Exception {
        RuneAlyticsXpSyncPayload payload = new RuneAlyticsXpSyncPayload("zezima", null, "regular", "normal", 1, 2, 3, false,
                Collections.singletonList(new RuneAlyticsXpSyncPayload.SkillEntry("attack", 3, 3, 1, 3)));
        java.util.concurrent.BlockingQueue<Boolean> got = new java.util.concurrent.LinkedBlockingQueue<>();
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        client.syncXpSession(payload, got::add);
        assertEquals(Boolean.TRUE, got.poll(5, TimeUnit.SECONDS));
        server.enqueue(new MockResponse().setResponseCode(500).setBody("{}"));
        client.syncXpSession(payload, got::add);
        assertEquals(Boolean.FALSE, got.poll(5, TimeUnit.SECONDS));
        state.unlink();
        client.syncXpSession(payload, got::add);
        assertEquals(Boolean.FALSE, got.poll(5, TimeUnit.SECONDS));
        assertEquals(2, server.getRequestCount());
    }

    // ── async: privacy ───────────────────────────────────────────────────────

    @Test
    public void syncPrivacySettings_mapsEnumsToWireTokens() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        client.syncPrivacySettings(PrivacySetting.FRIENDS, null);

        JsonObject sent = new Gson().fromJson(awaitRequest().getBody().readUtf8(), JsonObject.class);
        assertEquals("friends", sent.get("bank_privacy").getAsString());
        // null visibility defaults to public
        assertEquals("public", sent.get("player_visibility").getAsString());
    }

    // ── async: heartbeat + visible players parsing ───────────────────────────

    @Test
    public void sendHeartbeat_sendsPayloadAndCachesVisiblePlayers() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200)
                .setBody("{\"players\":[{\"username\":\"Ally\",\"world_x\":3200,"
                        + "\"world_y\":3210,\"plane\":0,\"world\":330}]}"));

        client.sendHeartbeat(null, Arrays.asList("Friend1", "", null), Collections.emptyList(),
                PrivacySetting.PRIVATE, null, null, PrivacySetting.PUBLIC,
                Collections.singletonMap("attack", 5), 12, Collections.emptyMap(), reply -> { });

        RecordedRequest req = awaitRequest();
        JsonObject sent = new Gson().fromJson(req.getBody().readUtf8(), JsonObject.class);
        assertEquals("private", sent.get("visibility").getAsString());
        // toJsonArray skips null/empty entries → only "Friend1" remains
        assertEquals(1, sent.getAsJsonArray("friends").size());
        assertEquals(5, sent.getAsJsonObject("xp_preview").get("attack").getAsInt());
        assertEquals(12, sent.get("membership_days").getAsInt());

        // The response callback caches visible players onto shared state.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (state.getVisibleMapPlayers().isEmpty() && System.nanoTime() < deadline) {
            Thread.yield();
        }
        assertEquals(1, state.getVisibleMapPlayers().size());
        assertEquals("Ally", state.getVisibleMapPlayers().get(0).getUsername());
    }

    @Test
    public void sendHeartbeat_omitsMembershipUntilItIsKnown() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));
        client.sendHeartbeat(null, Collections.emptyList(), Collections.emptyList(),
                PrivacySetting.PUBLIC, null, null, PrivacySetting.PUBLIC, null, null, Collections.emptyMap(), reply -> { });

        JsonObject sent = new Gson().fromJson(awaitRequest().getBody().readUtf8(), JsonObject.class);
        assertFalse(sent.has("membership_days"));
        assertFalse(sent.has("news_settings"));
    }

    @Test
    public void sendHeartbeat_asksForFollowedNewsAndPassesTheReplyOn() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{\"followed\":[]}"));
        java.util.concurrent.LinkedBlockingQueue<String> replies = new java.util.concurrent.LinkedBlockingQueue<>();
        client.sendHeartbeat(null, Collections.emptyList(), Collections.emptyList(),
                PrivacySetting.PUBLIC, null, null, PrivacySetting.PUBLIC, null, null,
                Collections.singletonMap("followedLevels", "false"), replies::add);

        JsonObject sent = new Gson().fromJson(awaitRequest().getBody().readUtf8(), JsonObject.class);
        assertEquals(true, sent.get("followed_news").getAsBoolean());
        assertEquals("false", sent.getAsJsonObject("news_settings").get("followedLevels").getAsString());
        assertEquals("{\"followed\":[]}", replies.poll(3, TimeUnit.SECONDS));
    }

    // ── privacy sync result (drives the Applying… / Hidden / failed states) ──

    @Test
    public void syncPrivacySettings_reportsSuccessOnlyFor2xx() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{\"status\":\"ok\"}"));
        server.enqueue(new MockResponse().setResponseCode(500).setBody("{}"));

        java.util.concurrent.LinkedBlockingQueue<Boolean> results = new java.util.concurrent.LinkedBlockingQueue<>();
        client.syncPrivacySettings(PrivacySetting.PRIVATE, PrivacySetting.PRIVATE, results::add);
        assertEquals(Boolean.TRUE, results.poll(3, TimeUnit.SECONDS));
        JsonObject sent = new Gson().fromJson(awaitRequest().getBody().readUtf8(), JsonObject.class);
        assertEquals("private", sent.get("player_visibility").getAsString());

        client.syncPrivacySettings(PrivacySetting.PRIVATE, PrivacySetting.PRIVATE, results::add);
        assertEquals(Boolean.FALSE, results.poll(3, TimeUnit.SECONDS));

        state.setVerificationCode(null);
        client.syncPrivacySettings(PrivacySetting.PRIVATE, PrivacySetting.PRIVATE, results::add);
        assertEquals("not linked: reported as not confirmed", Boolean.FALSE, results.poll(1, TimeUnit.SECONDS));
    }

    // ── clan roster ──────────────────────────────────────────────────────────

    private static JsonObject clanRoster() {
        return new Gson().fromJson("{\"clan_name\":\"Iron Legion\",\"player_rank\":\"Owner\",\"member_count\":2,\"joined_at\":1704153600,"
                + "\"members\":[{\"username\":\"Zezima\",\"rank\":\"Owner\",\"joined_at\":1704153600},{\"username\":\"Woox\",\"rank\":\"Captain\"}]}",
                JsonObject.class);
    }

    /** The website's ClanDirectoryTest posts these same two bodies. */
    @Test
    public void clanRoster_sendsTheMembersThenTheOwnRank() throws Exception {
        server.enqueue(new MockResponse().setBody("{\"status\":\"ok\"}"));
        server.enqueue(new MockResponse().setBody("{\"status\":\"ok\"}"));

        assertTrue(client.syncClanRoster(clanRoster()));

        RecordedRequest members = awaitRequest();
        assertEquals("/api/plugin/clan/members", members.getPath());
        assertEquals("Bearer TOKEN", members.getHeader("Authorization"));
        assertEquals("{\"clan_name\":\"Iron Legion\",\"member_count\":2,\"members\":[{\"username\":\"Zezima\",\"rank\":\"Owner\",\"joined_at\":1704153600},"
                + "{\"username\":\"Woox\",\"rank\":\"Captain\"}],\"username\":\"Zezima\",\"timestamp\":T}",
                members.getBody().readUtf8().replaceAll("(\"timestamp\":)\\d+", "$1T"));

        RecordedRequest own = awaitRequest();
        assertEquals("/api/plugin/clan", own.getPath());
        assertEquals("{\"clan\":{\"clan_name\":\"Iron Legion\",\"player_rank\":\"Owner\",\"member_count\":2,\"joined_at\":1704153600,\"last_update\":T},"
                + "\"username\":\"Zezima\",\"timestamp\":T}",
                own.getBody().readUtf8().replaceAll("(\"(?:timestamp|last_update)\":)\\d+", "$1T"));
    }

    @Test
    public void clanRoster_reportsFailureSoItIsRetried() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(429).setBody("{\"error\":\"rate_limited\"}"));
        assertFalse(client.syncClanRoster(clanRoster()));
        assertEquals("the own rank waits for the roster", 1, server.getRequestCount());

        server.enqueue(new MockResponse().setBody("{\"status\":\"ok\"}"));
        server.enqueue(new MockResponse().setResponseCode(500).setBody("{\"error\":\"server_error\"}"));
        assertFalse("failure on /plugin/clan must also trigger retry", client.syncClanRoster(clanRoster()));
        assertEquals(3, server.getRequestCount());

        state.setVerificationCode(null);
        assertFalse(client.syncClanRoster(clanRoster()));
        assertEquals("nothing is sent without a linked account", 3, server.getRequestCount());
    }
}
