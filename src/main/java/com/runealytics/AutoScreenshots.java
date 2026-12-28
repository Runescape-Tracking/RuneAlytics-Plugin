package com.runealytics;

import lombok.extern.slf4j.Slf4j;
import net.runelite.api.ChatMessageType;
import net.runelite.api.Client;
import net.runelite.api.Experience;
import net.runelite.api.GameState;
import net.runelite.api.ScriptID;
import net.runelite.api.Skill;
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
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Sends a picture of a big drop, a pet, a new collection log item or a level to the player's own RuneAlytics profile,
 * where only they can see it until they share it. Off unless the player turns it on.
 *
 * <p>Never in the Wilderness (it would show where the player is) or with a bank or bank PIN
 * open. The chat box and private messages are painted over before the picture leaves the client.</p>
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

    /** What happened since the last picture: things in the same moment share one. */
    private final Set<String> waiting = new LinkedHashSet<>();
    private boolean waitingDrop;
    /** The last drop that was photographed; its kill is reported again when its count arrives. */
    private LootStorageData.KillRecord lastKill;
    private String lastItem;
    private boolean popup;
    /** The website's last refusal, told once until a picture is saved again. */
    private volatile String told;

    // ── What to photograph ────────────────────────────────────────────────────

    @Override
    public void onLootUpdated(BossKillStats stats, LootStorageData.KillRecord kill) {
        if (!config.screenshots() || !config.screenshotDrops()
                || System.currentTimeMillis() - kill.getTimestamp() > FRESH_MS) return;
        LootStorageData.DropRecord best = new ArrayList<>(kill.getDrops()).stream()
                .max(Comparator.comparingLong(LootStorageData.DropRecord::getTotalValue)).orElse(null);
        if (best == null || best.getTotalValue() < config.screenshotMinValue()) return;
        synchronized (this) {
            if (lastKill == kill) return;
            lastKill = kill;
            lastItem = best.getItemName();
        }
        request(true, (best.getQuantity() > 1 ? best.getQuantity() + " x " : "") + best.getItemName()
                + " (" + FollowedNews.shortGp(best.getTotalValue()) + " GP) from " + stats.getNpcName());
    }

    @Override
    public void onDataRefresh() {
        // Loaded history: nothing on the screen.
    }

    void onPet(String from) {
        if (config.screenshotPets()) request(true, "New pet" + (from == null ? "" : " from " + from));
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
        synchronized (this) {
            if (item.equalsIgnoreCase(lastItem)) return;
        }
        if (config.screenshotCollectionLog()) request(true, "New in the collection log: " + item);
    }

    void onXp(Skill skill, int before, int after) {
        if (!config.screenshotLevels()) return;
        int level = Experience.getLevelForXp(after);
        if (level <= Experience.MAX_REAL_LEVEL && level >= config.screenshotMinLevel()
                && level > Experience.getLevelForXp(before)) request(false, "Level " + level + " " + skill.getName());
    }

    private synchronized void request(boolean drop, String text) {
        if (!config.screenshots() || !state.isScreenshotsEnabled() || !state.isVerified()) return;
        waitingDrop |= drop;
        if (waiting.add(text) && waiting.size() == 1)
            executor.schedule(() -> clientThread.invokeLater(this::take), DELAY_MS, TimeUnit.MILLISECONDS);
    }

    // ── Taking it (client thread) ─────────────────────────────────────────────

    private void take() {
        final String caption;
        final String kind;
        synchronized (this) {
            String mode = state.getCurrentGameMode();
            String text = String.join(" + ", waiting) + ("leagues".equals(mode) || "deadman".equals(mode) ? " (" + mode + ")" : "");
            caption = text.length() > 200 ? text.substring(0, 200) : text;
            kind = waitingDrop ? "drop" : "achievement";
            waiting.clear();
            waitingDrop = false;
        }
        drawManager.requestNextFrameListener(frame -> {
            final String token = state.getVerificationCode();
            if (token == null || !state.isVerified() || !allowedNow()) return;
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

    private boolean allowedNow() {
        return client.getGameState() == GameState.LOGGED_IN && identity.canSync()
                && client.getVarbitValue(VarbitID.INSIDE_WILDERNESS) != 1
                && !visible(client.getWidget(InterfaceID.BANKPIN_KEYPAD, 0))
                && !visible(client.getWidget(InterfaceID.BANKMAIN, 0))
                && !visible(client.getWidget(InterfaceID.SHARED_BANK, 0));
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
        if (visible(box) && box.getBounds() != null) areas.add(box.getBounds());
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
        int w = frame.getWidth(null);
        int h = frame.getHeight(null);
        double scale = Math.min(1, (double) LONGEST_SIDE / Math.max(w, h));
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
