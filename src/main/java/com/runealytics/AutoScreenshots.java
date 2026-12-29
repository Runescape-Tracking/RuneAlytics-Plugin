package com.runealytics;

import lombok.extern.slf4j.Slf4j;
import net.runelite.api.ChatMessageType;
import net.runelite.api.Client;
import net.runelite.api.Experience;
import net.runelite.api.GameState;
import net.runelite.api.ScriptID;
import net.runelite.api.Skill;
import net.runelite.api.WorldType;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.gameval.VarClientID;
import net.runelite.api.gameval.VarbitID;
import net.runelite.api.widgets.Widget;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.chat.ChatMessageManager;
import net.runelite.client.chat.QueuedMessage;
import net.runelite.client.ui.DrawManager;
import net.runelite.client.util.Text;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import javax.inject.Inject;
import javax.inject.Singleton;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.Image;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Sends a picture of a big drop, a pet, a new collection log item or a level to the player's own RuneAlytics profile,
 * where only they can see it until they share it. Off unless the player turns it on.
 *
 * <p>Never where players can be attacked (it would show where the player is) or with a bank or
 * bank PIN open. The chat box and private messages are painted over before the picture leaves the client.</p>
 */
@Slf4j
@Singleton
public class AutoScreenshots implements LootTrackerUpdateListener {
    /** About a game tick: the drop is on the ground and the reward window is drawn by then. */
    static final long DELAY_MS = 700;
    /** Loot older than this is history being loaded or corrected, not a drop on the screen. */
    static final long FRESH_MS = 10_000;
    static final int LONGEST_SIDE = 1600;
    static final int MAX_BYTES = 900 * 1024;
    private static final int TRIES = 3;
    /** How long an item stays "already in a picture": it may be picked up, or its pop-up shown, later. */
    private static final long COVERED_MS = TimeUnit.MINUTES.toMillis(10);
    /** Nothing is photographed while one of these is open. */
    private static final int[] PRIVATE_WINDOWS = {InterfaceID.BANKPIN_KEYPAD, InterfaceID.BANKPIN_SETTINGS, InterfaceID.BANKMAIN,
            InterfaceID.SHARED_BANK, InterfaceID.BANK_DEPOSITBOX, InterfaceID.SEED_VAULT};
    /** How the game tells a new item: in the chat box or in a pop-up, as the player chose in the game's settings. */
    private static final String LOG_CHAT = "New item added to your collection log:";
    private static final String LOG_POPUP = "New item:";

    @Inject private Client client;
    @Inject private ClientThread clientThread;
    @Inject private RunealyticsConfig config;
    @Inject private RuneAlyticsState state;
    @Inject private CurrentPlayerIdentityService identity;
    @Inject private RunealyticsApiClient api;
    @Inject private DrawManager drawManager;
    @Inject private ChatMessageManager chat;
    @Inject private ScheduledExecutorService executor;
    @Inject private WebWorker webWorker;

    /** What happened since the last picture: things in the same moment share one. The value ends the text, once it is known. */
    private final Map<String, Supplier<String>> waiting = new LinkedHashMap<>();
    /** The kills and items in {@link #waiting}. */
    private final Set<String> waitingFor = new HashSet<>();
    private boolean waitingDrop;
    /** Kills and items that are in a picture, and when: both are reported more than once. */
    private final Map<String, Long> covered = new HashMap<>();
    /** The login of the character all of the above belongs to. */
    private String owner;
    private boolean popup;
    /** The website's last refusal, told once until a picture is saved again. */
    private volatile String told;

    // ── What to photograph ────────────────────────────────────────────────────

    @Override
    public void onLootUpdated(BossKillStats stats, LootStorageData.KillRecord kill) {
        // No kill: only a count was announced. Skilling: something the player made or gathered.
        if (kill == null || !config.screenshots() || !config.screenshotDrops()
                || System.currentTimeMillis() - Math.max(kill.getTimestamp(), kill.getLootAt()) > FRESH_MS
                || stats.getNpcName().startsWith(LootTrackerManager.SKILLING_PREFIX)) return;
        String key = "kill " + (kill.getEventId() != null ? kill.getEventId() : System.identityHashCode(kill));
        List<String> covers = new ArrayList<>(List.of(key));
        LootStorageData.DropRecord best = null;
        for (LootStorageData.DropRecord drop : new ArrayList<>(kill.getDrops())) {
            if (drop.getTotalValue() < config.screenshotMinValue()) continue;
            covers.add(itemKey(drop.getItemName()));
            if (best == null || drop.getTotalValue() > best.getTotalValue()) best = drop;
        }
        if (best == null) return;
        request(true, (best.getQuantity() > 1 ? best.getQuantity() + " x " : "") + best.getItemName()
                + " (" + FollowedNews.shortGp(best.getTotalValue()) + " GP) from " + stats.getNpcName(), () -> "", covers);
    }

    private static String itemKey(String name) {
        return "item " + (name == null ? "" : name.toLowerCase(Locale.ROOT));
    }

    @Override
    public void onDataRefresh() {
        // Loaded history: nothing on the screen.
    }

    /** @param from asked when the picture is taken: the message comes before the kill's loot */
    void onPet(Supplier<String> from) {
        if (config.screenshotPets()) request(true, "New pet", () -> from.get() == null ? "" : " from " + from.get(), List.of());
    }

    void onGameMessage(String message) {
        String text = Text.removeTags(message);
        if (text.startsWith(LOG_CHAT)) onNewLogItem(text.substring(LOG_CHAT.length()).trim());
    }

    /** The pop-up's text is set between these two scripts. */
    void onScript(int id) {
        if (id == ScriptID.NOTIFICATION_START) popup = true;
        else if (id == ScriptID.NOTIFICATION_DELAY && popup) {
            popup = false;
            String text = Text.removeTags(client.getVarcStrValue(VarClientID.NOTIFICATION_MAIN));
            if ("Collection log".equalsIgnoreCase(client.getVarcStrValue(VarClientID.NOTIFICATION_TITLE)) && text.startsWith(LOG_POPUP))
                onNewLogItem(text.substring(LOG_POPUP.length()).trim());
        }
    }

    /** Whatever it is worth. The game tells it when the item is picked up, so a big drop may have its picture already. */
    private void onNewLogItem(String item) {
        if (config.screenshotCollectionLog()) request(true, "New in the collection log: " + item, () -> "", List.of(itemKey(item)));
    }

    void onXp(Skill skill, int before, int after) {
        if (!config.screenshotLevels()) return;
        int level = Math.min(Experience.MAX_REAL_LEVEL, Experience.getLevelForXp(after));
        if (level >= config.screenshotMinLevel() && level > Experience.getLevelForXp(before))
            request(false, "Level " + level + " " + skill.getName(), () -> "", List.of());
    }

    /** @param covers the kill or item it is about, then what else is in the picture */
    private synchronized void request(boolean drop, String text, Supplier<String> ending, List<String> covers) {
        String token = state.getVerificationCode();
        if (!mayUpload(token)) return;
        if (!token.equals(owner)) {
            // Another character: nothing of the last one goes to this one's profile.
            waiting.clear();
            waitingFor.clear();
            covered.clear();
            waitingDrop = false;
            owner = token;
        }
        if (!covers.isEmpty()) {
            Long when = covered.get(covers.get(0));
            if (waitingFor.contains(covers.get(0)) || when != null && System.currentTimeMillis() - when < COVERED_MS) return;
            waitingFor.addAll(covers);
        }
        waitingDrop |= drop;
        if (waiting.put(text, ending) == null && waiting.size() == 1)
            executor.schedule(() -> clientThread.invokeLater(this::take), DELAY_MS, TimeUnit.MILLISECONDS);
    }

    /** Still switched on, and still the character with this login. */
    private boolean mayUpload(String token) {
        return token != null && config.screenshots() && state.isScreenshotsEnabled() && state.isVerified()
                && token.equals(state.getVerificationCode());
    }

    // ── Taking it (client thread) ─────────────────────────────────────────────

    private void take() {
        final String caption;
        final String kind;
        final String token;
        final Set<String> shown;
        synchronized (this) {
            if (waiting.isEmpty()) return;
            List<String> texts = new ArrayList<>();
            waiting.forEach((text, ending) -> texts.add(text + ending.get()));
            String text = String.join(" + ", texts) + worldNote();
            caption = text.length() > 200 ? text.substring(0, 200) : text;
            kind = waitingDrop ? "drop" : "achievement";
            token = owner;
            shown = new HashSet<>(waitingFor);
            long now = System.currentTimeMillis();
            covered.values().removeIf(when -> now - when > COVERED_MS);
            shown.forEach(key -> covered.put(key, now));
            waiting.clear();
            waitingFor.clear();
            waitingDrop = false;
        }
        drawManager.requestNextFrameListener(frame -> {
            if (!mayUpload(token) || !allowedNow()) {
                // No picture after all, so the same item may still get one.
                synchronized (this) {
                    covered.keySet().removeAll(shown);
                }
                return;
            }
            final Dimension game = gameSize();
            final List<Rectangle> hide = config.screenshotHideChat() ? chatAreas() : new ArrayList<>();
            webWorker.execute(() -> {
                try {
                    send(token, kind, caption, encode(frame, game, hide), 1);
                } catch (IOException | RuntimeException e) {
                    log.debug("[Screenshot] Not made: {}", e.getMessage());
                }
            });
        });
    }

    private String worldNote() {
        EnumSet<WorldType> world = client.getWorldType();
        if (world == null) return "";
        return world.contains(WorldType.SEASONAL) ? " (leagues)" : world.contains(WorldType.DEADMAN) ? " (deadman)" : "";
    }

    private boolean allowedNow() {
        for (int window : PRIVATE_WINDOWS) if (visible(client.getWidget(window, 0))) return false;
        return client.getGameState() == GameState.LOGGED_IN && identity.canSync()
                && client.getVarbitValue(VarbitID.INSIDE_WILDERNESS) != 1
                && client.getVarbitValue(VarbitID.PVP_AREA_CLIENT) != 1;
    }

    private static boolean visible(Widget w) {
        return w != null && !w.isHidden();
    }

    /** The size widgets are placed in; the picture is larger or smaller with stretched mode or display scaling. */
    private Dimension gameSize() {
        Dimension real = client.isStretchedEnabled() ? client.getRealDimensions() : null;
        return real != null ? real : new Dimension(client.getCanvasWidth(), client.getCanvasHeight());
    }

    private List<Rectangle> chatAreas() {
        List<Rectangle> areas = new ArrayList<>();
        Widget box = client.getWidget(InterfaceID.Chatbox.UNIVERSE);
        // The game's level-up message takes the place of the chat, so then there is nothing to hide.
        boolean levelUp = visible(client.getWidget(InterfaceID.LevelupDisplay.UNIVERSE))
                && !visible(client.getWidget(InterfaceID.Chatbox.CHATDISPLAY));
        if (!levelUp && visible(box) && box.getBounds() != null) areas.add(box.getBounds());
        addText(client.getWidget(InterfaceID.PmChat.CONTAINER), areas);
        return areas;
    }

    /** Split private chat lies over the game: only its lines are covered. */
    private static void addText(Widget w, List<Rectangle> areas) {
        if (!visible(w)) return;
        if (w.getText() != null && !w.getText().isEmpty() && w.getBounds() != null) areas.add(w.getBounds());
        for (Widget[] children : new Widget[][]{w.getStaticChildren(), w.getDynamicChildren(), w.getNestedChildren()})
            if (children != null) for (Widget child : children) addText(child, areas);
    }

    // ── Sending it (web worker) ───────────────────────────────────────────────

    /** A JPG without the hidden areas, small enough to upload quickly. */
    static byte[] encode(Image frame, Dimension game, List<Rectangle> hide) throws IOException {
        byte[] jpg = null;
        for (int side = LONGEST_SIDE; side > 400 && (jpg == null || jpg.length > MAX_BYTES); side = side * 3 / 4)
            jpg = encode(frame, game, hide, side);
        return jpg;
    }

    private static byte[] encode(Image frame, Dimension game, List<Rectangle> hide, int longestSide) throws IOException {
        int w = frame.getWidth(null);
        int h = frame.getHeight(null);
        double scale = Math.min(1, (double) longestSide / Math.max(w, h));
        BufferedImage out = new BufferedImage(Math.max(1, (int) (w * scale)), Math.max(1, (int) (h * scale)), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(frame, 0, 0, out.getWidth(), out.getHeight(), null);
        g.setColor(Color.BLACK);
        double sx = out.getWidth() / game.getWidth();
        double sy = out.getHeight() / game.getHeight();
        for (Rectangle r : hide)
            g.fillRect((int) (r.x * sx) - 1, (int) (r.y * sy) - 1, (int) (r.width * sx) + 3, (int) (r.height * sy) + 3);
        g.dispose();

        byte[] jpg = null;
        for (float quality = 0.85f; quality > 0.3f && (jpg == null || jpg.length > MAX_BYTES); quality -= 0.15f)
            jpg = jpg(out, quality);
        return jpg;
    }

    private static byte[] jpg(BufferedImage image, float quality) throws IOException {
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpg").next();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ImageOutputStream stream = ImageIO.createImageOutputStream(bytes)) {
            ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(quality);
            writer.setOutput(stream);
            writer.write(null, new IIOImage(image, null, null), param);
        } finally {
            writer.dispose();
        }
        return bytes.toByteArray();
    }

    private void send(String token, String kind, String caption, byte[] jpg, int attempt) {
        if (!mayUpload(token)) return;   // switched off, unlinked or logged out since
        String refusal = api.sendScreenshot(token, kind, caption, jpg);
        if (refusal == null) {
            told = null;
            say("Screenshot saved on RuneAlytics, only you can see it: " + caption);
        } else if (refusal.isEmpty()) {
            if (attempt < TRIES)
                webWorker.schedule(() -> send(token, kind, caption, jpg, attempt + 1), 20L * attempt, TimeUnit.SECONDS);
        } else if (!refusal.equals(told)) {
            told = refusal;
            say("RuneAlytics didn't save your screenshot: " + refusal);
        }
    }

    private void say(String text) {
        chat.queue(QueuedMessage.builder().type(ChatMessageType.CONSOLE).runeLiteFormattedMessage(Text.escapeJagex(text)).build());
    }
}
