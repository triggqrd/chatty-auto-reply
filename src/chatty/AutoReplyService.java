package chatty;

import chatty.AutoReplyManager.AutoReplyConfig;
import chatty.AutoReplyManager.AutoReplyProfile;
import chatty.AutoReplyManager.AutoReplyTrigger;
import chatty.AutoReplyManager.AutoReplyTrigger.FollowUpReply;
import chatty.AutoReplyManager.PatternType;
import chatty.AutoReplyManager.ReplySelection;
import chatty.Chatty;
import chatty.Chatty.PathType;
import chatty.gui.MainGui;
import chatty.util.StringUtil;
import chatty.util.irc.MsgTags;
import chatty.util.Sound;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.nio.file.Path;

/**
 * Runtime component that evaluates {@link AutoReplyTrigger}s for incoming chat
 * messages and dispatches the configured replies.
 */
public class AutoReplyService implements AutoReplyManager.Listener {

    private static final Logger LOGGER = Logger.getLogger(AutoReplyService.class.getName());

    /**
     * Listener interface for auto-reply events (e.g., for logging UI).
     */
    public interface Listener {
        void autoReplySent(AutoReplyEvent event);
    }

    /**
     * Minimum global cooldown enforced across all rules (seconds).
     */
    private static final long COOLDOWN_SEC = 2L;

    private final Object lock = new Object();
    private final TwitchClient client;
    private final MainGui gui;
    private final AutoReplyManager manager;

    private final Map<String, TriggerState> stateById = new ConcurrentHashMap<>();
    private List<PreparedTrigger> triggers = Collections.emptyList();
    private volatile PreparedTrigger[] triggersSnapshot = new PreparedTrigger[0];
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(new TriggerThreadFactory());

    private boolean selfIgnore = true;
    private String defaultSound;
    private long globalCooldownMillis = 0L;
    private long nextGlobalAvailable = 0L;
    private boolean enabled = true;
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();

    public AutoReplyService(TwitchClient client, MainGui gui, AutoReplyManager manager) {
        this.client = Objects.requireNonNull(client);
        this.gui = Objects.requireNonNull(gui);
        this.manager = Objects.requireNonNull(manager);
        this.manager.addListener(this);
        updateConfig(manager.getConfig());
    }

    public void addListener(Listener listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    public void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    public void setListener(Listener listener) {
        listeners.clear();
        addListener(listener);
    }

    @Override
    public void autoReplyConfigChanged(AutoReplyConfig config) {
        updateConfig(config);
    }

    public void handleMessage(User user, String text, boolean action, MsgTags tags) {
        if (user == null || text == null) {
            return;
        }
        PreparedTrigger[] activeTriggers;
        boolean ignoreSelf;
        long globalAvailable;
        boolean autoEnabled;

        synchronized (lock) {
            activeTriggers = triggersSnapshot;
            ignoreSelf = selfIgnore;
            globalAvailable = nextGlobalAvailable;
            autoEnabled = enabled;
        }

        if (!autoEnabled || activeTriggers.length == 0) {
            return;
        }

        if (ignoreSelf && client.isOwnUsername(user.getName())) {
            return;
        }

        final long now = System.currentTimeMillis();
        MatchContext context = createContext(text);

        for (PreparedTrigger trigger : activeTriggers) {
            if (!trigger.matchesAuthor(user.getName())) {
                continue;
            }
            if (!trigger.matchesMessage(context)) {
                continue;
            }

            TriggerState state = trigger.getState(stateById);
            if (state == null) {
                continue;
            }
            String channel = user.getChannel();
            if (trigger.replySelection == ReplySelection.SEQUENTIAL) {
                state.ensureSequentialProgress(channel, trigger.id, manager);
            }

            state.recordMatch(user.getName(), now, trigger.requiredMentionsPerUser,
                    trigger.timeWindowMillis);

            if (!state.isReady(trigger.requiredUniqueUsers, trigger.requiredMentionsPerUser, trigger.timeWindowMillis, now)) {
                continue;
            }

            if (now < globalAvailable) {
                continue;
            }

            if (!state.isCooldownComplete(now)) {
                continue;
            }

            if (!trigger.shouldAttempt()) {
                state.reset();
                emitAutoReplySkipped(trigger.getPatternDisplay(), channel, user.getName(), now,
                        String.format("Chance roll failed (%d%%)", trigger.getChancePercent()));
                break;
            }

            String reply = trigger.chooseReply(state, channel);
            scheduleAutoReply(trigger, state, channel, reply, user.getName(), now);
            break;
        }
    }

    private void scheduleAutoReply(PreparedTrigger trigger, TriggerState state, String channel, String reply, String user, long now) {
        long delay = trigger.nextDelayMillis();
        state.reset();
        long scheduledTime = reserveScheduledTime(state, now, delay, trigger.cooldownMillis);
        long schedulerDelay = Math.max(0L, scheduledTime - System.currentTimeMillis());
        scheduler.schedule(() -> dispatchAutoReply(trigger, state, channel, reply, user, now, scheduledTime),
                schedulerDelay, TimeUnit.MILLISECONDS);
    }

    private void dispatchAutoReply(PreparedTrigger trigger, TriggerState state, String channel, String reply, String user, long matchedAtMillis, long scheduledTime) {
        if (!isTriggerActive(trigger.id, state)) {
            state.cancelPending();
            return;
        }
        String outgoingReply = gui.replaceEmojiCodes(reply);
        long sentAtMillis = System.currentTimeMillis();
        boolean sent = client.sendAutoReplyMessage(channel, outgoingReply);
        if (sent) {
            handlePostSend(trigger, state, scheduledTime, channel, outgoingReply, user, matchedAtMillis, sentAtMillis);
        }
        else {
            rollbackGlobalCooldown(state);
            state.cancelPending();
            LOGGER.log(Level.FINE, "Failed to send auto reply for trigger {0}", trigger.id);
        }
    }

    private boolean isTriggerActive(String triggerId, TriggerState state) {
        synchronized (lock) {
            return enabled && stateById.get(triggerId) == state;
        }
    }

    private void handlePostSend(PreparedTrigger trigger, TriggerState state, long scheduledTime, String channel, String reply, String user, long matchedAtMillis, long sentAtMillis) {
        AutoReplyManager.SequentialProgress progressToStore = null;
        synchronized (lock) {
            state.reset();
            state.markCooldown(scheduledTime + trigger.cooldownMillis);
            long cooldown = Math.max(globalCooldownMillis, 0L);
            nextGlobalAvailable = Math.max(nextGlobalAvailable, scheduledTime + cooldown);
            trigger.recordSuccessfulSend(state, channel);
            if (trigger.replySelection == ReplySelection.SEQUENTIAL) {
                progressToStore = state.getSequentialProgress(channel, trigger.replies);
            }
        }
        if (progressToStore != null) {
            manager.storeSequentialProgress(channel, trigger.id, progressToStore.getIndex(), progressToStore.getReply());
        }
        if (trigger.shouldNotify()) {
            gui.printSystem(trigger.buildNotificationMessage());
            gui.showAutoReplyNotification(channel, trigger.getPatternDisplay(), reply, false);
        }
        printAutoReplyMessage(channel, reply);
        playSoundIfConfigured(trigger.resolveSound(defaultSound), trigger.id);

        // Emit event for logging
        emitAutoReplyEvent(trigger, channel, reply, user, matchedAtMillis, sentAtMillis);
        scheduleFollowUpIfNeeded(trigger, channel, user, sentAtMillis);
    }

    private void emitAutoReplyEvent(PreparedTrigger trigger, String channel, String reply, String user, long matchedAtMillis, long sentAtMillis) {
        emitAutoReplyEvent(trigger.getPatternDisplay(), channel, reply, user, matchedAtMillis, sentAtMillis);
    }

    private void emitAutoReplyEvent(String triggerName, String channel, String reply, String user, long matchedAtMillis, long sentAtMillis) {
        emitAutoReplyEvent(triggerName, channel, reply, user, matchedAtMillis, sentAtMillis, true, "");
    }

    private void emitAutoReplySkipped(String triggerName, String channel, String user, long matchedAtMillis, String note) {
        emitAutoReplyEvent(triggerName, channel, "", user, matchedAtMillis, 0L, false, note);
    }

    private void emitAutoReplyEvent(String triggerName, String channel, String reply, String user,
            long matchedAtMillis, long sentAtMillis, boolean sent, String note) {
        for (Listener listener : listeners) {
            try {
                AutoReplyProfile profile = resolveActiveProfile(manager.getConfig());
                String profileName = profile != null ? profile.getName() : "default";
                AutoReplyEvent event = new AutoReplyEvent(
                        matchedAtMillis,
                        sentAtMillis,
                        profileName,
                        triggerName,
                        channel,
                        user != null ? user : "",
                        reply,
                        sent,
                        note
                );
                listener.autoReplySent(event);
            }
            catch (Exception ex) {
                LOGGER.log(Level.WARNING, "Error emitting auto-reply event", ex);
            }
        }
    }

    private void scheduleFollowUpIfNeeded(PreparedTrigger trigger, String channel, String user, long sentAtMillis) {
        PreparedFollowUp followUp = trigger.followUp;
        if (followUp == null) {
            return;
        }
        TriggerState state = followUp.state;
        if (!isTriggerActive(followUp.id, state) || !state.isCooldownComplete(sentAtMillis)) {
            return;
        }
        if (!followUp.shouldAttempt()) {
            emitAutoReplySkipped(trigger.getPatternDisplay() + " (follow-up)", channel, user, sentAtMillis,
                    String.format("Second reply chance roll failed (%d%%)", followUp.getChancePercent()));
            return;
        }
        if (followUp.replySelection == ReplySelection.SEQUENTIAL) {
            state.ensureSequentialProgress(channel, followUp.id, manager);
        }
        String reply = followUp.chooseReply(channel);
        if (StringUtil.isNullOrEmpty(reply)) {
            return;
        }
        state.reset();
        long scheduledTime = reserveScheduledTime(state, sentAtMillis, followUp.nextDelayMillis(), followUp.cooldownMillis);
        long schedulerDelay = Math.max(0L, scheduledTime - System.currentTimeMillis());
        scheduler.schedule(() -> dispatchFollowUp(trigger, followUp, channel, reply, user, sentAtMillis, scheduledTime),
                schedulerDelay, TimeUnit.MILLISECONDS);
    }

    private void dispatchFollowUp(PreparedTrigger trigger, PreparedFollowUp followUp, String channel, String reply,
            String user, long matchedAtMillis, long scheduledTime) {
        TriggerState state = followUp.state;
        if (!isTriggerActive(followUp.id, state)) {
            state.cancelPending();
            return;
        }
        String outgoingReply = gui.replaceEmojiCodes(reply);
        long sentAtMillis = System.currentTimeMillis();
        boolean sent = client.sendAutoReplyMessage(channel, outgoingReply);
        if (sent) {
            handleFollowUpPostSend(trigger, followUp, channel, outgoingReply, user, matchedAtMillis, sentAtMillis, scheduledTime);
        }
        else {
            rollbackGlobalCooldown(state);
            state.cancelPending();
            LOGGER.log(Level.FINE, "Failed to send follow-up auto reply for trigger {0}", trigger.id);
        }
    }

    private void handleFollowUpPostSend(PreparedTrigger trigger, PreparedFollowUp followUp, String channel, String reply,
            String user, long matchedAtMillis, long sentAtMillis, long scheduledTime) {
        TriggerState state = followUp.state;
        AutoReplyManager.SequentialProgress progressToStore = null;
        synchronized (lock) {
            state.reset();
            state.markCooldown(scheduledTime + followUp.cooldownMillis);
            long cooldown = Math.max(globalCooldownMillis, 0L);
            nextGlobalAvailable = Math.max(nextGlobalAvailable, scheduledTime + cooldown);
            followUp.recordSuccessfulSend(channel);
            if (followUp.replySelection == ReplySelection.SEQUENTIAL) {
                progressToStore = state.getSequentialProgress(channel, followUp.replies);
            }
        }
        if (progressToStore != null) {
            manager.storeSequentialProgress(channel, followUp.id, progressToStore.getIndex(), progressToStore.getReply());
        }
        if (followUp.shouldNotify()) {
            gui.printSystem(followUp.buildNotificationMessage(trigger.getPatternDisplay()));
            gui.showAutoReplyNotification(channel, trigger.getPatternDisplay(), reply, true);
        }
        printAutoReplyMessage(channel, reply);
        emitAutoReplyEvent(trigger.getPatternDisplay() + " (follow-up)", channel, reply, user, matchedAtMillis, sentAtMillis);
    }

    private void printAutoReplyMessage(String channel, String reply) {
        if (StringUtil.isNullOrEmpty(channel) || StringUtil.isNullOrEmpty(reply)) {
            return;
        }
        User localUser = client.getLocalUser(channel);
        if (localUser == null) {
            localUser = client.getUser(channel, client.getUsername());
        }
        if (localUser != null) {
            gui.printMessage(localUser, reply, false, MsgTags.EMPTY);
        }
    }

    private void updateConfig(AutoReplyConfig config) {
        AutoReplyProfile profile = resolveActiveProfile(config);
        List<PreparedTrigger> prepared = new ArrayList<>();
        Map<String, TriggerState> existing;
        Set<String> configuredSequentialTriggers = new HashSet<>();
        for (AutoReplyProfile availableProfile : config.getProfiles()) {
            for (AutoReplyTrigger trigger : availableProfile.getTriggers()) {
                if (trigger.getReplySelection() == ReplySelection.SEQUENTIAL) {
                    configuredSequentialTriggers.add(trigger.getId());
                }
                FollowUpReply followUpReply = trigger.getFollowUpReply();
                if (followUpReply.isConfigured()
                        && followUpReply.getReplySelection() == ReplySelection.SEQUENTIAL) {
                    configuredSequentialTriggers.add(AutoReplyManager.buildFollowUpTriggerId(trigger.getId()));
                }
            }
        }
        synchronized (lock) {
            existing = new HashMap<>(stateById);
            stateById.clear();
        }

        if (profile != null) {
            for (AutoReplyTrigger trigger : profile.getTriggers()) {
                if (!trigger.isEnabled()) {
                    continue;
                }
                TriggerState state = existing.get(trigger.getId());
                if (state == null) {
                    state = new TriggerState();
                }
                PreparedTrigger preparedTrigger = PreparedTrigger.create(trigger, state, existing);
                if (preparedTrigger != null) {
                    prepared.add(preparedTrigger);
                    synchronized (lock) {
                        stateById.put(preparedTrigger.id, preparedTrigger.state);
                        if (preparedTrigger.followUp != null) {
                            stateById.put(preparedTrigger.followUp.id, preparedTrigger.followUp.state);
                        }
                    }
                    if (trigger.getReplySelection() == ReplySelection.SEQUENTIAL) {
                        manager.reconcileSequentialProgress(preparedTrigger.id, preparedTrigger.replies);
                    }
                    if (preparedTrigger.followUp != null
                            && preparedTrigger.followUp.replySelection == ReplySelection.SEQUENTIAL) {
                        manager.reconcileSequentialProgress(preparedTrigger.followUp.id, preparedTrigger.followUp.replies);
                    }
                }
            }
        }

        manager.pruneSequentialReplyIndices(configuredSequentialTriggers);

        long globalCooldown = Math.max(config.getGlobalCooldown(), COOLDOWN_SEC);
        synchronized (lock) {
            triggers = prepared;
            triggersSnapshot = prepared.toArray(new PreparedTrigger[0]);
            selfIgnore = config.isSelfIgnore();
            defaultSound = config.getDefaultSound();
            globalCooldownMillis = Math.max(0L, globalCooldown) * 1000L;
            if (nextGlobalAvailable < System.currentTimeMillis()) {
                nextGlobalAvailable = System.currentTimeMillis();
            }
            enabled = config.isEnabled();
        }
    }

    private AutoReplyProfile resolveActiveProfile(AutoReplyConfig config) {
        String activeId = config.getActiveProfileId();
        if (!StringUtil.isNullOrEmpty(activeId)) {
            for (AutoReplyProfile profile : config.getProfiles()) {
                if (profile.getId().equals(activeId)) {
                    return profile;
                }
            }
        }
        if (!config.getProfiles().isEmpty()) {
            return config.getProfiles().get(0);
        }
        return null;
    }

    private void playSoundIfConfigured(String soundFile, String triggerId) {
        if (StringUtil.isNullOrEmpty(soundFile)) {
            return;
        }
        if ("off".equalsIgnoreCase(soundFile)) {
            return;
        }
        try {
            Chatty.updateCustomPathFromSettings(PathType.SOUND);
            Path base = Chatty.getPath(PathType.SOUND);
            Path path = Chatty.toAbsolutePathWdir(base.resolve(soundFile));
            Sound.play(path, 100f, "auto_reply_" + triggerId, 0);
        }
        catch (Exception ex) {
            LOGGER.log(Level.FINE, "Could not play auto reply sound {0}: {1}", new Object[]{soundFile, ex.getMessage()});
        }
    }

    private MatchContext createContext(String text) {
        return new MatchContext(text == null ? "" : text);
    }

    private void rollbackGlobalCooldown(TriggerState state) {
        synchronized (lock) {
            Long reservation = state.getPendingGlobalReservation();
            Long previous = state.getPendingGlobalPrevious();
            if (reservation != null && previous != null && nextGlobalAvailable == reservation) {
                nextGlobalAvailable = previous;
            }
        }
    }

    private long reserveScheduledTime(TriggerState state, long earliestTime, long delayMillis, long cooldownMillis) {
        long requestedTime = Math.max(earliestTime, 0L) + Math.max(delayMillis, 0L);
        long scheduledTime;
        synchronized (lock) {
            scheduledTime = Math.max(requestedTime, nextGlobalAvailable);
            long globalCooldown = Math.max(globalCooldownMillis, 0L);
            long reservation = scheduledTime + globalCooldown;
            state.markPending(scheduledTime, cooldownMillis, reservation, nextGlobalAvailable);
            nextGlobalAvailable = Math.max(nextGlobalAvailable, reservation);
        }
        return scheduledTime;
    }

    public void shutdown() {
        scheduler.shutdownNow();
    }

    private static final class PreparedTrigger {

        private final String id;
        private final Pattern regexPattern;
        private final String plainPattern;
        private final List<String> replies;
        private final Set<String> allowedAuthors;
        private final boolean notify;
        private final String sound;
        private final String patternDisplay;
        private final long cooldownMillis;
        private final long timeWindowMillis;
        private final long requiredUniqueUsers;
        private final long requiredMentionsPerUser;
        private final long chancePercent;
        private final long minDelayMillis;
        private final long maxDelayMillis;
        private final TriggerState state;
        private final ReplySelection replySelection;
        private final boolean loopReplies;
        private final PreparedFollowUp followUp;

        private PreparedTrigger(String id,
                                Pattern regexPattern,
                                String plainPattern,
                                List<String> replies,
                                Set<String> allowedAuthors,
                                boolean notify,
                                String sound,
                                String patternDisplay,
                                long cooldownMillis,
                                long timeWindowMillis,
                                long requiredUniqueUsers,
                                long requiredMentionsPerUser,
                                long chancePercent,
                                long minDelayMillis,
                                long maxDelayMillis,
                                TriggerState state,
                                ReplySelection replySelection,
                                boolean loopReplies,
                                PreparedFollowUp followUp) {
            this.id = id;
            this.regexPattern = regexPattern;
            this.plainPattern = plainPattern;
            this.replies = replies;
            this.allowedAuthors = allowedAuthors;
            this.notify = notify;
            this.sound = sound;
            this.patternDisplay = patternDisplay;
            this.cooldownMillis = cooldownMillis;
            this.timeWindowMillis = timeWindowMillis;
            this.requiredUniqueUsers = requiredUniqueUsers;
            this.requiredMentionsPerUser = requiredMentionsPerUser;
            this.chancePercent = chancePercent;
            this.minDelayMillis = minDelayMillis;
            this.maxDelayMillis = maxDelayMillis;
            this.state = state;
            this.replySelection = replySelection == null ? ReplySelection.RANDOM : replySelection;
            this.loopReplies = loopReplies;
            this.followUp = followUp;
        }

        private static PreparedTrigger create(AutoReplyTrigger trigger, TriggerState state, Map<String, TriggerState> existingStates) {
            if (StringUtil.isNullOrEmpty(trigger.getPattern())) {
                return null;
            }
            List<String> replies = parseReplies(trigger.getReply());
            if (replies.isEmpty()) {
                return null;
            }
            Pattern regex = null;
            String plain = null;
            if (trigger.getPatternType() == PatternType.REGEX) {
                try {
                    regex = Pattern.compile(trigger.getPattern(), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
                }
                catch (PatternSyntaxException ex) {
                    LOGGER.log(Level.WARNING, "Invalid auto reply regex pattern: {0}", trigger.getPattern());
                    return null;
                }
            }
            else {
                plain = normalizeBasic(trigger.getPattern());
                if (plain.isEmpty()) {
                    return null;
                }
            }

            Set<String> allow = toLowerCaseSet(trigger.getAllowAuthors());
            long cooldown = Math.max(0L, trigger.getCooldown()) * 1000L;
            long timeWindow = Math.max(0L, trigger.getTimeWindowSec()) * 1000L;
            long requiredUsers = trigger.getMinUniqueUsers() > 0 ? trigger.getMinUniqueUsers() : 1L;
            long requiredMentions = trigger.getMinMentionsPerUser() > 0 ? trigger.getMinMentionsPerUser() : 1L;
            long chancePercent = Math.max(0L, Math.min(100L, trigger.getChancePercent()));
            long minDelay = Math.max(0L, trigger.getMinDelayMillis());
            long maxDelay = Math.max(minDelay, trigger.getMaxDelayMillis());
            if (state == null) {
                state = new TriggerState();
            }
            PreparedFollowUp followUp = PreparedFollowUp.create(trigger, existingStates);

            return new PreparedTrigger(trigger.getId(), regex, plain, replies, allow,
                    trigger.isNotificationEnabled(), trigger.getSound(), trigger.getPattern(), cooldown,
                    timeWindow, requiredUsers, requiredMentions, chancePercent, minDelay, maxDelay, state,
                    trigger.getReplySelection(), trigger.isLoopReplies(), followUp);
        }

        private static Set<String> toLowerCaseSet(Collection<String> values) {
            if (values == null || values.isEmpty()) {
                return Collections.emptySet();
            }
            Set<String> result = new HashSet<>();
            for (String value : values) {
                if (!StringUtil.isNullOrEmpty(value)) {
                    result.add(value.toLowerCase(Locale.ENGLISH));
                }
            }
            return result;
        }

        private boolean matchesAuthor(String author) {
            String normalized = author.toLowerCase(Locale.ENGLISH);
            if (!allowedAuthors.isEmpty() && !allowedAuthors.contains(normalized)) {
                return false;
            }
            return true;
        }

        private boolean matchesMessage(MatchContext context) {
            if (regexPattern != null) {
                return regexPattern.matcher(context.text).find();
            }
            if (plainPattern == null) {
                return false;
            }
            String normalizedText = normalizeBasic(context.text);
            if (normalizedText.contains(plainPattern)) {
                return true;
            }
            if (plainPattern.startsWith("@")) {
                String patternNoAt = plainPattern.substring(1);
                return !patternNoAt.isEmpty() && normalizedText.contains(patternNoAt);
            }
            return false;
        }

        private TriggerState getState(Map<String, TriggerState> stateById) {
            TriggerState state = stateById.get(id);
            return state != null ? state : this.state;
        }

        private String chooseReply(TriggerState state, String channel) {
            List<String> pool = replies;
            if (pool.isEmpty()) {
                return null;
            }
            if (replySelection == ReplySelection.SEQUENTIAL) {
                int index = state.getCurrentSequentialIndex(channel, pool);
                return pool.get(index);
            }
            int index = ThreadLocalRandom.current().nextInt(pool.size());
            return pool.get(index);
        }

        private void recordSuccessfulSend(TriggerState state, String channel) {
            if (replySelection == ReplySelection.SEQUENTIAL) {
                state.advanceSequentialIndex(channel, replies, loopReplies);
            }
        }

        private boolean shouldAttempt() {
            if (replies.isEmpty() || chancePercent <= 0) {
                return false;
            }
            if (chancePercent >= 100) {
                return true;
            }
            return ThreadLocalRandom.current().nextLong(100) < chancePercent;
        }

        private long getChancePercent() {
            return chancePercent;
        }

        private boolean shouldNotify() {
            return notify;
        }

        private String buildNotificationMessage() {
            return String.format("[Auto Reply] Triggered: %s", patternDisplay);
        }

        private String getPatternDisplay() {
            return patternDisplay;
        }

        private String resolveSound(String defaultSound) {
            String result = sound;
            if (StringUtil.isNullOrEmpty(result)) {
                result = defaultSound;
            }
            return result;
        }

        private long nextDelayMillis() {
            long min = Math.max(0L, minDelayMillis);
            long max = Math.max(min, maxDelayMillis);
            if (max <= min) {
                return min;
            }
            long range = max - min;
            long random = ThreadLocalRandom.current().nextLong(range + 1);
            return min + random;
        }

        private static List<String> parseReplies(String text) {
            return AutoReplyManager.parseReplies(text);
        }

        private static String normalizeBasic(String input) {
            String lowered = input == null ? "" : input.toLowerCase(Locale.ENGLISH);
            return lowered.replaceAll("\\s+", " ").trim();
        }
    }

    private static final class PreparedFollowUp {

        private final String id;
        private final List<String> replies;
        private final long chancePercent;
        private final long cooldownMillis;
        private final long minDelayMillis;
        private final long maxDelayMillis;
        private final boolean notify;
        private final TriggerState state;
        private final ReplySelection replySelection;
        private final boolean loopReplies;

        private PreparedFollowUp(String id, List<String> replies, long chancePercent, long cooldownMillis,
                long minDelayMillis, long maxDelayMillis, boolean notify, TriggerState state,
                ReplySelection replySelection, boolean loopReplies) {
            this.id = id;
            this.replies = replies;
            this.chancePercent = chancePercent;
            this.cooldownMillis = cooldownMillis;
            this.minDelayMillis = minDelayMillis;
            this.maxDelayMillis = maxDelayMillis;
            this.notify = notify;
            this.state = state;
            this.replySelection = replySelection == null ? ReplySelection.RANDOM : replySelection;
            this.loopReplies = loopReplies;
        }

        private static PreparedFollowUp create(AutoReplyTrigger trigger, Map<String, TriggerState> existingStates) {
            FollowUpReply followUpReply = trigger.getFollowUpReply();
            if (followUpReply == null || !followUpReply.isConfigured()) {
                return null;
            }
            List<String> replies = AutoReplyManager.parseReplies(followUpReply.getReply());
            if (replies.isEmpty()) {
                return null;
            }
            String id = AutoReplyManager.buildFollowUpTriggerId(trigger.getId());
            TriggerState state = existingStates == null ? null : existingStates.get(id);
            if (state == null) {
                state = new TriggerState();
            }
            long minDelay = Math.max(0L, followUpReply.getMinDelayMillis());
            long maxDelay = Math.max(minDelay, followUpReply.getMaxDelayMillis());
            long cooldown = Math.max(0L, followUpReply.getCooldown()) * 1000L;
            return new PreparedFollowUp(id, replies, followUpReply.getChancePercent(), cooldown,
                    minDelay, maxDelay, followUpReply.isNotificationEnabled(), state, followUpReply.getReplySelection(),
                    followUpReply.isLoopReplies());
        }

        private boolean shouldAttempt() {
            if (replies.isEmpty() || chancePercent <= 0) {
                return false;
            }
            if (chancePercent >= 100) {
                return true;
            }
            return ThreadLocalRandom.current().nextLong(100) < chancePercent;
        }

        private long getChancePercent() {
            return chancePercent;
        }

        private String chooseReply(String channel) {
            if (replies.isEmpty()) {
                return null;
            }
            if (replySelection == ReplySelection.SEQUENTIAL) {
                int index = state.getCurrentSequentialIndex(channel, replies);
                return replies.get(index);
            }
            int index = ThreadLocalRandom.current().nextInt(replies.size());
            return replies.get(index);
        }

        private void recordSuccessfulSend(String channel) {
            if (replySelection == ReplySelection.SEQUENTIAL) {
                state.advanceSequentialIndex(channel, replies, loopReplies);
            }
        }

        private boolean shouldNotify() {
            return notify;
        }

        private String buildNotificationMessage(String patternDisplay) {
            return String.format("[Auto Reply] Second reply triggered: %s", patternDisplay);
        }

        private long nextDelayMillis() {
            long min = Math.max(0L, minDelayMillis);
            long max = Math.max(min, maxDelayMillis);
            if (max <= min) {
                return min;
            }
            long range = max - min;
            long random = ThreadLocalRandom.current().nextLong(range + 1);
            return min + random;
        }
    }

    private static final class MatchContext {

        final String text;

        MatchContext(String text) {
            this.text = text;
        }
    }

    private static final class TriggerState {

        private final Map<String, Deque<MatchEntry>> matches = new HashMap<>();
        private long nextAvailableTime = 0L;
        private boolean pending;
        private Long pendingGlobalReservation;
        private Long pendingGlobalPrevious;
        /**
         * Tracks sequential reply progression per channel. This is kept in memory during runtime and
         * synchronized to {@link AutoReplyManager} so it can be restored across reloads.
         */
        private final Map<String, AutoReplyManager.SequentialProgress> sequentialProgressByChannel = new HashMap<>();

        private synchronized void recordMatch(String user, long timestamp, long requiredMentions, long windowMillis) {
            String key = user.toLowerCase(Locale.ENGLISH);
            Deque<MatchEntry> entries = matches.computeIfAbsent(key, k -> new ArrayDeque<>());
            entries.addLast(new MatchEntry(timestamp));
            pruneEntries(entries, timestamp, requiredMentions, windowMillis);
        }

        private synchronized boolean isReady(long requiredUsers, long requiredMentions, long windowMillis, long now) {
            pruneAll(now, requiredMentions, windowMillis);
            int matchesFound = 0;
            for (Deque<MatchEntry> entries : matches.values()) {
                if (requiredMentions <= 1) {
                    if (!entries.isEmpty()) {
                        matchesFound++;
                    }
                }
                else if (entries.size() >= requiredMentions) {
                    matchesFound++;
                }
                if (matchesFound >= requiredUsers) {
                    return true;
                }
            }
            return false;
        }

        private synchronized boolean isCooldownComplete(long now) {
            return !pending && now >= nextAvailableTime;
        }

        private synchronized void markPending(long scheduledTime, long cooldownMillis, long globalReservation, long previousGlobal) {
            pending = true;
            long next = cooldownMillis > 0 ? scheduledTime + cooldownMillis : scheduledTime;
            nextAvailableTime = Math.max(nextAvailableTime, next);
            pendingGlobalReservation = globalReservation;
            pendingGlobalPrevious = previousGlobal;
        }

        private synchronized void markCooldown(long timestamp) {
            nextAvailableTime = Math.max(nextAvailableTime, timestamp);
            pending = false;
            pendingGlobalReservation = null;
            pendingGlobalPrevious = null;
        }

        private synchronized void reset() {
            matches.clear();
        }

        private synchronized void ensureSequentialProgress(String channel, String triggerId, AutoReplyManager manager) {
            if (StringUtil.isNullOrEmpty(channel)) {
                return;
            }
            AutoReplyManager.SequentialProgress stored = manager.getSequentialProgress(channel, triggerId);
            sequentialProgressByChannel.put(channel, stored);
        }

        private synchronized AutoReplyManager.SequentialProgress getSequentialProgress(String channel, List<String> replies) {
            if (StringUtil.isNullOrEmpty(channel)) {
                return AutoReplyManager.normalizeSequentialProgress(null, replies);
            }
            AutoReplyManager.SequentialProgress progress = sequentialProgressByChannel.get(channel);
            AutoReplyManager.SequentialProgress normalized = AutoReplyManager.normalizeSequentialProgress(progress, replies);
            sequentialProgressByChannel.put(channel, normalized);
            return normalized;
        }

        private synchronized int getCurrentSequentialIndex(String channel, List<String> replies) {
            AutoReplyManager.SequentialProgress progress = getSequentialProgress(channel, replies);
            return progress.getIndex();
        }

        private synchronized void advanceSequentialIndex(String channel, List<String> replies, boolean loop) {
            if (StringUtil.isNullOrEmpty(channel)) {
                return;
            }
            int totalReplies = replies.size();
            if (totalReplies <= 0) {
                sequentialProgressByChannel.put(channel, new AutoReplyManager.SequentialProgress(0, null));
                return;
            }
            AutoReplyManager.SequentialProgress progress = getSequentialProgress(channel, replies);
            int index = progress.getIndex();
            if (index < totalReplies - 1) {
                index++;
            }
            else if (loop) {
                index = 0;
            }
            else {
                index = totalReplies - 1;
            }
            String reply = replies.get(index);
            sequentialProgressByChannel.put(channel, new AutoReplyManager.SequentialProgress(index, reply));
        }

        private synchronized void cancelPending() {
            pending = false;
            pendingGlobalReservation = null;
            pendingGlobalPrevious = null;
        }

        private synchronized Long getPendingGlobalReservation() {
            return pendingGlobalReservation;
        }

        private synchronized Long getPendingGlobalPrevious() {
            return pendingGlobalPrevious;
        }

        private void pruneAll(long now, long requiredMentions, long windowMillis) {
            if (matches.isEmpty()) {
                return;
            }
            long cutoff = windowMillis > 0 ? now - windowMillis : Long.MIN_VALUE;
            Set<String> remove = new HashSet<>();
            for (Map.Entry<String, Deque<MatchEntry>> entry : matches.entrySet()) {
                Deque<MatchEntry> values = entry.getValue();
                pruneQueue(values, cutoff, requiredMentions);
                if (values.isEmpty()) {
                    remove.add(entry.getKey());
                }
            }
            for (String key : remove) {
                matches.remove(key);
            }
        }

        private void pruneEntries(Deque<MatchEntry> queue, long now, long requiredMentions, long windowMillis) {
            long cutoff = windowMillis > 0 ? now - windowMillis : Long.MIN_VALUE;
            pruneQueue(queue, cutoff, requiredMentions);
        }

        private void pruneQueue(Deque<MatchEntry> queue, long cutoff, long requiredMentions) {
            while (!queue.isEmpty() && queue.peekFirst().timestamp < cutoff) {
                queue.pollFirst();
            }
            if (requiredMentions > 0) {
                while (queue.size() > requiredMentions) {
                    queue.pollFirst();
                }
            }
        }

        private static final class MatchEntry {

            final long timestamp;

            MatchEntry(long timestamp) {
                this.timestamp = timestamp;
            }
        }
    }

    private static final class TriggerThreadFactory implements ThreadFactory {

        @Override
        public Thread newThread(Runnable r) {
            Thread thread = new Thread(r, "AutoReplyScheduler");
            thread.setDaemon(true);
            return thread;
        }
    }
}
