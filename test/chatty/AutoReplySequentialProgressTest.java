package chatty;

import chatty.AutoReplyManager.AutoReplyConfig;
import chatty.AutoReplyManager.AutoReplyProfile;
import chatty.AutoReplyManager.AutoReplyTrigger;
import chatty.AutoReplyManager.ReplySelection;
import chatty.util.settings.FileManager;
import chatty.util.settings.Setting;
import chatty.util.settings.Settings;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import org.junit.Test;

import static org.junit.Assert.*;

public class AutoReplySequentialProgressTest {

    @Test
    public void sequentialProgressPersistsAcrossRestart() throws Exception {
        Path basePath = Files.createTempDirectory("auto-reply-progress");
        FileManager fileManager = new FileManager(basePath, basePath.resolve("backup"));
        fileManager.add("settings", "settings.json", false, null);

        Settings settings = new Settings("settings", fileManager);
        addAutoReplySettings(settings);

        AutoReplyManager manager = new AutoReplyManager(settings);
        AutoReplyConfig config = createSequentialConfig();
        manager.applyConfig(config);
        settings.saveSettingsToJson(true);

        String triggerId = config.getProfiles().get(0).getTriggers().get(0).getId();
        manager.storeSequentialProgress("#testchannel", triggerId, 1, "second");

        FileManager reloadFileManager = new FileManager(basePath, basePath.resolve("backup"));
        reloadFileManager.add("settings", "settings.json", false, null);
        Settings reloadedSettings = new Settings("settings", reloadFileManager);
        addAutoReplySettings(reloadedSettings);
        reloadedSettings.loadSettingsFromJson();
        AutoReplyManager reloadedManager = new AutoReplyManager(reloadedSettings);

        AutoReplyManager.SequentialProgress progress = reloadedManager.getSequentialProgress("#testchannel", triggerId);
        assertEquals(1, progress.getIndex());
    }

    @Test
    public void followUpReplyConfigurationPersistsAcrossRestart() throws Exception {
        Path basePath = Files.createTempDirectory("auto-reply-follow-up");
        FileManager fileManager = new FileManager(basePath, basePath.resolve("backup"));
        fileManager.add("settings", "settings.json", false, null);

        Settings settings = new Settings("settings", fileManager);
        addAutoReplySettings(settings);

        AutoReplyManager manager = new AutoReplyManager(settings);
        AutoReplyConfig config = createSequentialConfig();
        AutoReplyTrigger trigger = config.getProfiles().get(0).getTriggers().get(0);
        trigger.setChancePercent(55);
        trigger.setNotificationEnabled(true);
        AutoReplyTrigger.FollowUpReply followUp = trigger.getFollowUpReply();
        followUp.setEnabled(true);
        followUp.setReply("after one\nafter two");
        followUp.setChancePercent(35);
        followUp.setCooldown(42);
        followUp.setMinDelayMillis(2500);
        followUp.setMaxDelayMillis(5000);
        followUp.setNotificationEnabled(true);
        followUp.setReplySelection(ReplySelection.SEQUENTIAL);
        followUp.setLoopReplies(true);
        manager.applyConfig(config);
        settings.saveSettingsToJson(true);

        FileManager reloadFileManager = new FileManager(basePath, basePath.resolve("backup"));
        reloadFileManager.add("settings", "settings.json", false, null);
        Settings reloadedSettings = new Settings("settings", reloadFileManager);
        addAutoReplySettings(reloadedSettings);
        reloadedSettings.loadSettingsFromJson();
        AutoReplyManager reloadedManager = new AutoReplyManager(reloadedSettings);

        AutoReplyTrigger reloadedTrigger = reloadedManager.getConfig().getProfiles().get(0).getTriggers().get(0);
        assertEquals(55, reloadedTrigger.getChancePercent());
        assertTrue(reloadedTrigger.isNotificationEnabled());
        AutoReplyTrigger.FollowUpReply reloadedFollowUp = reloadedTrigger.getFollowUpReply();
        assertTrue(reloadedFollowUp.isEnabled());
        assertEquals("after one\nafter two", reloadedFollowUp.getReply());
        assertEquals(35, reloadedFollowUp.getChancePercent());
        assertEquals(42, reloadedFollowUp.getCooldown());
        assertEquals(2500, reloadedFollowUp.getMinDelayMillis());
        assertEquals(5000, reloadedFollowUp.getMaxDelayMillis());
        assertTrue(reloadedFollowUp.isNotificationEnabled());
        assertEquals(ReplySelection.SEQUENTIAL, reloadedFollowUp.getReplySelection());
        assertTrue(reloadedFollowUp.isLoopReplies());
    }

    @Test
    public void emojiRepliesPersistAcrossRestart() throws Exception {
        Path basePath = Files.createTempDirectory("auto-reply-emoji");
        FileManager fileManager = new FileManager(basePath, basePath.resolve("backup"));
        fileManager.add("settings", "settings.json", false, null);

        Settings settings = new Settings("settings", fileManager);
        addAutoReplySettings(settings);

        AutoReplyManager manager = new AutoReplyManager(settings);
        AutoReplyConfig config = createSequentialConfig();
        AutoReplyTrigger trigger = config.getProfiles().get(0).getTriggers().get(0);
        trigger.setReply("hello 👋\nfamily 👨‍👩‍👧‍👦\nheart ❤️");
        AutoReplyTrigger.FollowUpReply followUp = trigger.getFollowUpReply();
        followUp.setEnabled(true);
        followUp.setReply("done ✅\nparty 🎉");

        manager.applyConfig(config);
        settings.saveSettingsToJson(true);

        FileManager reloadFileManager = new FileManager(basePath, basePath.resolve("backup"));
        reloadFileManager.add("settings", "settings.json", false, null);
        Settings reloadedSettings = new Settings("settings", reloadFileManager);
        addAutoReplySettings(reloadedSettings);
        reloadedSettings.loadSettingsFromJson();
        AutoReplyManager reloadedManager = new AutoReplyManager(reloadedSettings);

        AutoReplyTrigger reloadedTrigger = reloadedManager.getConfig().getProfiles().get(0).getTriggers().get(0);
        assertEquals("hello 👋\nfamily 👨‍👩‍👧‍👦\nheart ❤️", reloadedTrigger.getReply());
        assertEquals("done ✅\nparty 🎉", reloadedTrigger.getFollowUpReply().getReply());
    }

    @Test
    public void parseRepliesKeepsEmojiAtEndOfMessage() {
        assertEquals(
                java.util.Arrays.asList("wave 👋", "family 👨‍👩‍👧‍👦", "heart ❤️"),
                AutoReplyManager.parseReplies("wave 👋\nfamily 👨‍👩‍👧‍👦\nheart ❤️"));
    }

    private static AutoReplyConfig createSequentialConfig() {
        AutoReplyConfig config = new AutoReplyConfig();
        AutoReplyProfile profile = AutoReplyProfile.create("default");
        AutoReplyTrigger trigger = AutoReplyTrigger.create();
        trigger.setPattern("hello");
        trigger.setReply("first\nsecond");
        trigger.setReplySelection(ReplySelection.SEQUENTIAL);
        profile.addTrigger(trigger);
        config.getProfiles().add(profile);
        config.setActiveProfileId(profile.getId());
        return config;
    }

    private static void addAutoReplySettings(Settings settings) {
        settings.addList("autoReplyProfiles", new ArrayList<>(), Setting.MAP);
        settings.addString("autoReplyActiveProfile", "default");
        settings.addLong("autoReplyGlobalCooldown", 0);
        settings.addBoolean("autoReplySelfIgnore", true);
        settings.addBoolean("autoReplyDefaultNotification", false);
        settings.addString("autoReplyDefaultSound", "");
        settings.addBoolean("autoReplyEnabled", true);
        settings.addMap("autoReplySequentialProgress", new java.util.HashMap<>(), Setting.MAP);
    }
}
