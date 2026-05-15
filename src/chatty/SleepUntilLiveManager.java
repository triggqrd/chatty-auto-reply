package chatty;

import chatty.AutoReplyManager.AutoReplyConfig;
import chatty.util.StringUtil;
import chatty.util.settings.Settings;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.swing.SwingUtilities;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.JSONValue;

/**
 * Manages "sleep until live" mode: polls the Twitch API for configured
 * streamers and, when one goes live, activates the paired auto-reply profile.
 * When the streamer goes offline the profile is deactivated and the manager
 * returns to idle polling.
 *
 * <p>Polling runs on a background daemon thread at the same cadence whether
 * Chatty is foregrounded or minimized — the whole point of the feature is to
 * react quickly when a streamer goes live, and the Helix /streams call is
 * cheap enough that there's no reason to throttle it while minimized.
 */
public class SleepUntilLiveManager {

    private static final Logger LOGGER = Logger.getLogger(SleepUntilLiveManager.class.getName());

    public static final String SETTING_PAIRS = "sleepUntilLivePairs";
    public static final String SETTING_ENABLED = "sleepUntilLiveEnabled";

    /** How often (seconds) to check whether a configured streamer is live. */
    private static final long ACTIVE_POLL_INTERVAL_SECONDS = 60L;

    /**
     * Minimized poll interval. Kept equal to the active interval so we don't
     * miss a streamer going live just because the UI is hidden — users were
     * having to maximize Chatty to force an immediate poll.
     */
    private static final long SUSPENDED_POLL_INTERVAL_SECONDS = 60L;

    /** Short initial delay so the app is fully initialized before the first poll. */
    private static final long INITIAL_DELAY_SECONDS = 10L;

    private final TwitchClient client;
    private final AutoReplyManager autoReplyManager;
    private final Settings settings;

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "SleepUntilLivePoller");
        t.setDaemon(true);
        return t;
    });

    private final Object lock = new Object();
    private final Object schedulerLock = new Object();
    private List<StreamerProfilePair> pairs = new ArrayList<>();
    private boolean enabled = false;
    private volatile boolean suspended = false;
    private volatile boolean shutdown = false;
    private ScheduledFuture<?> pollTask;

    /** Which streamer's pair is currently live and has activated auto-reply, or null. */
    private String activatedStreamer = null;

    private final List<Listener> listeners = new CopyOnWriteArrayList<>();

    public SleepUntilLiveManager(TwitchClient client, AutoReplyManager autoReplyManager, Settings settings) {
        this.client = Objects.requireNonNull(client);
        this.autoReplyManager = Objects.requireNonNull(autoReplyManager);
        this.settings = Objects.requireNonNull(settings);
        loadFromSettings();
        schedulePolling(INITIAL_DELAY_SECONDS);
    }

    // -------------------------------------------------------------------------
    // Public API

    public void addListener(Listener listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    public void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    /**
     * Applies a new configuration and immediately triggers a poll to
     * react to any changes.
     */
    public void applyConfig(Config config) {
        synchronized (lock) {
            this.enabled = config.enabled;
            this.pairs = new ArrayList<>(config.pairs);
        }
        saveToSettings(config);
        scheduler.schedule(this::pollSafely, 2L, TimeUnit.SECONDS);
    }

    public Config getConfig() {
        synchronized (lock) {
            return new Config(enabled, new ArrayList<>(pairs));
        }
    }

    public void setSuspended(boolean suspended) {
        if (this.suspended == suspended) {
            return;
        }
        this.suspended = suspended;
        schedulePolling(suspended ? currentPollIntervalSeconds() : 2L);
    }

    /**
     * Returns a human-readable status string suitable for the system tray
     * tooltip and status menu item.
     */
    public String getStatusText() {
        synchronized (lock) {
            if (!enabled || pairs.isEmpty()) {
                return "Sleep-Until-Live: disabled";
            }
            if (activatedStreamer != null) {
                return "Watching: " + activatedStreamer;
            }
            StringBuilder sb = new StringBuilder("Monitoring: ");
            for (int i = 0; i < pairs.size(); i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                sb.append(pairs.get(i).streamer);
            }
            return sb.toString();
        }
    }

    public void shutdown() {
        shutdown = true;
        synchronized (schedulerLock) {
            if (pollTask != null) {
                pollTask.cancel(false);
                pollTask = null;
            }
        }
        scheduler.shutdownNow();
    }

    // -------------------------------------------------------------------------
    // Polling and activation

    private long currentPollIntervalSeconds() {
        return suspended ? SUSPENDED_POLL_INTERVAL_SECONDS : ACTIVE_POLL_INTERVAL_SECONDS;
    }

    private void schedulePolling(long initialDelaySeconds) {
        synchronized (schedulerLock) {
            if (shutdown) {
                return;
            }
            if (pollTask != null) {
                pollTask.cancel(false);
            }
            pollTask = scheduler.scheduleWithFixedDelay(
                    this::pollSafely,
                    initialDelaySeconds,
                    currentPollIntervalSeconds(),
                    TimeUnit.SECONDS);
        }
    }

    private void pollSafely() {
        try {
            poll();
        } catch (Exception ex) {
            LOGGER.log(Level.WARNING, "Sleep-Until-Live poll failed", ex);
        }
    }

    private void poll() {
        boolean isEnabled;
        List<StreamerProfilePair> currentPairs;
        String currentlyActivated;
        synchronized (lock) {
            isEnabled = enabled;
            currentPairs = new ArrayList<>(pairs);
            currentlyActivated = activatedStreamer;
        }

        if (!isEnabled || currentPairs.isEmpty()) {
            if (currentlyActivated != null) {
                deactivate();
            }
            return;
        }

        // Check configured streamers in order; first live one wins.
        for (StreamerProfilePair pair : currentPairs) {
            if (isStreamerLive(pair.streamer)) {
                if (!pair.streamer.equals(currentlyActivated)) {
                    activate(pair);
                }
                else {
                    // Already activated — but the join may have silently
                    // failed earlier (e.g. IRC was mid-reconnect under
                    // low-power backoff, so joinChannel returned a
                    // NOT_REGISTERED error and never retried). Re-issue the
                    // join if the channel isn't open yet.
                    String channel = "#" + pair.streamer;
                    if (!client.isChannelOpen(channel)) {
                        LOGGER.log(Level.INFO,
                                "Sleep-Until-Live: retrying join for {0}",
                                pair.streamer);
                        SwingUtilities.invokeLater(() -> client.joinChannel(channel));
                    }
                }
                return;
            }
        }

        // None are live.
        if (currentlyActivated != null) {
            deactivate();
        }
    }

    private void activate(StreamerProfilePair pair) {
        LOGGER.log(Level.INFO, "Sleep-Until-Live: {0} is live, activating profile {1}",
                new Object[]{pair.streamer, pair.profileId});
        synchronized (lock) {
            activatedStreamer = pair.streamer;
        }
        SwingUtilities.invokeLater(() -> {
            AutoReplyConfig config = autoReplyManager.getConfig();
            config.setActiveProfileId(pair.profileId);
            config.setEnabled(true);
            autoReplyManager.applyConfig(config);
            client.joinChannel("#" + pair.streamer);
        });
        notifyListeners();
    }

    private void deactivate() {
        String was;
        synchronized (lock) {
            was = activatedStreamer;
            activatedStreamer = null;
        }
        if (was != null) {
            LOGGER.log(Level.INFO, "Sleep-Until-Live: {0} went offline, deactivating auto-reply", was);
            SwingUtilities.invokeLater(() -> {
                AutoReplyConfig config = autoReplyManager.getConfig();
                config.setEnabled(false);
                autoReplyManager.applyConfig(config);
            });
            notifyListeners();
        }
    }

    private void notifyListeners() {
        notifyListeners(getStatusText());
    }

    private void notifyListeners(String status) {
        for (Listener l : listeners) {
            try {
                l.sleepUntilLiveStatusChanged(status);
            } catch (Exception ex) {
                LOGGER.log(Level.WARNING, "Error notifying sleep-until-live listener", ex);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Twitch API query

    /**
     * Queries the Helix streams endpoint to determine whether {@code streamer}
     * is currently live.  Returns {@code false} on any error (no token, HTTP
     * error, parse failure) so the caller treats it as not-live rather than
     * throwing.
     */
    private boolean isStreamerLive(String streamer) {
        String token = settings.getString("token");
        if (StringUtil.isNullOrEmpty(token)) {
            LOGGER.fine("Sleep-Until-Live: no OAuth token set, skipping poll");
            return false;
        }
        HttpURLConnection conn = null;
        try {
            URL url = new URL("https://api.twitch.tv/helix/streams?user_login=" + streamer);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Client-ID", Chatty.CLIENT_ID);
            conn.setRequestProperty("Authorization", "Bearer " + token);
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);
            int code = conn.getResponseCode();
            if (code == 200) {
                StringBuilder sb = new StringBuilder();
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), "UTF-8"))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        sb.append(line);
                    }
                }
                Object parsed = JSONValue.parse(sb.toString());
                if (parsed instanceof JSONObject) {
                    Object data = ((JSONObject) parsed).get("data");
                    return data instanceof JSONArray && !((JSONArray) data).isEmpty();
                }
            } else {
                Level level = (code == 401 || code == 403) ? Level.WARNING : Level.FINE;
                LOGGER.log(level, "Sleep-Until-Live: HTTP {0} checking {1}", new Object[]{code, streamer});
                if (code == 401 || code == 403) {
                    notifyListeners("Sleep-Until-Live: auth error (HTTP " + code + ") \u2014 check OAuth token");
                }
            }
        } catch (Exception ex) {
            LOGGER.log(Level.WARNING, "Sleep-Until-Live: error checking " + streamer, ex);
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
        return false;
    }

    // -------------------------------------------------------------------------
    // Settings persistence

    private void loadFromSettings() {
        @SuppressWarnings("unchecked")
        Collection<Object> rawPairs = settings.getList(SETTING_PAIRS);
        boolean isEnabled = settings.getBoolean(SETTING_ENABLED);
        synchronized (lock) {
            pairs = parsePairs(rawPairs);
            enabled = isEnabled;
        }
    }

    private void saveToSettings(Config config) {
        List<Object> data = new ArrayList<>();
        for (StreamerProfilePair pair : config.pairs) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("streamer", pair.streamer);
            m.put("profileId", pair.profileId);
            data.add(m);
        }
        settings.putList(SETTING_PAIRS, data);
        settings.setSettingChanged(SETTING_PAIRS);
        settings.setBoolean(SETTING_ENABLED, config.enabled);
    }

    private static List<StreamerProfilePair> parsePairs(Collection<Object> raw) {
        List<StreamerProfilePair> result = new ArrayList<>();
        if (raw == null) {
            return result;
        }
        for (Object item : raw) {
            if (!(item instanceof Map)) {
                continue;
            }
            Map<?, ?> map = (Map<?, ?>) item;
            String streamer = normalizeStr(map.get("streamer"));
            String profileId = normalizeStr(map.get("profileId"));
            if (!StringUtil.isNullOrEmpty(streamer) && !StringUtil.isNullOrEmpty(profileId)) {
                result.add(new StreamerProfilePair(streamer, profileId));
            }
        }
        return result;
    }

    private static String normalizeStr(Object value) {
        if (value == null) {
            return null;
        }
        String s = value.toString().trim();
        return s.isEmpty() ? null : s;
    }

    // -------------------------------------------------------------------------
    // Data types

    public static final class StreamerProfilePair {
        /** Lowercase Twitch login name. */
        public final String streamer;
        /** UUID of the AutoReplyProfile to activate. */
        public final String profileId;

        public StreamerProfilePair(String streamer, String profileId) {
            this.streamer = streamer.toLowerCase(Locale.ENGLISH).trim();
            this.profileId = Objects.requireNonNull(profileId);
        }
    }

    public static final class Config {
        public final boolean enabled;
        public final List<StreamerProfilePair> pairs;

        public Config(boolean enabled, List<StreamerProfilePair> pairs) {
            this.enabled = enabled;
            this.pairs = Collections.unmodifiableList(new ArrayList<>(pairs));
        }
    }

    public interface Listener {
        void sleepUntilLiveStatusChanged(String status);
    }
}
