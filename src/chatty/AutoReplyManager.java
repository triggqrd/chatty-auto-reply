package chatty;

import chatty.Helper;
import chatty.util.StringUtil;
import chatty.util.settings.SettingChangeListener;
import chatty.util.settings.Settings;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Manages auto reply configuration and ensures settings changes are propagated
 * to listeners.
 */
public class AutoReplyManager {

    private static final Logger LOGGER = Logger.getLogger(AutoReplyManager.class.getName());

    public static final String SETTING_PROFILES = "autoReplyProfiles";
    public static final String SETTING_ACTIVE_PROFILE = "autoReplyActiveProfile";
    public static final String SETTING_GLOBAL_COOLDOWN = "autoReplyGlobalCooldown";
    public static final String SETTING_SELF_IGNORE = "autoReplySelfIgnore";
    public static final String SETTING_DEFAULT_SOUND = "autoReplyDefaultSound";
    public static final String SETTING_DEFAULT_NOTIFICATION = "autoReplyDefaultNotification";
    public static final String SETTING_ENABLED = "autoReplyEnabled";
    public static final String SETTING_SEQUENTIAL_PROGRESS = "autoReplySequentialProgress";
    private static final String SEQUENTIAL_KEY_SEPARATOR = "|";
    private static final String FOLLOW_UP_TRIGGER_SUFFIX = "#followup";
    private static final String SEQUENTIAL_PROGRESS_INDEX = "index";
    private static final String SEQUENTIAL_PROGRESS_REPLY = "reply";

    private final Settings settings;
    private final Object lock = new Object();
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private final List<SequentialProgressListener> sequentialProgressListeners = new CopyOnWriteArrayList<>();

    private AutoReplyConfig currentConfig = new AutoReplyConfig();
    private boolean suppressReload;

    public AutoReplyManager(Settings settings) {
        this.settings = settings;
        this.settings.addSettingChangeListener(new SettingChangeListener() {
            @Override
            public void settingChanged(String setting, int type, Object value) {
                if (isManagedSetting(setting)) {
                    synchronized (lock) {
                        if (suppressReload) {
                            return;
                        }
                    }
                    reloadFromSettings();
                }
            }
        });
        reloadFromSettings();
    }

    private boolean isManagedSetting(String setting) {
        return SETTING_PROFILES.equalsIgnoreCase(setting)
                || SETTING_ACTIVE_PROFILE.equalsIgnoreCase(setting)
                || SETTING_GLOBAL_COOLDOWN.equalsIgnoreCase(setting)
                || SETTING_SELF_IGNORE.equalsIgnoreCase(setting)
                || SETTING_DEFAULT_SOUND.equalsIgnoreCase(setting)
                || SETTING_DEFAULT_NOTIFICATION.equalsIgnoreCase(setting)
                || SETTING_ENABLED.equalsIgnoreCase(setting);
    }

    public void addListener(Listener listener) {
        listeners.add(listener);
    }

    public void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    public AutoReplyConfig getConfig() {
        synchronized (lock) {
            return currentConfig.copy();
        }
    }

    public SequentialProgress getSequentialProgress(String channel, String triggerId) {
        String key = buildSequentialKey(channel, triggerId);
        if (StringUtil.isNullOrEmpty(key)) {
            return new SequentialProgress(0, null);
        }
        synchronized (lock) {
            Map<String, Object> progress = getSequentialProgressMap();
            SequentialProgress value = parseSequentialProgress(progress.get(key));
            if (value != null) {
                return value;
            }
            SequentialProgress legacy = parseSequentialProgress(progress.get(triggerId));
            if (legacy != null) {
                return legacy;
            }
        }
        return new SequentialProgress(0, null);
    }

    public void storeSequentialProgress(String channel, String triggerId, int index, String reply) {
        String key = buildSequentialKey(channel, triggerId);
        if (StringUtil.isNullOrEmpty(key)) {
            return;
        }
        SequentialProgress update = new SequentialProgress(Math.max(0, index), reply);
        synchronized (lock) {
            Map<String, Object> progress = getSequentialProgressMap();
            SequentialProgress existing = parseSequentialProgress(progress.get(key));
            if (progressEquals(existing, update)) {
                return;
            }
            if (update.getReply() == null && update.getIndex() == 0) {
                progress.remove(key);
            }
            else {
                progress.put(key, toSequentialProgressMap(update));
            }
            settings.putMap(SETTING_SEQUENTIAL_PROGRESS, progress);
            settings.setSettingChanged(SETTING_SEQUENTIAL_PROGRESS);
            persistSequentialProgress();
        }
        notifySequentialProgressListeners();
    }

    public void resetSequentialProgress(String channel, String triggerId) {
        String key = buildSequentialKey(channel, triggerId);
        if (StringUtil.isNullOrEmpty(key)) {
            return;
        }
        boolean changed;
        synchronized (lock) {
            Map<String, Object> progress = getSequentialProgressMap();
            changed = progress.remove(key) != null;
            if (changed) {
                settings.putMap(SETTING_SEQUENTIAL_PROGRESS, progress);
                settings.setSettingChanged(SETTING_SEQUENTIAL_PROGRESS);
                persistSequentialProgress();
            }
        }
        if (changed) {
            notifySequentialProgressListeners();
        }
    }

    public void resetAllSequentialProgress() {
        boolean changed = false;
        synchronized (lock) {
            Map<String, Object> progress = getSequentialProgressMap();
            if (!progress.isEmpty()) {
                progress.clear();
                settings.putMap(SETTING_SEQUENTIAL_PROGRESS, progress);
                settings.setSettingChanged(SETTING_SEQUENTIAL_PROGRESS);
                persistSequentialProgress();
                changed = true;
            }
        }
        if (changed) {
            notifySequentialProgressListeners();
        }
    }

    public void pruneSequentialReplyIndices(Set<String> activeTriggerIds) {
        synchronized (lock) {
            Map<String, Object> progress = getSequentialProgressMap();
            if (progress.isEmpty()) {
                return;
            }
            boolean changed;
            if (activeTriggerIds == null || activeTriggerIds.isEmpty()) {
                changed = !progress.isEmpty();
                progress.clear();
            }
            else {
                changed = progress.keySet().removeIf(key -> !activeTriggerIds.contains(extractTriggerId(key)));
            }
            if (changed) {
                settings.putMap(SETTING_SEQUENTIAL_PROGRESS, progress);
                settings.setSettingChanged(SETTING_SEQUENTIAL_PROGRESS);
                persistSequentialProgress();
            }
        }
    }

    public void reconcileSequentialProgress(String triggerId, List<String> replies) {
        if (StringUtil.isNullOrEmpty(triggerId)) {
            return;
        }
        boolean changed = false;
        synchronized (lock) {
            Map<String, Object> progress = getSequentialProgressMap();
            if (progress.isEmpty()) {
                return;
            }
            Map<String, Object> updated = new java.util.LinkedHashMap<>(progress);
            for (Map.Entry<String, Object> entry : updated.entrySet()) {
                String key = entry.getKey();
                if (!triggerId.equals(extractTriggerId(key))) {
                    continue;
                }
                SequentialProgress current = parseSequentialProgress(entry.getValue());
                SequentialProgress normalized = normalizeSequentialProgress(current, replies);
                if (!progressEquals(current, normalized)) {
                    entry.setValue(toSequentialProgressMap(normalized));
                    changed = true;
                }
            }
            if (changed) {
                settings.putMap(SETTING_SEQUENTIAL_PROGRESS, updated);
                settings.setSettingChanged(SETTING_SEQUENTIAL_PROGRESS);
                persistSequentialProgress();
            }
        }
        if (changed) {
            notifySequentialProgressListeners();
        }
    }

    public static String buildFollowUpTriggerId(String triggerId) {
        if (StringUtil.isNullOrEmpty(triggerId)) {
            return null;
        }
        return triggerId + FOLLOW_UP_TRIGGER_SUFFIX;
    }

    private void persistSequentialProgress() {
        try {
            settings.saveSettingsToJson(false);
        }
        catch (Exception ex) {
            LOGGER.log(Level.WARNING, "Failed to persist sequential reply progress", ex);
        }
    }

    public void applyConfig(AutoReplyConfig config) {
        AutoReplyConfig copy = config.copy();
        synchronized (lock) {
            currentConfig = copy;
            suppressReload = true;
        }
        try {
            writeSettings(copy);
        }
        finally {
            synchronized (lock) {
                suppressReload = false;
            }
        }
        notifyListeners(copy);
    }

    public void addSequentialProgressListener(SequentialProgressListener listener) {
        if (listener != null) {
            sequentialProgressListeners.add(listener);
        }
    }

    public void removeSequentialProgressListener(SequentialProgressListener listener) {
        sequentialProgressListeners.remove(listener);
    }

    private void reloadFromSettings() {
        AutoReplyConfig config = loadConfigFromSettings();
        synchronized (lock) {
            currentConfig = config;
        }
        notifyListeners(config.copy());
    }

    private void notifyListeners(AutoReplyConfig config) {
        for (Listener listener : listeners) {
            try {
                listener.autoReplyConfigChanged(config);
            }
            catch (Exception ex) {
                LOGGER.log(Level.WARNING, "Error notifying auto reply listener", ex);
            }
        }
    }

    private void notifySequentialProgressListeners() {
        for (SequentialProgressListener listener : sequentialProgressListeners) {
            try {
                listener.sequentialProgressUpdated();
            }
            catch (Exception ex) {
                LOGGER.log(Level.WARNING, "Error notifying sequential progress listener", ex);
            }
        }
    }

    private AutoReplyConfig loadConfigFromSettings() {
        AutoReplyConfig config = new AutoReplyConfig();
        @SuppressWarnings("unchecked")
        List<Object> rawProfiles = settings.getList(SETTING_PROFILES);
        config.profiles = parseProfiles(rawProfiles);
        String active = settings.getString(SETTING_ACTIVE_PROFILE);
        if (StringUtil.isNullOrEmpty(active)) {
            active = "default";
        }
        boolean activeFound = false;
        for (AutoReplyProfile profile : config.profiles) {
            if (profile.getId().equals(active)) {
                activeFound = true;
                break;
            }
        }
        if (!activeFound) {
            active = config.profiles.isEmpty() ? "default" : config.profiles.get(0).getId();
        }
        config.activeProfileId = active;
        config.globalCooldown = settings.getLong(SETTING_GLOBAL_COOLDOWN);
        config.selfIgnore = settings.getBoolean(SETTING_SELF_IGNORE);
        config.defaultNotification = settings.getBoolean(SETTING_DEFAULT_NOTIFICATION);
        String defaultSound = settings.getString(SETTING_DEFAULT_SOUND);
        config.defaultSound = normalize(defaultSound);
        config.enabled = settings.getBoolean(SETTING_ENABLED);
        return config;
    }

    private Map<String, Object> getSequentialProgressMap() {
        @SuppressWarnings("unchecked")
        Map<String, Object> progress = settings.getMap(SETTING_SEQUENTIAL_PROGRESS);
        return progress;
    }

    private String buildSequentialKey(String channel, String triggerId) {
        if (StringUtil.isNullOrEmpty(triggerId)) {
            return null;
        }
        String normalizedChannel = normalizeChannel(channel);
        if (StringUtil.isNullOrEmpty(normalizedChannel)) {
            return null;
        }
        return normalizedChannel + SEQUENTIAL_KEY_SEPARATOR + triggerId;
    }

    private String normalizeChannel(String channel) {
        return Helper.toChannel(channel);
    }

    private String extractTriggerId(String key) {
        if (StringUtil.isNullOrEmpty(key)) {
            return "";
        }
        int separator = key.lastIndexOf(SEQUENTIAL_KEY_SEPARATOR);
        if (separator < 0) {
            return key;
        }
        return key.substring(separator + 1);
    }

    private SequentialProgress parseSequentialProgress(Object value) {
        if (value instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> map = (Map<String, Object>) value;
            int index = parseProgressIndex(map.get(SEQUENTIAL_PROGRESS_INDEX));
            String reply = parseProgressReply(map.get(SEQUENTIAL_PROGRESS_REPLY));
            return new SequentialProgress(index, reply);
        }
        if (value instanceof Number) {
            int index = (int) Math.max(0, ((Number) value).longValue());
            return new SequentialProgress(index, null);
        }
        if (value instanceof String) {
            try {
                long number = Long.parseLong((String) value);
                return new SequentialProgress((int) Math.max(0, number), null);
            }
            catch (NumberFormatException ex) {
                return null;
            }
        }
        return null;
    }

    private int parseProgressIndex(Object value) {
        if (value instanceof Number) {
            return (int) Math.max(0, ((Number) value).longValue());
        }
        if (value instanceof String) {
            try {
                return (int) Math.max(0, Long.parseLong((String) value));
            }
            catch (NumberFormatException ex) {
                return 0;
            }
        }
        return 0;
    }

    private String parseProgressReply(Object value) {
        if (value instanceof String) {
            String reply = ((String) value).trim();
            return reply.isEmpty() ? null : reply;
        }
        return null;
    }

    private Map<String, Object> toSequentialProgressMap(SequentialProgress progress) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put(SEQUENTIAL_PROGRESS_INDEX, progress.getIndex());
        if (!StringUtil.isNullOrEmpty(progress.getReply())) {
            map.put(SEQUENTIAL_PROGRESS_REPLY, progress.getReply());
        }
        return map;
    }

    private boolean progressEquals(SequentialProgress left, SequentialProgress right) {
        if (left == null && right == null) {
            return true;
        }
        if (left == null || right == null) {
            return false;
        }
        return left.getIndex() == right.getIndex()
                && Objects.equals(left.getReply(), right.getReply());
    }

    public static SequentialProgress normalizeSequentialProgress(SequentialProgress progress, List<String> replies) {
        if (replies == null || replies.isEmpty()) {
            return new SequentialProgress(0, null);
        }
        int total = replies.size();
        int index = progress == null ? 0 : Math.max(0, progress.getIndex());
        String reply = progress == null ? null : progress.getReply();
        int resolvedIndex = resolveSequentialIndex(replies, index, reply);
        String resolvedReply = replies.get(resolvedIndex);
        return new SequentialProgress(resolvedIndex, resolvedReply);
    }

    private static int resolveSequentialIndex(List<String> replies, int index, String reply) {
        int total = replies.size();
        if (total == 0) {
            return 0;
        }
        int normalizedIndex = Math.max(0, Math.min(index, total - 1));
        if (StringUtil.isNullOrEmpty(reply)) {
            return normalizedIndex;
        }
        int bestIndex = -1;
        int bestDistance = Integer.MAX_VALUE;
        for (int i = 0; i < total; i++) {
            if (!reply.equals(replies.get(i))) {
                continue;
            }
            int distance = Math.abs(i - normalizedIndex);
            if (distance < bestDistance) {
                bestIndex = i;
                bestDistance = distance;
            }
        }
        return bestIndex >= 0 ? bestIndex : normalizedIndex;
    }

    /**
     * Splits a reply string into individual reply lines, trimming whitespace and
     * skipping blank lines.  Shared by AutoReplySettings and AutoReplyService.
     */
    public static List<String> parseReplies(String text) {
        if (StringUtil.isNullOrEmpty(text)) {
            return Collections.emptyList();
        }
        List<String> result = new ArrayList<>();
        for (String line : chatty.util.StringUtil.splitLines(text)) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) {
                result.add(trimmed);
            }
        }
        return result;
    }

    public interface SequentialProgressListener {
        void sequentialProgressUpdated();
    }

    public static final class SequentialProgress {
        private final int index;
        private final String reply;

        public SequentialProgress(int index, String reply) {
            this.index = Math.max(0, index);
            this.reply = reply;
        }

        public int getIndex() {
            return index;
        }

        public String getReply() {
            return reply;
        }
    }

    private void writeSettings(AutoReplyConfig config) {
        List<Object> data = toSettingsList(config.profiles);
        settings.putList(SETTING_PROFILES, data);
        settings.setSettingChanged(SETTING_PROFILES);
        settings.setString(SETTING_ACTIVE_PROFILE, config.activeProfileId);
        settings.setLong(SETTING_GLOBAL_COOLDOWN, config.globalCooldown);
        settings.setBoolean(SETTING_SELF_IGNORE, config.selfIgnore);
        settings.setBoolean(SETTING_DEFAULT_NOTIFICATION, config.defaultNotification);
        settings.setString(SETTING_DEFAULT_SOUND, config.defaultSound == null ? "" : config.defaultSound);
        settings.setBoolean(SETTING_ENABLED, config.enabled);
    }

    private static List<Object> toSettingsList(List<AutoReplyProfile> profiles) {
        List<Object> result = new ArrayList<>();
        for (AutoReplyProfile profile : profiles) {
            Map<String, Object> profileData = new LinkedHashMap<>();
            profileData.put("id", profile.getId());
            profileData.put("name", profile.getName());
            List<Object> triggerData = new ArrayList<>();
            for (AutoReplyTrigger trigger : profile.getTriggers()) {
                triggerData.add(trigger.toMap());
            }
            profileData.put("triggers", triggerData);
            result.add(profileData);
        }
        return result;
    }

    private static List<AutoReplyProfile> parseProfiles(Collection<Object> data) {
        List<AutoReplyProfile> result = new ArrayList<>();
        if (data == null) {
            return result;
        }
        for (Object item : data) {
            AutoReplyProfile profile = parseProfile(item);
            if (profile != null) {
                result.add(profile);
            }
        }
        return result;
    }

    private static AutoReplyProfile parseProfile(Object data) {
        if (!(data instanceof Map)) {
            return null;
        }
        Map<?, ?> map = (Map<?, ?>) data;
        String id = normalize(map.get("id"));
        if (StringUtil.isNullOrEmpty(id)) {
            id = generateId();
        }
        String name = normalize(map.get("name"));
        if (StringUtil.isNullOrEmpty(name)) {
            name = id;
        }
        @SuppressWarnings("unchecked")
        Collection<Object> rawTriggers = (Collection<Object>) map.get("triggers");
        List<AutoReplyTrigger> triggers = new ArrayList<>();
        if (rawTriggers != null) {
            for (Object item : rawTriggers) {
                AutoReplyTrigger trigger = parseTrigger(item);
                if (trigger != null) {
                    triggers.add(trigger);
                }
            }
        }
        return new AutoReplyProfile(id, name, triggers);
    }

    private static AutoReplyTrigger parseTrigger(Object data) {
        if (!(data instanceof Map)) {
            return null;
        }
        Map<?, ?> map = (Map<?, ?>) data;
        String id = normalize(map.get("id"));
        if (StringUtil.isNullOrEmpty(id)) {
            id = generateId();
        }
        String pattern = normalize(map.get("pattern"));
        PatternType patternType = PatternType.fromString(normalize(map.get("patternType")));
        String reply = normalizeReplyText(map.get("reply"));
        long cooldown = toLong(map.get("cooldown"), 0);
        long minUniqueUsers = toLong(map.get("minUniqueUsers"), 0);
        long minMentionsPerUser = toLong(map.get("minMentionsPerUser"), 0);
        long timeWindowSec = toLong(map.get("timeWindowSec"), 0);
        boolean notify = toBoolean(map.get("notify"), false);
        String sound = normalize(map.get("sound"));
        Object allowData = map.containsKey("authors") ? map.get("authors") : map.get("allow");
        List<String> allow = toStringList(allowData);
        boolean enabled = toBoolean(map.get("enabled"), true);
        long chancePercent = toLong(map.get("chancePercent"), 100L);
        long minDelayMs = toLong(map.get("minDelayMs"), 0);
        long maxDelayMs = toLong(map.get("maxDelayMs"), Math.max(0, minDelayMs));
        ReplySelection replySelection = ReplySelection.fromString(normalize(map.get("replySelection")));
        boolean loopReplies = toBoolean(map.get("replyLoop"), false);
        AutoReplyTrigger.FollowUpReply followUpReply = parseFollowUpReply(map);
        return new AutoReplyTrigger(id, pattern, patternType, reply, cooldown,
                allow, notify, sound,
                minUniqueUsers, minMentionsPerUser, timeWindowSec,
                enabled, chancePercent, minDelayMs, maxDelayMs,
                replySelection, loopReplies, followUpReply);
    }

    private static AutoReplyTrigger.FollowUpReply parseFollowUpReply(Map<?, ?> map) {
        String reply = normalizeReplyText(map.get("followUpReply"));
        long chancePercent = toLong(map.get("followUpChancePercent"), 100L);
        long cooldown = toLong(map.get("followUpCooldown"), 0L);
        long minDelayMs = toLong(map.get("followUpMinDelayMs"), 0L);
        long maxDelayMs = toLong(map.get("followUpMaxDelayMs"), Math.max(0L, minDelayMs));
        ReplySelection replySelection = ReplySelection.fromString(normalize(map.get("followUpReplySelection")));
        boolean loopReplies = toBoolean(map.get("followUpReplyLoop"), false);
        boolean enabled = toBoolean(map.get("followUpEnabled"), false);
        boolean notificationEnabled = toBoolean(map.get("followUpNotify"), false);
        return new AutoReplyTrigger.FollowUpReply(enabled, reply, chancePercent, cooldown,
                minDelayMs, maxDelayMs, notificationEnabled, replySelection, loopReplies);
    }

    private static String normalize(Object value) {
        if (value == null) {
            return null;
        }
        String input = value.toString().trim();
        if (input.isEmpty()) {
            return null;
        }
        return input;
    }

    private static String normalizeReplyText(Object value) {
        if (value == null) {
            return null;
        }
        String input = value.toString();
        return input.isEmpty() ? null : input;
    }

    private static long toLong(Object value, long defaultValue) {
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        if (value instanceof String) {
            try {
                return Long.parseLong((String) value);
            }
            catch (NumberFormatException ex) {
                return defaultValue;
            }
        }
        return defaultValue;
    }

    private static boolean toBoolean(Object value, boolean defaultValue) {
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof Number) {
            return ((Number) value).longValue() != 0;
        }
        if (value instanceof String) {
            return Boolean.parseBoolean((String) value);
        }
        return defaultValue;
    }

    private static List<String> toStringList(Object value) {
        List<String> result = new ArrayList<>();
        if (value instanceof Collection) {
            Collection<?> collection = (Collection<?>) value;
            for (Object item : collection) {
                String normalized = normalize(item);
                if (!StringUtil.isNullOrEmpty(normalized)) {
                    result.add(normalized);
                }
            }
        }
        return result;
    }

    private static String generateId() {
        return UUID.randomUUID().toString();
    }

    public interface Listener {

        void autoReplyConfigChanged(AutoReplyConfig config);
    }

    public static class AutoReplyConfig {

        private List<AutoReplyProfile> profiles = new ArrayList<>();
        private String activeProfileId = "default";
        private long globalCooldown;
        private boolean selfIgnore = true;
        private boolean defaultNotification;
        private String defaultSound;
        private boolean enabled = true;

        public AutoReplyConfig copy() {
            AutoReplyConfig copy = new AutoReplyConfig();
            for (AutoReplyProfile profile : profiles) {
                copy.profiles.add(profile.copy());
            }
            copy.activeProfileId = activeProfileId;
            copy.globalCooldown = globalCooldown;
            copy.selfIgnore = selfIgnore;
            copy.defaultNotification = defaultNotification;
            copy.defaultSound = defaultSound;
            copy.enabled = enabled;
            return copy;
        }

        public List<AutoReplyProfile> getProfiles() {
            return profiles;
        }

        public String getActiveProfileId() {
            return activeProfileId;
        }

        public void setActiveProfileId(String activeProfileId) {
            this.activeProfileId = StringUtil.isNullOrEmpty(activeProfileId) ? "default" : activeProfileId;
        }

        public long getGlobalCooldown() {
            return globalCooldown;
        }

        public void setGlobalCooldown(long globalCooldown) {
            this.globalCooldown = Math.max(0, globalCooldown);
        }

        public boolean isSelfIgnore() {
            return selfIgnore;
        }

        public void setSelfIgnore(boolean selfIgnore) {
            this.selfIgnore = selfIgnore;
        }

        public boolean isDefaultNotification() {
            return defaultNotification;
        }

        public void setDefaultNotification(boolean defaultNotification) {
            this.defaultNotification = defaultNotification;
        }

        public String getDefaultSound() {
            return defaultSound;
        }

        public void setDefaultSound(String defaultSound) {
            this.defaultSound = normalize(defaultSound);
        }

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }
    }

    public static class AutoReplyProfile {

        private final String id;
        private String name;
        private final List<AutoReplyTrigger> triggers;

        public AutoReplyProfile(String id, String name, List<AutoReplyTrigger> triggers) {
            this.id = Objects.requireNonNull(id);
            this.name = name == null ? id : name;
            this.triggers = new ArrayList<>(triggers == null ? Collections.emptyList() : triggers);
        }

        public static AutoReplyProfile create(String name) {
            return new AutoReplyProfile(generateId(), name, new ArrayList<>());
        }

        public AutoReplyProfile copy() {
            List<AutoReplyTrigger> triggerCopies = new ArrayList<>();
            for (AutoReplyTrigger trigger : triggers) {
                triggerCopies.add(trigger.copy());
            }
            return new AutoReplyProfile(id, name, triggerCopies);
        }

        public AutoReplyProfile duplicate() {
            List<AutoReplyTrigger> triggerCopies = new ArrayList<>();
            for (AutoReplyTrigger trigger : triggers) {
                triggerCopies.add(trigger.copyWithNewId());
            }
            AutoReplyProfile copy = new AutoReplyProfile(generateId(), name, triggerCopies);
            return copy;
        }

        public String getId() {
            return id;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            if (!StringUtil.isNullOrEmpty(name)) {
                this.name = name;
            }
        }

        public List<AutoReplyTrigger> getTriggers() {
            return triggers;
        }

        public AutoReplyTrigger addTrigger(AutoReplyTrigger trigger) {
            triggers.add(trigger);
            return trigger;
        }

        @Override
        public String toString() {
            return name;
        }
    }

    public static class AutoReplyTrigger {

        private final String id;
        private String pattern;
        private PatternType patternType;
        private String reply;
        private long cooldown;
        private List<String> allowAuthors;
        private boolean notificationEnabled;
        private String sound;
        private long minUniqueUsers;
        private long minMentionsPerUser;
        private long timeWindowSec;
        private boolean enabled;
        private long chancePercent;
        private long minDelayMillis;
        private long maxDelayMillis;
        private ReplySelection replySelection;
        private boolean loopReplies;
        private FollowUpReply followUpReply;

        public AutoReplyTrigger(String id, String pattern, PatternType patternType, String reply,
                long cooldown,
                List<String> allowAuthors,
                boolean notificationEnabled, String sound,
                long minUniqueUsers, long minMentionsPerUser, long timeWindowSec,
                boolean enabled, long chancePercent, long minDelayMillis, long maxDelayMillis,
                ReplySelection replySelection, boolean loopReplies,
                FollowUpReply followUpReply) {
            this.id = Objects.requireNonNull(id);
            this.pattern = pattern == null ? "" : pattern;
            this.patternType = patternType == null ? PatternType.PLAIN : patternType;
            this.reply = reply == null ? "" : reply;
            this.cooldown = Math.max(0, cooldown);
            this.allowAuthors = new ArrayList<>(allowAuthors == null ? Collections.emptyList() : allowAuthors);
            this.notificationEnabled = notificationEnabled;
            this.sound = normalize(sound);
            this.minUniqueUsers = Math.max(0, minUniqueUsers);
            this.minMentionsPerUser = Math.max(0, minMentionsPerUser);
            this.timeWindowSec = Math.max(0, timeWindowSec);
            this.enabled = enabled;
            this.chancePercent = clampChance(chancePercent);
            this.minDelayMillis = Math.max(0, minDelayMillis);
            this.maxDelayMillis = Math.max(this.minDelayMillis, maxDelayMillis);
            this.replySelection = replySelection == null ? ReplySelection.RANDOM : replySelection;
            this.loopReplies = loopReplies;
            this.followUpReply = followUpReply == null ? FollowUpReply.createDisabled() : followUpReply.copy();
        }

        public static AutoReplyTrigger create() {
            return new AutoReplyTrigger(generateId(), "", PatternType.PLAIN, "", 0,
                    new ArrayList<>(), false, null,
                    0, 0, 0,
                    true, 100, 0, 0,
                    ReplySelection.RANDOM, false, FollowUpReply.createDisabled());
        }

        public AutoReplyTrigger copy() {
            return new AutoReplyTrigger(id, pattern, patternType, reply, cooldown,
                    allowAuthors, notificationEnabled, sound,
                    minUniqueUsers, minMentionsPerUser, timeWindowSec,
                    enabled, chancePercent, minDelayMillis, maxDelayMillis,
                    replySelection, loopReplies, followUpReply);
        }

        public AutoReplyTrigger copyWithNewId() {
            return new AutoReplyTrigger(generateId(), pattern, patternType, reply, cooldown,
                    allowAuthors, notificationEnabled, sound,
                    minUniqueUsers, minMentionsPerUser, timeWindowSec,
                    enabled, chancePercent, minDelayMillis, maxDelayMillis,
                    replySelection, loopReplies, followUpReply);
        }

        public Map<String, Object> toMap() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("id", id);
            result.put("pattern", pattern);
            result.put("patternType", patternType.name());
            result.put("reply", reply);
            result.put("cooldown", cooldown);
            result.put("minUniqueUsers", minUniqueUsers);
            result.put("minMentionsPerUser", minMentionsPerUser);
            result.put("timeWindowSec", timeWindowSec);
            if (!allowAuthors.isEmpty()) {
                List<String> authors = new ArrayList<>(allowAuthors);
                result.put("authors", new ArrayList<>(authors));
            }
            result.put("notify", notificationEnabled);
            if (!StringUtil.isNullOrEmpty(sound)) {
                result.put("sound", sound);
            }
            result.put("enabled", enabled);
            result.put("chancePercent", chancePercent);
            result.put("minDelayMs", minDelayMillis);
            result.put("maxDelayMs", maxDelayMillis);
            result.put("replySelection", replySelection.name());
            result.put("replyLoop", loopReplies);
            result.put("followUpEnabled", followUpReply.isEnabled());
            if (!StringUtil.isNullOrEmpty(followUpReply.getReply())) {
                result.put("followUpReply", followUpReply.getReply());
            }
            result.put("followUpChancePercent", followUpReply.getChancePercent());
            result.put("followUpCooldown", followUpReply.getCooldown());
            result.put("followUpMinDelayMs", followUpReply.getMinDelayMillis());
            result.put("followUpMaxDelayMs", followUpReply.getMaxDelayMillis());
            result.put("followUpNotify", followUpReply.isNotificationEnabled());
            result.put("followUpReplySelection", followUpReply.getReplySelection().name());
            result.put("followUpReplyLoop", followUpReply.isLoopReplies());
            return result;
        }

        public String getId() {
            return id;
        }

        public String getPattern() {
            return pattern;
        }

        public void setPattern(String pattern) {
            this.pattern = pattern == null ? "" : pattern;
        }

        public PatternType getPatternType() {
            return patternType;
        }

        public void setPatternType(PatternType patternType) {
            this.patternType = patternType == null ? PatternType.PLAIN : patternType;
        }

        public String getReply() {
            return reply;
        }

        public void setReply(String reply) {
            this.reply = reply == null ? "" : reply;
        }

        public long getCooldown() {
            return cooldown;
        }

        public void setCooldown(long cooldown) {
            this.cooldown = Math.max(0, cooldown);
        }

        public List<String> getAllowAuthors() {
            return allowAuthors;
        }

        public void setAllowAuthors(List<String> allowAuthors) {
            this.allowAuthors = new ArrayList<>(allowAuthors == null ? Collections.emptyList() : allowAuthors);
        }

        public boolean isNotificationEnabled() {
            return notificationEnabled;
        }

        public void setNotificationEnabled(boolean notificationEnabled) {
            this.notificationEnabled = notificationEnabled;
        }

        public String getSound() {
            return sound;
        }

        public void setSound(String sound) {
            this.sound = normalize(sound);
        }

        public long getMinUniqueUsers() {
            return minUniqueUsers;
        }

        public void setMinUniqueUsers(long minUniqueUsers) {
            this.minUniqueUsers = Math.max(0, minUniqueUsers);
        }

        public long getMinMentionsPerUser() {
            return minMentionsPerUser;
        }

        public void setMinMentionsPerUser(long minMentionsPerUser) {
            this.minMentionsPerUser = Math.max(0, minMentionsPerUser);
        }

        public long getTimeWindowSec() {
            return timeWindowSec;
        }

        public void setTimeWindowSec(long timeWindowSec) {
            this.timeWindowSec = Math.max(0, timeWindowSec);
        }

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public long getChancePercent() {
            return chancePercent;
        }

        public void setChancePercent(long chancePercent) {
            this.chancePercent = clampChance(chancePercent);
        }

        public long getMinDelayMillis() {
            return minDelayMillis;
        }

        public void setMinDelayMillis(long minDelayMillis) {
            this.minDelayMillis = Math.max(0, minDelayMillis);
            if (this.maxDelayMillis < this.minDelayMillis) {
                this.maxDelayMillis = this.minDelayMillis;
            }
        }

        public long getMaxDelayMillis() {
            return maxDelayMillis;
        }

        public void setMaxDelayMillis(long maxDelayMillis) {
            this.maxDelayMillis = Math.max(this.minDelayMillis, maxDelayMillis);
        }

        public ReplySelection getReplySelection() {
            return replySelection;
        }

        public void setReplySelection(ReplySelection replySelection) {
            this.replySelection = replySelection == null ? ReplySelection.RANDOM : replySelection;
        }

        public boolean isLoopReplies() {
            return loopReplies;
        }

        public void setLoopReplies(boolean loopReplies) {
            this.loopReplies = loopReplies;
        }

        public FollowUpReply getFollowUpReply() {
            return followUpReply;
        }

        public void setFollowUpReply(FollowUpReply followUpReply) {
            this.followUpReply = followUpReply == null
                    ? FollowUpReply.createDisabled()
                    : followUpReply.copy();
        }

        private static long clampChance(long chancePercent) {
            if (chancePercent < 0) {
                return 0;
            }
            if (chancePercent > 100) {
                return 100;
            }
            return chancePercent;
        }

        @Override
        public String toString() {
            return pattern;
        }

        public static class FollowUpReply {

            private boolean enabled;
            private String reply;
            private long chancePercent;
            private long cooldown;
            private long minDelayMillis;
            private long maxDelayMillis;
            private boolean notificationEnabled;
            private ReplySelection replySelection;
            private boolean loopReplies;

            public FollowUpReply(boolean enabled, String reply, long chancePercent, long cooldown,
                    long minDelayMillis, long maxDelayMillis, boolean notificationEnabled,
                    ReplySelection replySelection, boolean loopReplies) {
                this.enabled = enabled;
                this.reply = reply == null ? "" : reply;
                this.chancePercent = clampChance(chancePercent);
                this.cooldown = Math.max(0, cooldown);
                this.minDelayMillis = Math.max(0, minDelayMillis);
                this.maxDelayMillis = Math.max(this.minDelayMillis, maxDelayMillis);
                this.notificationEnabled = notificationEnabled;
                this.replySelection = replySelection == null ? ReplySelection.RANDOM : replySelection;
                this.loopReplies = loopReplies;
            }

            public static FollowUpReply createDisabled() {
                return new FollowUpReply(false, "", 100, 0, 0, 0, false, ReplySelection.RANDOM, false);
            }

            public FollowUpReply copy() {
                return new FollowUpReply(enabled, reply, chancePercent, cooldown,
                        minDelayMillis, maxDelayMillis, notificationEnabled, replySelection, loopReplies);
            }

            public boolean isEnabled() {
                return enabled;
            }

            public void setEnabled(boolean enabled) {
                this.enabled = enabled;
            }

            public String getReply() {
                return reply;
            }

            public void setReply(String reply) {
                this.reply = reply == null ? "" : reply;
            }

            public long getChancePercent() {
                return chancePercent;
            }

            public void setChancePercent(long chancePercent) {
                this.chancePercent = clampChance(chancePercent);
            }

            public long getCooldown() {
                return cooldown;
            }

            public void setCooldown(long cooldown) {
                this.cooldown = Math.max(0, cooldown);
            }

            public long getMinDelayMillis() {
                return minDelayMillis;
            }

            public void setMinDelayMillis(long minDelayMillis) {
                this.minDelayMillis = Math.max(0, minDelayMillis);
                if (this.maxDelayMillis < this.minDelayMillis) {
                    this.maxDelayMillis = this.minDelayMillis;
                }
            }

            public long getMaxDelayMillis() {
                return maxDelayMillis;
            }

            public void setMaxDelayMillis(long maxDelayMillis) {
                this.maxDelayMillis = Math.max(this.minDelayMillis, maxDelayMillis);
            }

            public boolean isNotificationEnabled() {
                return notificationEnabled;
            }

            public void setNotificationEnabled(boolean notificationEnabled) {
                this.notificationEnabled = notificationEnabled;
            }

            public ReplySelection getReplySelection() {
                return replySelection;
            }

            public void setReplySelection(ReplySelection replySelection) {
                this.replySelection = replySelection == null ? ReplySelection.RANDOM : replySelection;
            }

            public boolean isLoopReplies() {
                return loopReplies;
            }

            public void setLoopReplies(boolean loopReplies) {
                this.loopReplies = loopReplies;
            }

            public boolean isConfigured() {
                return enabled && !StringUtil.isNullOrEmpty(reply);
            }

            private static long clampChance(long chancePercent) {
                if (chancePercent < 0) {
                    return 0;
                }
                if (chancePercent > 100) {
                    return 100;
                }
                return chancePercent;
            }
        }
    }

    public enum PatternType {
        PLAIN,
        REGEX;

        public static PatternType fromString(String input) {
            if (StringUtil.isNullOrEmpty(input)) {
                return PLAIN;
            }
            for (PatternType value : values()) {
                if (value.name().equalsIgnoreCase(input)) {
                    return value;
                }
            }
            return PLAIN;
        }

        public String getLabelKey() {
            return "settings.autoReply.patternType." + name();
        }
    }

    public enum ReplySelection {
        RANDOM,
        SEQUENTIAL;

        public static ReplySelection fromString(String input) {
            if (StringUtil.isNullOrEmpty(input)) {
                return RANDOM;
            }
            for (ReplySelection value : values()) {
                if (value.name().equalsIgnoreCase(input)) {
                    return value;
                }
            }
            return RANDOM;
        }
    }
}
