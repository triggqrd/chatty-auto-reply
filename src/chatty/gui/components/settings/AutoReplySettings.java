package chatty.gui.components.settings;

import chatty.AutoReplyManager;
import chatty.AutoReplyManager.AutoReplyConfig;
import chatty.AutoReplyManager.AutoReplyProfile;
import chatty.AutoReplyManager.AutoReplyTrigger;
import chatty.AutoReplyManager.PatternType;
import chatty.AutoReplyManager.ReplySelection;
import chatty.Helper;
import chatty.SleepUntilLiveManager;
import chatty.gui.GuiUtil;
import chatty.lang.Language;
import chatty.util.StringUtil;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.Rectangle;
import java.awt.event.ActionListener;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import javax.swing.BoxLayout;
import javax.swing.BorderFactory;
import javax.swing.DefaultComboBoxModel;
import javax.swing.DefaultListCellRenderer;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.ButtonGroup;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.Scrollable;
import javax.swing.JSpinner;
import javax.swing.JRadioButton;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.border.EmptyBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.event.ListSelectionListener;

/**
 * Settings panel for configuring auto reply profiles and triggers.
 */
public class AutoReplySettings extends SettingsPanel {

    private static final String EMOJI_CODE_TOOLTIP = "<html>"
            + "Emoji codes are supported here, for example <code>:joy:</code> or "
            + "<code>:face_with_tears_of_joy:</code>."
            + "<br>To discover codes, use the normal chat input: type <code>:</code> and press TAB."
            + "</html>";

    private final SettingsDialog dialog;
    private final AutoReplyManager autoReplyManager;

    private AutoReplyConfig config = new AutoReplyConfig();

    private final DefaultListModel<AutoReplyProfile> profileModel = new DefaultListModel<>();
    private final JList<AutoReplyProfile> profileList = new JList<>(profileModel);

    private final JComboBox<ActiveProfileItem> activeProfileCombo = new JComboBox<>();
    private final JSpinner globalCooldownSpinner = new JSpinner(new SpinnerNumberModel(0L, 0L, Long.MAX_VALUE, 1L));
    private final JCheckBox selfIgnoreCheck = new JCheckBox(Language.getString("settings.autoReply.selfIgnore"));
    private final JCheckBox defaultNotificationCheck = new JCheckBox(Language.getString("settings.autoReply.defaultNotification"));
    private final JComboBox<String> defaultSoundCombo = new JComboBox<>(new String[]{"", "off", "ding.wav"});
    private final JPanel triggerEditorsPanel = new ScrollableTriggerPanel();
    private final List<TriggerEditorPanel> triggerEditors = new ArrayList<>();
    private final JLabel validationLabel = new JLabel();
    private final JTextField sequentialChannelField = new JTextField();
    private final JButton resetAllSequentialButton = new JButton(Language.getString("settings.autoReply.sequential.resetAll"));
    private AutoReplyManager.SequentialProgressListener sequentialProgressListener;
    private final Timer validationDebounce;
    private final SleepUntilLiveSettings sleepUntilLiveSettings;

    public AutoReplySettings(SettingsDialog dialog, AutoReplyManager autoReplyManager) {
        super(true);
        this.dialog = dialog;
        this.autoReplyManager = autoReplyManager;
        this.sleepUntilLiveSettings = new SleepUntilLiveSettings(dialog, null, autoReplyManager);
        this.validationDebounce = new Timer(150, e -> refreshValidationNow());
        this.validationDebounce.setRepeats(false);
        buildUi();
        installListeners();
        updateActiveProfileCombo();
        validationLabel.setForeground(Color.GRAY);
        validationLabel.setText(Language.getString("settings.autoReply.triggers.help"));
        initSequentialChannel();
        sequentialProgressListener = this::refreshSequentialIndicators;
        autoReplyManager.addSequentialProgressListener(sequentialProgressListener);
    }

    @Override
    public void removeNotify() {
        autoReplyManager.removeSequentialProgressListener(sequentialProgressListener);
        super.removeNotify();
    }

    private void buildUi() {
        JPanel globalPanel = addTitledPanel(Language.getString("settings.section.autoReplyGlobal"), 0);
        globalPanel.setLayout(new GridBagLayout());

        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(3, 3, 3, 3);
        gbc.gridx = 0;
        gbc.gridy = 0;
        gbc.anchor = GridBagConstraints.WEST;
        globalPanel.add(new JLabel(Language.getString("settings.autoReply.activeProfile")), gbc);

        gbc.gridx = 1;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weightx = 1;
        activeProfileCombo.setRenderer(new ActiveProfileRenderer());
        globalPanel.add(activeProfileCombo, gbc);

        gbc.gridy++;
        gbc.gridx = 0;
        gbc.weightx = 0;
        gbc.fill = GridBagConstraints.NONE;
        globalPanel.add(new JLabel(Language.getString("settings.autoReply.globalCooldown")), gbc);

        gbc.gridx = 1;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        globalCooldownSpinner.setPreferredSize(new Dimension(120, globalCooldownSpinner.getPreferredSize().height));
        globalPanel.add(globalCooldownSpinner, gbc);

        gbc.gridy++;
        gbc.gridx = 0;
        gbc.gridwidth = 2;
        globalPanel.add(selfIgnoreCheck, gbc);

        gbc.gridy++;
        globalPanel.add(defaultNotificationCheck, gbc);

        gbc.gridy++;
        gbc.gridwidth = 1;
        gbc.gridx = 0;
        globalPanel.add(new JLabel(Language.getString("settings.autoReply.defaultSound")), gbc);

        gbc.gridx = 1;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        defaultSoundCombo.setEditable(true);
        defaultSoundCombo.setRenderer(new SoundRenderer());
        globalPanel.add(defaultSoundCombo, gbc);

        GridBagConstraints containerGbc = getGbc(1);
        containerGbc.fill = GridBagConstraints.BOTH;
        containerGbc.weighty = 1;
        containerGbc.insets = new Insets(10, 7, 4, 7);
        JPanel content = new JPanel(new GridBagLayout());
        addPanel(content, containerGbc);

        JPanel profilesPanel = createProfilesPanel();
        JPanel triggersPanel = createTriggersPanel();

        GridBagConstraints contentConstraints = new GridBagConstraints();
        // Give the profiles panel a smaller default portion of horizontal space so triggers get more room
        contentConstraints.insets = new Insets(0, 0, 0, 5);
        contentConstraints.gridx = 0;
        contentConstraints.gridy = 0;
        contentConstraints.fill = GridBagConstraints.BOTH;
        // Favor triggers panel by default while still allowing resizing
        contentConstraints.weightx = 0.22;
        contentConstraints.weighty = 1;
        content.add(profilesPanel, contentConstraints);

        contentConstraints.insets = new Insets(0, 5, 0, 0);
        contentConstraints.gridx = 1;
        contentConstraints.weightx = 0.78;
        content.add(triggersPanel, contentConstraints);

        // Sleep-Until-Live section embedded at bottom
        sleepUntilLiveSettings.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createTitledBorder("Sleep Until Live"),
                BorderFactory.createEmptyBorder(2, 2, 5, 2)));
        GridBagConstraints sleepGbc = getGbc(2);
        sleepGbc.fill = GridBagConstraints.HORIZONTAL;
        sleepGbc.weighty = 0;
        addPanel(sleepUntilLiveSettings, sleepGbc);
    }

    private JPanel createProfilesPanel() {
        JPanel panel = createTitledPanel(Language.getString("settings.section.autoReplyProfiles"));
        panel.setLayout(new GridBagLayout());

        profileList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        profileList.setCellRenderer(new ProfileRenderer());
        profileList.setVisibleRowCount(10);
        JScrollPane scroll = new JScrollPane(profileList);
        // Narrower default width but still resizable with the container
        scroll.setPreferredSize(new Dimension(140, 220));

        GridBagConstraints gbc = new GridBagConstraints();
        gbc.gridx = 0;
        gbc.gridy = 0;
        gbc.gridwidth = 2;
        gbc.fill = GridBagConstraints.BOTH;
        gbc.weightx = 1;
        gbc.weighty = 1;
        panel.add(scroll, gbc);

        JPanel buttons = new JPanel();
        JButton add = new JButton(Language.getString("settings.autoReply.profiles.add"));
        GuiUtil.smallButtonInsets(add);
        add.addActionListener(e -> addProfile());
        buttons.add(add);

        JButton rename = new JButton(Language.getString("settings.autoReply.profiles.rename"));
        GuiUtil.smallButtonInsets(rename);
        rename.addActionListener(e -> renameProfile());
        buttons.add(rename);

        JButton duplicate = new JButton(Language.getString("settings.autoReply.profiles.duplicate"));
        GuiUtil.smallButtonInsets(duplicate);
        duplicate.addActionListener(e -> duplicateProfile());
        buttons.add(duplicate);

        JButton delete = new JButton(Language.getString("settings.autoReply.profiles.delete"));
        GuiUtil.smallButtonInsets(delete);
        delete.addActionListener(e -> deleteProfile());
        buttons.add(delete);

        gbc.gridy = 1;
        gbc.gridwidth = 2;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weighty = 0;
        panel.add(buttons, gbc);

        JLabel help = new JLabel(Language.getString("settings.autoReply.profiles.help"));
        help.setForeground(Color.GRAY);
        gbc.gridy = 2;
        panel.add(help, gbc);

        // Prefer a modest minimum width so it doesn't dominate the layout
        panel.setMinimumSize(new Dimension(120, 100));
        panel.setPreferredSize(new Dimension(160, 300));

        return panel;
    }

    private JPanel createTriggersPanel() {
        JPanel panel = createTitledPanel(Language.getString("settings.section.autoReplyTriggers"));
        panel.setLayout(new GridBagLayout());

        JPanel sequentialControls = new JPanel(new GridBagLayout());
        sequentialControls.setOpaque(false);
        GridBagConstraints controlsGbc = new GridBagConstraints();
        controlsGbc.insets = new Insets(0, 3, 0, 3);
        controlsGbc.anchor = GridBagConstraints.WEST;
        controlsGbc.gridx = 0;
        sequentialControls.add(new JLabel(Language.getString("settings.autoReply.sequential.channel")), controlsGbc);
        controlsGbc.gridx++;
        controlsGbc.fill = GridBagConstraints.HORIZONTAL;
        controlsGbc.weightx = 1;
        sequentialChannelField.setPreferredSize(new Dimension(140, sequentialChannelField.getPreferredSize().height));
        sequentialControls.add(sequentialChannelField, controlsGbc);
        controlsGbc.gridx++;
        controlsGbc.fill = GridBagConstraints.NONE;
        controlsGbc.weightx = 0;
        GuiUtil.smallButtonInsets(resetAllSequentialButton);
        resetAllSequentialButton.addActionListener(e -> {
            autoReplyManager.resetAllSequentialProgress();
            refreshSequentialIndicators();
        });
        sequentialControls.add(resetAllSequentialButton, controlsGbc);

        triggerEditorsPanel.setLayout(new BoxLayout(triggerEditorsPanel, BoxLayout.Y_AXIS));
        triggerEditorsPanel.setOpaque(false);
        JScrollPane triggerScroll = new JScrollPane(triggerEditorsPanel);
        // Slightly larger preferred size for the triggers area; actual layout will favor this panel
        triggerScroll.setPreferredSize(new Dimension(520, 260));
        triggerScroll.setHorizontalScrollBarPolicy(JScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED);
        triggerScroll.getHorizontalScrollBar().setUnitIncrement(24);
        // Make mouse wheel scroll more responsive: larger unit increment and a sensible block increment
        triggerScroll.getVerticalScrollBar().setUnitIncrement(24);
        triggerScroll.getVerticalScrollBar().setBlockIncrement( Math.max(100, triggerScroll.getViewport().getViewRect().height - 20) );
        // Update block increment on viewport resize so page-scroll behaves consistently
        triggerScroll.getViewport().addChangeListener(e -> {
            int h = triggerScroll.getViewport().getViewRect().height;
            triggerScroll.getVerticalScrollBar().setBlockIncrement(Math.max(100, h - 20));
        });

        GridBagConstraints gbc = new GridBagConstraints();
        gbc.gridx = 0;
        gbc.gridy = 0;
        gbc.weightx = 1;
        gbc.weighty = 1;
        gbc.fill = GridBagConstraints.BOTH;
        panel.add(triggerScroll, gbc);

        gbc.gridy++;
        gbc.weighty = 0;
        gbc.insets = new Insets(6, 0, 0, 0);
        gbc.fill = GridBagConstraints.HORIZONTAL;
        panel.add(sequentialControls, gbc);

        JPanel buttons = new JPanel();
        JButton add = new JButton(Language.getString("settings.autoReply.triggers.add"));
        GuiUtil.smallButtonInsets(add);
        add.addActionListener(e -> addTrigger());
        buttons.add(add);

        gbc.gridy++;
        gbc.weighty = 0;
        gbc.insets = new Insets(8, 0, 0, 0);
        gbc.fill = GridBagConstraints.NONE;
        gbc.anchor = GridBagConstraints.WEST;
        panel.add(buttons, gbc);

        gbc.gridy++;
        gbc.insets = new Insets(4, 0, 0, 0);
        gbc.fill = GridBagConstraints.HORIZONTAL;
        validationLabel.setForeground(Color.GRAY);
        panel.add(validationLabel, gbc);

        return panel;
    }

    private void installListeners() {
        profileList.addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                showProfile(profileList.getSelectedValue());
            }
        });

        Timer channelDebounce = new Timer(300, e -> refreshSequentialIndicators());
        channelDebounce.setRepeats(false);
        sequentialChannelField.getDocument().addDocumentListener(documentListener(channelDebounce::restart));

        defaultSoundCombo.addActionListener(e -> updateDefaultSound());
        installComboEditorListener(defaultSoundCombo, this::updateDefaultSound);

        globalCooldownSpinner.addChangeListener(e -> config.setGlobalCooldown(((Number) globalCooldownSpinner.getValue()).longValue()));
        selfIgnoreCheck.addActionListener(e -> config.setSelfIgnore(selfIgnoreCheck.isSelected()));
        defaultNotificationCheck.addActionListener(e -> config.setDefaultNotification(defaultNotificationCheck.isSelected()));
        activeProfileCombo.addActionListener(e -> {
            ActiveProfileItem item = (ActiveProfileItem) activeProfileCombo.getSelectedItem();
            if (item != null) {
                config.setActiveProfileId(item.id);
                profileList.repaint();
                refreshValidation();
            }
        });
    }

    private void installComboEditorListener(JComboBox<String> combo, Runnable action) {
        Component editorComponent = combo.getEditor().getEditorComponent();
        if (editorComponent instanceof JTextField) {
            ((JTextField) editorComponent).getDocument().addDocumentListener(documentListener(action));
        }
    }

    private DocumentListener documentListener(Runnable action) {
        return new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                action.run();
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                action.run();
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                action.run();
            }
        };
    }

    public void setData(AutoReplyConfig config) {
        this.config = config.copy();
        profileModel.clear();
        for (AutoReplyProfile profile : this.config.getProfiles()) {
            profileModel.addElement(profile);
        }
        if (!profileModel.isEmpty()) {
            int index = 0;
            String activeId = this.config.getActiveProfileId();
            for (int i = 0; i < profileModel.size(); i++) {
                if (profileModel.getElementAt(i).getId().equals(activeId)) {
                    index = i;
                    break;
                }
            }
            profileList.setSelectedIndex(index);
        } else {
            showProfile(null);
        }
        updateActiveProfileCombo();
        globalCooldownSpinner.setValue(Long.valueOf(this.config.getGlobalCooldown()));
        selfIgnoreCheck.setSelected(this.config.isSelfIgnore());
        defaultNotificationCheck.setSelected(this.config.isDefaultNotification());
        String defaultSound = this.config.getDefaultSound();
        defaultSoundCombo.setSelectedItem(defaultSound == null ? "" : defaultSound);
        refreshSequentialIndicators();
    }

    public AutoReplyConfig getData() {
        updateDefaultSound();
        config.setGlobalCooldown(((Number) globalCooldownSpinner.getValue()).longValue());
        config.setSelfIgnore(selfIgnoreCheck.isSelected());
        config.setDefaultNotification(defaultNotificationCheck.isSelected());
        ActiveProfileItem active = (ActiveProfileItem) activeProfileCombo.getSelectedItem();
        if (active != null) {
            config.setActiveProfileId(active.id);
        }
        return config.copy();
    }

    public void setSleepConfig(SleepUntilLiveManager.Config sleepConfig) {
        sleepUntilLiveSettings.setData(sleepConfig);
    }

    public SleepUntilLiveManager.Config getSleepConfig() {
        return sleepUntilLiveSettings.getData();
    }

    private void addProfile() {
        String name = promptProfileName(null);
        if (name == null) {
            return;
        }
        AutoReplyProfile profile = AutoReplyProfile.create(name);
        config.getProfiles().add(profile);
        profileModel.addElement(profile);
        profileList.setSelectedValue(profile, true);
        updateActiveProfileCombo();
    }

    private void renameProfile() {
        AutoReplyProfile profile = profileList.getSelectedValue();
        if (profile == null) {
            return;
        }
        String name = promptProfileName(profile.getName());
        if (name == null) {
            return;
        }
        profile.setName(name);
        profileList.repaint();
        updateActiveProfileCombo();
    }

    private void duplicateProfile() {
        AutoReplyProfile profile = profileList.getSelectedValue();
        if (profile == null) {
            return;
        }
        AutoReplyProfile copy = profile.duplicate();
        copy.setName(profile.getName() + " " + Language.getString("settings.autoReply.profile.copySuffix"));
        config.getProfiles().add(copy);
        profileModel.addElement(copy);
        profileList.setSelectedValue(copy, true);
        updateActiveProfileCombo();
    }

    private void deleteProfile() {
        AutoReplyProfile profile = profileList.getSelectedValue();
        if (profile == null) {
            return;
        }
        int result = JOptionPane.showConfirmDialog(dialog,
                String.format(Language.getString("settings.autoReply.profiles.delete.confirm"), profile.getName()),
                Language.getString("settings.autoReply.profiles.delete"),
                JOptionPane.OK_CANCEL_OPTION);
        if (result != JOptionPane.OK_OPTION) {
            return;
        }
        config.getProfiles().remove(profile);
        profileModel.removeElement(profile);
        if (Objects.equals(config.getActiveProfileId(), profile.getId())) {
            config.setActiveProfileId("default");
        }
        updateActiveProfileCombo();
        if (!profileModel.isEmpty()) {
            profileList.setSelectedIndex(0);
        } else {
            showProfile(null);
        }
    }

    private void addTrigger() {
        AutoReplyProfile profile = profileList.getSelectedValue();
        if (profile == null) {
            return;
        }
        AutoReplyTrigger trigger = AutoReplyTrigger.create();
        trigger.setNotificationEnabled(config.isDefaultNotification());
        trigger.setSound(config.getDefaultSound());
        profile.addTrigger(trigger);
        addTriggerEditor(profile, trigger);
        triggerEditorsPanel.revalidate();
        triggerEditorsPanel.repaint();
        refreshValidation();
        refreshSequentialIndicators();
    }

    private void addTriggerEditor(AutoReplyProfile profile, AutoReplyTrigger trigger) {
        TriggerEditorPanel editor = new TriggerEditorPanel(profile, trigger);
        triggerEditors.add(editor);
        triggerEditorsPanel.add(editor);
    }

    private void duplicateTrigger(TriggerEditorPanel editor) {
        AutoReplyTrigger copy = editor.trigger.copyWithNewId();
        editor.profile.addTrigger(copy);
        addTriggerEditor(editor.profile, copy);
        triggerEditorsPanel.revalidate();
        triggerEditorsPanel.repaint();
        refreshValidation();
    }

    private void removeTrigger(TriggerEditorPanel editor) {
        String label = StringUtil.isNullOrEmpty(editor.trigger.getPattern())
                ? Language.getString("settings.autoReply.trigger.unnamed")
                : editor.trigger.getPattern();
        int result = JOptionPane.showConfirmDialog(dialog,
                String.format(Language.getString("settings.autoReply.triggers.delete.confirm"), label),
                Language.getString("settings.autoReply.triggers.delete"),
                JOptionPane.OK_CANCEL_OPTION);
        if (result != JOptionPane.OK_OPTION) {
            return;
        }
        editor.profile.getTriggers().remove(editor.trigger);
        triggerEditors.remove(editor);
        triggerEditorsPanel.remove(editor);
        triggerEditorsPanel.revalidate();
        triggerEditorsPanel.repaint();
        refreshValidation();
    }

    private void showProfile(AutoReplyProfile profile) {
        // Hide during rebuild to prevent intermediate layout passes
        triggerEditorsPanel.setVisible(false);
        triggerEditors.clear();
        triggerEditorsPanel.removeAll();
        if (profile != null) {
            for (AutoReplyTrigger trigger : profile.getTriggers()) {
                addTriggerEditor(profile, trigger);
            }
        }
        triggerEditorsPanel.setVisible(true);
        triggerEditorsPanel.revalidate();
        triggerEditorsPanel.repaint();
        refreshValidation();
    }

    private void refreshValidation() {
        validationDebounce.restart();
    }

    private void refreshValidationNow() {
        AutoReplyProfile profile = profileList.getSelectedValue();
        if (profile == null) {
            validationLabel.setForeground(Color.GRAY);
            validationLabel.setText(Language.getString("settings.autoReply.triggers.help"));
            return;
        }
        for (AutoReplyTrigger trigger : profile.getTriggers()) {
            String error = validateTrigger(trigger);
            if (error != null) {
                validationLabel.setForeground(Color.RED);
                validationLabel.setText(error);
                return;
            }
        }
        validationLabel.setForeground(Color.GRAY);
        validationLabel.setText(Language.getString("settings.autoReply.triggers.help"));
    }

    private void initSequentialChannel() {
        if (dialog == null || dialog.getMainOwner() == null) {
            return;
        }
        chatty.Room activeRoom = dialog.getMainOwner().getActiveRoom();
        if (activeRoom == null) {
            return;
        }
        String channel = activeRoom.getChannel();
        if (!StringUtil.isNullOrEmpty(channel)) {
            sequentialChannelField.setText(channel);
        }
    }

    private String getSequentialChannel() {
        String raw = sequentialChannelField.getText();
        if (StringUtil.isNullOrEmpty(raw)) {
            return null;
        }
        return Helper.toChannel(raw);
    }

    private void refreshSequentialIndicators() {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater(this::refreshSequentialIndicators);
            return;
        }
        for (TriggerEditorPanel editor : triggerEditors) {
            editor.updateSequentialIndicator();
            editor.updateFollowUpSequentialIndicator();
        }
    }

    private String buildSequentialIndicatorText(AutoReplyTrigger trigger) {
        if (trigger == null || trigger.getReplySelection() != ReplySelection.SEQUENTIAL) {
            return "";
        }
        return buildSequentialIndicatorText(trigger.getId(), trigger.getReply());
    }

    private String buildSequentialIndicatorText(String triggerId, String repliesText) {
        if (StringUtil.isNullOrEmpty(triggerId)) {
            return "";
        }
        String channel = getSequentialChannel();
        if (StringUtil.isNullOrEmpty(channel)) {
            return Language.getString("settings.autoReply.sequential.nextReply.none");
        }
        List<String> replies = parseReplies(repliesText);
        AutoReplyManager.SequentialProgress progress = autoReplyManager.getSequentialProgress(channel, triggerId);
        AutoReplyManager.SequentialProgress normalized = AutoReplyManager.normalizeSequentialProgress(progress, replies);
        String reply = normalized.getReply();
        if (StringUtil.isNullOrEmpty(reply)) {
            return Language.getString("settings.autoReply.sequential.nextReply.empty");
        }
        String shortened = StringUtil.shortenTo(reply, 80);
        return Language.getString("settings.autoReply.sequential.nextReply", shortened);
    }

    private static List<String> parseReplies(String text) {
        return new ArrayList<>(AutoReplyManager.parseReplies(text));
    }

    private String validateTrigger(AutoReplyTrigger trigger) {
        if (trigger == null || !trigger.isEnabled()) {
            return null;
        }
        if (StringUtil.isNullOrEmpty(trigger.getPattern())) {
            return Language.getString("settings.autoReply.validation.pattern");
        }
        if (StringUtil.isNullOrEmpty(trigger.getReply())) {
            return Language.getString("settings.autoReply.validation.reply");
        }
        if (trigger.getMaxDelayMillis() < trigger.getMinDelayMillis()) {
            return Language.getString("settings.autoReply.validation.delay");
        }
        long minUsers = trigger.getMinUniqueUsers();
        long minMentions = trigger.getMinMentionsPerUser();
        long window = trigger.getTimeWindowSec();
        if ((minUsers > 0 || minMentions > 0) && window == 0) {
            return Language.getString("settings.autoReply.validation.thresholds");
        }
        AutoReplyManager.AutoReplyTrigger.FollowUpReply followUp = trigger.getFollowUpReply();
        if (followUp != null && followUp.isEnabled()) {
            if (StringUtil.isNullOrEmpty(followUp.getReply())) {
                return Language.getString("settings.autoReply.validation.followUpReply");
            }
            if (followUp.getMaxDelayMillis() < followUp.getMinDelayMillis()) {
                return Language.getString("settings.autoReply.validation.followUpDelay");
            }
        }
        return null;
    }

    private void updateDefaultSound() {
        if (config == null) {
            return;
        }
        String value = getComboValue(defaultSoundCombo);
        config.setDefaultSound(StringUtil.isNullOrEmpty(value) ? null : value);
    }

    private void updateActiveProfileCombo() {
        String selectedId = config != null ? config.getActiveProfileId() : null;
        ActiveProfileItem current = (ActiveProfileItem) activeProfileCombo.getSelectedItem();
        if (StringUtil.isNullOrEmpty(selectedId) && current != null) {
            selectedId = current.id;
        }
        DefaultComboBoxModel<ActiveProfileItem> model = new DefaultComboBoxModel<>();
        model.addElement(new ActiveProfileItem("default", Language.getString("settings.autoReply.profile.default")));
        for (AutoReplyProfile profile : config.getProfiles()) {
            model.addElement(new ActiveProfileItem(profile.getId(), profile.getName()));
        }
        activeProfileCombo.setModel(model);
        selectActiveProfile(selectedId);
    }

    private void selectActiveProfile(String id) {
        for (int i = 0; i < activeProfileCombo.getItemCount(); i++) {
            ActiveProfileItem item = activeProfileCombo.getItemAt(i);
            if (item.id.equals(id)) {
                activeProfileCombo.setSelectedIndex(i);
                config.setActiveProfileId(item.id);
                profileList.repaint();
                return;
            }
        }
        if (activeProfileCombo.getItemCount() > 1) {
            ActiveProfileItem fallback = activeProfileCombo.getItemAt(1);
            activeProfileCombo.setSelectedIndex(1);
            config.setActiveProfileId(fallback.id);
        }
        else {
            activeProfileCombo.setSelectedIndex(0);
            config.setActiveProfileId("default");
        }
        profileList.repaint();
    }

    private String promptProfileName(String initial) {
        while (true) {
            String input = (String) JOptionPane.showInputDialog(dialog,
                    Language.getString("settings.autoReply.prompt.profileName"),
                    Language.getString("settings.autoReply.profileName"),
                    JOptionPane.PLAIN_MESSAGE, null, null, initial);
            if (input == null) {
                return null;
            }
            input = input.trim();
            if (!input.isEmpty()) {
                return input;
            }
            JOptionPane.showMessageDialog(dialog,
                    Language.getString("settings.autoReply.error.nameRequired"),
                    Language.getString("settings.autoReply.profileName"),
                    JOptionPane.WARNING_MESSAGE);
        }
    }

    private String getComboValue(JComboBox<String> combo) {
        Object editorItem = combo.isEditable() ? combo.getEditor().getItem() : combo.getSelectedItem();
        if (editorItem == null) {
            return "";
        }
        return editorItem.toString().trim();
    }

    private static class ActiveProfileItem {

        final String id;
        final String label;

        ActiveProfileItem(String id, String label) {
            this.id = id;
            this.label = label;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    private class ProfileRenderer extends DefaultListCellRenderer {

        @Override
        public Component getListCellRendererComponent(JList<?> list, Object value, int index, boolean isSelected, boolean cellHasFocus) {
            Component comp = super.getListCellRendererComponent(list,
                    value instanceof AutoReplyProfile ? ((AutoReplyProfile) value).getName() : "",
                    index, isSelected, cellHasFocus);
            if (value instanceof AutoReplyProfile) {
                AutoReplyProfile profile = (AutoReplyProfile) value;
                if (profile.getId().equals(config.getActiveProfileId())) {
                    comp.setFont(comp.getFont().deriveFont(Font.BOLD));
                }
            }
            return comp;
        }
    }

    private static class ActiveProfileRenderer extends DefaultListCellRenderer {

        @Override
        public Component getListCellRendererComponent(JList<?> list, Object value, int index, boolean isSelected, boolean cellHasFocus) {
            String label = value instanceof ActiveProfileItem ? ((ActiveProfileItem) value).label : "";
            return super.getListCellRendererComponent(list, label, index, isSelected, cellHasFocus);
        }
    }

    private class TriggerEditorPanel extends JPanel {

        private final AutoReplyProfile profile;
        private final AutoReplyTrigger trigger;
        private final JTextField patternField;
        private final JTextArea repliesArea;
        private final JTextField allowField;
        private final JSpinner minDelaySpinner;
        private final JSpinner maxDelaySpinner;
        private final JSpinner cooldownSpinner;
        private final JSpinner minUsersSpinner;
        private final JSpinner minMentionsSpinner;
        private final JSpinner timeWindowSpinner;
        private final JComboBox<String> soundCombo;
        private final JCheckBox enabledCheck;
        private final JCheckBox notifyCheck;
        private final JRadioButton randomReplyMode;
        private final JRadioButton sequentialReplyMode;
        private final JCheckBox loopRepliesCheck;
        private final JLabel sequentialNextLabel;
        private final JButton resetSequentialButton;
        private final JPanel sequentialRow;
        private final JCheckBox followUpEnabledCheck;
        private final JTextArea followUpRepliesArea;
        private final JSpinner followUpChanceSpinner;
        private final JSpinner followUpMinDelaySpinner;
        private final JSpinner followUpMaxDelaySpinner;
        private final JSpinner followUpCooldownSpinner;
        private final JRadioButton followUpRandomReplyMode;
        private final JRadioButton followUpSequentialReplyMode;
        private final JCheckBox followUpLoopRepliesCheck;
        private final JLabel followUpSequentialNextLabel;
        private final JButton followUpResetSequentialButton;
        private final JPanel followUpSequentialRow;
        private final JPanel followUpPanel;

        TriggerEditorPanel(AutoReplyProfile profile, AutoReplyTrigger trigger) {
            this.profile = profile;
            this.trigger = trigger;

                setLayout(new GridBagLayout());
                setAlignmentX(Component.LEFT_ALIGNMENT);
                setOpaque(false);
                // Slightly reduced padding to make each trigger editor more compact while preserving clarity
                setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createMatteBorder(0, 0, 1, 0, new Color(70, 70, 70)),
                    new EmptyBorder(6, 6, 6, 6)));

                GridBagConstraints gbc = new GridBagConstraints();
                // Tighter insets reduce wasted space between controls
                gbc.insets = new Insets(2, 3, 2, 3);
                gbc.anchor = GridBagConstraints.WEST;

            enabledCheck = new JCheckBox(Language.getString("settings.autoReply.trigger.enabledToggle"));
            enabledCheck.setSelected(trigger.isEnabled());
            enabledCheck.addActionListener(e -> {
                trigger.setEnabled(enabledCheck.isSelected());
                refreshValidation();
            });
            gbc.gridx = 0;
            gbc.gridy = 0;
            add(enabledCheck, gbc);

            JComboBox<PatternType> patternTypeCombo = new JComboBox<>(PatternType.values());
            patternTypeCombo.setRenderer(new PatternRenderer());
            patternTypeCombo.setSelectedItem(trigger.getPatternType());
            patternTypeCombo.addActionListener(e -> trigger.setPatternType((PatternType) patternTypeCombo.getSelectedItem()));
            gbc.gridx = 1;
            // Keep the pattern type combo compact so more space is available for the pattern field
            patternTypeCombo.setPreferredSize(new Dimension(120, patternTypeCombo.getPreferredSize().height));
            add(patternTypeCombo, gbc);

            patternField = new JTextField(trigger.getPattern());
            patternField.getDocument().addDocumentListener(documentListener(() -> {
                trigger.setPattern(patternField.getText().trim());
                refreshValidation();
            }));
            gbc.gridx = 2;
            gbc.weightx = 1;
            gbc.fill = GridBagConstraints.HORIZONTAL;
            add(patternField, gbc);

            JButton duplicateButton = new JButton(Language.getString("settings.autoReply.triggers.duplicate"));
            GuiUtil.smallButtonInsets(duplicateButton);
            duplicateButton.addActionListener(e -> duplicateTrigger(this));
            gbc.gridx = 3;
            gbc.weightx = 0;
            gbc.fill = GridBagConstraints.NONE;
            add(duplicateButton, gbc);

            JButton deleteButton = new JButton(Language.getString("settings.autoReply.triggers.delete"));
            GuiUtil.smallButtonInsets(deleteButton);
            deleteButton.addActionListener(e -> removeTrigger(this));
            gbc.gridx = 4;
            add(deleteButton, gbc);

            JPanel primaryReplyPanel = createTitledPanel(Language.getString("settings.autoReply.trigger.reply"));
            primaryReplyPanel.setLayout(new GridBagLayout());
            primaryReplyPanel.setOpaque(false);

            GridBagConstraints primaryGbc = new GridBagConstraints();
            primaryGbc.insets = new Insets(2, 3, 2, 3);
            primaryGbc.gridx = 0;
            primaryGbc.gridy = 0;
            primaryGbc.weightx = 1;
            primaryGbc.weighty = 0;
            primaryGbc.fill = GridBagConstraints.HORIZONTAL;
            primaryGbc.anchor = GridBagConstraints.NORTHWEST;

            repliesArea = new JTextArea(trigger.getReply(), 3, 20);
            repliesArea.setLineWrap(true);
            repliesArea.setWrapStyleWord(true);
            repliesArea.setToolTipText(EMOJI_CODE_TOOLTIP);
            Timer replyDebounce = new Timer(300, e -> {
                refreshValidation();
                updateSequentialIndicator();
            });
            replyDebounce.setRepeats(false);
            repliesArea.getDocument().addDocumentListener(documentListener(() -> {
                trigger.setReply(repliesArea.getText());
                replyDebounce.restart();
            }));
            JScrollPane repliesScroll = new JScrollPane(repliesArea);
            repliesScroll.setPreferredSize(new Dimension(220, 70));
            // Make reply area scroll reasonably responsive as well
            repliesScroll.getVerticalScrollBar().setUnitIncrement(16);
            primaryGbc.gridy = 0;
            primaryGbc.weighty = 1;
            primaryGbc.fill = GridBagConstraints.BOTH;
            primaryReplyPanel.add(repliesScroll, primaryGbc);

            ButtonGroup replyModeGroup = new ButtonGroup();
            randomReplyMode = new JRadioButton(Language.getString("settings.autoReply.trigger.replyMode.random"));
            sequentialReplyMode = new JRadioButton(Language.getString("settings.autoReply.trigger.replyMode.sequential"));
            loopRepliesCheck = new JCheckBox(Language.getString("settings.autoReply.trigger.replyLoop"));
            randomReplyMode.setOpaque(false);
            sequentialReplyMode.setOpaque(false);
            loopRepliesCheck.setOpaque(false);
            replyModeGroup.add(randomReplyMode);
            replyModeGroup.add(sequentialReplyMode);
            if (trigger.getReplySelection() == ReplySelection.SEQUENTIAL) {
                sequentialReplyMode.setSelected(true);
            }
            else {
                randomReplyMode.setSelected(true);
            }
            loopRepliesCheck.setSelected(trigger.isLoopReplies());
            loopRepliesCheck.addActionListener(e -> trigger.setLoopReplies(loopRepliesCheck.isSelected()));
            ActionListener replyModeListener = e -> {
                trigger.setReplySelection(sequentialReplyMode.isSelected()
                        ? ReplySelection.SEQUENTIAL
                        : ReplySelection.RANDOM);
                loopRepliesCheck.setEnabled(sequentialReplyMode.isSelected());
                updateSequentialIndicator();
            };
            randomReplyMode.addActionListener(replyModeListener);
            sequentialReplyMode.addActionListener(replyModeListener);
            loopRepliesCheck.setEnabled(sequentialReplyMode.isSelected());

            JPanel replyModeRow = new JPanel(new GridBagLayout());
            replyModeRow.setOpaque(false);
            GridBagConstraints modeGbc = new GridBagConstraints();
            modeGbc.insets = new Insets(0, 4, 0, 4);
            modeGbc.gridy = 0;
            modeGbc.anchor = GridBagConstraints.WEST;
            modeGbc.gridx = 0;
            replyModeRow.add(new JLabel(Language.getString("settings.autoReply.trigger.replyMode")), modeGbc);
            modeGbc.gridx = 1;
            replyModeRow.add(randomReplyMode, modeGbc);
            modeGbc.gridx = 2;
            replyModeRow.add(sequentialReplyMode, modeGbc);
            modeGbc.gridx = 3;
            modeGbc.weightx = 1;
            replyModeRow.add(loopRepliesCheck, modeGbc);

            primaryGbc.gridy = 1;
            primaryGbc.weighty = 0;
            primaryGbc.fill = GridBagConstraints.HORIZONTAL;
            primaryReplyPanel.add(replyModeRow, primaryGbc);

            sequentialRow = new JPanel(new GridBagLayout());
            sequentialRow.setOpaque(false);
            GridBagConstraints seqGbc = new GridBagConstraints();
            seqGbc.insets = new Insets(0, 4, 0, 4);
            seqGbc.gridy = 0;
            seqGbc.anchor = GridBagConstraints.WEST;
            seqGbc.gridx = 0;
            sequentialNextLabel = new JLabel();
            sequentialNextLabel.setForeground(Color.GRAY);
            sequentialRow.add(sequentialNextLabel, seqGbc);
            seqGbc.gridx = 1;
            resetSequentialButton = new JButton(Language.getString("settings.autoReply.sequential.reset"));
            GuiUtil.smallButtonInsets(resetSequentialButton);
            resetSequentialButton.addActionListener(e -> {
                String channel = getSequentialChannel();
                if (!StringUtil.isNullOrEmpty(channel)) {
                    autoReplyManager.resetSequentialProgress(channel, trigger.getId());
                    updateSequentialIndicator();
                }
            });
            sequentialRow.add(resetSequentialButton, seqGbc);

            primaryGbc.gridy = 2;
            primaryReplyPanel.add(sequentialRow, primaryGbc);

            long minDelay = trigger.getMinDelayMillis();
            long maxDelay = Math.max(trigger.getMaxDelayMillis(), minDelay);
            SpinnerNumberModel minDelayModel = new SpinnerNumberModel(minDelay, 0L, 3600000L, 100L);
            SpinnerNumberModel maxDelayModel = new SpinnerNumberModel(maxDelay, minDelay, 3600000L, 100L);
            minDelaySpinner = new JSpinner(minDelayModel);
            maxDelaySpinner = new JSpinner(maxDelayModel);
            minDelaySpinner.addChangeListener(e -> {
                long value = ((Number) minDelaySpinner.getValue()).longValue();
                trigger.setMinDelayMillis(value);
                maxDelayModel.setMinimum(value);
                if (((Number) maxDelaySpinner.getValue()).longValue() < value) {
                    maxDelaySpinner.setValue(value);
                }
                refreshValidation();
            });
            maxDelaySpinner.addChangeListener(e -> {
                long value = ((Number) maxDelaySpinner.getValue()).longValue();
                trigger.setMaxDelayMillis(value);
                refreshValidation();
            });

            cooldownSpinner = new JSpinner(new SpinnerNumberModel(trigger.getCooldown(), 0L, Long.MAX_VALUE, 1L));
            cooldownSpinner.addChangeListener(e -> trigger.setCooldown(((Number) cooldownSpinner.getValue()).longValue()));

            JPanel timingRow = new JPanel(new GridBagLayout());
            timingRow.setOpaque(false);
            addLabeledSpinner(timingRow, Language.getString("settings.autoReply.trigger.minDelay"), minDelaySpinner, 0);
            addLabeledSpinner(timingRow, Language.getString("settings.autoReply.trigger.maxDelay"), maxDelaySpinner, 2);
            addLabeledSpinner(timingRow, Language.getString("settings.autoReply.trigger.cooldown"), cooldownSpinner, 4);

            primaryGbc.gridy = 3;
            primaryReplyPanel.add(timingRow, primaryGbc);

            minUsersSpinner = new JSpinner(new SpinnerNumberModel(trigger.getMinUniqueUsers(), 0L, Long.MAX_VALUE, 1L));
            minUsersSpinner.addChangeListener(e -> {
                trigger.setMinUniqueUsers(((Number) minUsersSpinner.getValue()).longValue());
                refreshValidation();
            });

            minMentionsSpinner = new JSpinner(new SpinnerNumberModel(trigger.getMinMentionsPerUser(), 0L, Long.MAX_VALUE, 1L));
            minMentionsSpinner.addChangeListener(e -> {
                trigger.setMinMentionsPerUser(((Number) minMentionsSpinner.getValue()).longValue());
                refreshValidation();
            });

            timeWindowSpinner = new JSpinner(new SpinnerNumberModel(trigger.getTimeWindowSec(), 0L, Long.MAX_VALUE, 1L));
            timeWindowSpinner.addChangeListener(e -> {
                trigger.setTimeWindowSec(((Number) timeWindowSpinner.getValue()).longValue());
                refreshValidation();
            });

            JPanel thresholdRow = new JPanel(new GridBagLayout());
            thresholdRow.setOpaque(false);
            addLabeledSpinner(thresholdRow, Language.getString("settings.autoReply.trigger.minUniqueUsers"), minUsersSpinner, 0);
            addLabeledSpinner(thresholdRow, Language.getString("settings.autoReply.trigger.minMentionsPerUser"), minMentionsSpinner, 2);
            addLabeledSpinner(thresholdRow, Language.getString("settings.autoReply.trigger.timeWindow"), timeWindowSpinner, 4);

            gbc.gridy = 3;
            gbc.gridx = 0;
            gbc.gridwidth = 5;
            gbc.weightx = 1;
            gbc.weighty = 0;
            gbc.fill = GridBagConstraints.HORIZONTAL;
            gbc.insets = new Insets(2, 3, 2, 3);
            add(thresholdRow, gbc);

            gbc.gridy = 4;
            gbc.gridwidth = 1;
            gbc.gridx = 0;
            gbc.anchor = GridBagConstraints.WEST;
            add(new JLabel(Language.getString("settings.autoReply.trigger.allowedAuthors")), gbc);

            allowField = new JTextField(String.join(", ", trigger.getAllowAuthors()));
            Timer allowDebounce = new Timer(250, e -> trigger.setAllowAuthors(parseAllowList(allowField.getText())));
            allowDebounce.setRepeats(false);
            allowField.getDocument().addDocumentListener(documentListener(allowDebounce::restart));
            gbc.gridx = 1;
            gbc.gridwidth = 2;
            gbc.weightx = 1;
            gbc.fill = GridBagConstraints.HORIZONTAL;
            add(allowField, gbc);

            notifyCheck = new JCheckBox(Language.getString("settings.autoReply.trigger.notify"));
            notifyCheck.setSelected(trigger.isNotificationEnabled());
            notifyCheck.addActionListener(e -> trigger.setNotificationEnabled(notifyCheck.isSelected()));
            gbc.gridx = 3;
            gbc.gridwidth = 1;
            gbc.weightx = 0;
            gbc.fill = GridBagConstraints.NONE;
            add(notifyCheck, gbc);

            soundCombo = new JComboBox<>(new String[]{"", "off", "ding.wav"});
            soundCombo.setEditable(true);
            soundCombo.setRenderer(new SoundRenderer());
            soundCombo.setSelectedItem(trigger.getSound() == null ? "" : trigger.getSound());
            soundCombo.addActionListener(e -> updateSound());
            installComboEditorListener(soundCombo, this::updateSound);
            gbc.gridx = 4;
            gbc.fill = GridBagConstraints.HORIZONTAL;
            add(soundCombo, gbc);

            AutoReplyManager.AutoReplyTrigger.FollowUpReply followUp = trigger.getFollowUpReply();
            followUpPanel = createTitledPanel(Language.getString("settings.autoReply.followUp.section"));
            followUpPanel.setLayout(new GridBagLayout());
            followUpPanel.setOpaque(false);

            GridBagConstraints followGbc = new GridBagConstraints();
            followGbc.insets = new Insets(2, 3, 2, 3);
            followGbc.anchor = GridBagConstraints.WEST;
            followGbc.gridx = 0;
            followGbc.gridy = 0;
            followGbc.gridwidth = 2;

            followUpEnabledCheck = new JCheckBox(Language.getString("settings.autoReply.followUp.enabled"));
            followUpEnabledCheck.setOpaque(false);
            followUpEnabledCheck.setSelected(followUp.isEnabled());
            followUpEnabledCheck.addActionListener(e -> {
                followUp.setEnabled(followUpEnabledCheck.isSelected());
                updateFollowUpControls();
                refreshValidation();
            });
            followUpPanel.add(followUpEnabledCheck, followGbc);

            followUpRepliesArea = new JTextArea(followUp.getReply(), 3, 20);
            followUpRepliesArea.setLineWrap(true);
            followUpRepliesArea.setWrapStyleWord(true);
            followUpRepliesArea.setToolTipText(EMOJI_CODE_TOOLTIP);
            Timer followUpReplyDebounce = new Timer(300, e -> {
                refreshValidation();
                updateFollowUpSequentialIndicator();
            });
            followUpReplyDebounce.setRepeats(false);
            followUpRepliesArea.getDocument().addDocumentListener(documentListener(() -> {
                followUp.setReply(followUpRepliesArea.getText());
                followUpReplyDebounce.restart();
            }));
            JScrollPane followUpRepliesScroll = new JScrollPane(followUpRepliesArea);
            followUpRepliesScroll.setPreferredSize(new Dimension(220, 70));
            followUpRepliesScroll.getVerticalScrollBar().setUnitIncrement(16);
            followGbc.gridy++;
            followGbc.gridx = 0;
            followGbc.gridwidth = 2;
            followGbc.fill = GridBagConstraints.BOTH;
            followGbc.weightx = 1;
            followGbc.weighty = 1;
            followUpPanel.add(followUpRepliesScroll, followGbc);

            ButtonGroup followUpReplyModeGroup = new ButtonGroup();
            followUpRandomReplyMode = new JRadioButton(Language.getString("settings.autoReply.trigger.replyMode.random"));
            followUpSequentialReplyMode = new JRadioButton(Language.getString("settings.autoReply.trigger.replyMode.sequential"));
            followUpLoopRepliesCheck = new JCheckBox(Language.getString("settings.autoReply.trigger.replyLoop"));
            followUpRandomReplyMode.setOpaque(false);
            followUpSequentialReplyMode.setOpaque(false);
            followUpLoopRepliesCheck.setOpaque(false);
            followUpReplyModeGroup.add(followUpRandomReplyMode);
            followUpReplyModeGroup.add(followUpSequentialReplyMode);
            if (followUp.getReplySelection() == ReplySelection.SEQUENTIAL) {
                followUpSequentialReplyMode.setSelected(true);
            }
            else {
                followUpRandomReplyMode.setSelected(true);
            }
            followUpLoopRepliesCheck.setSelected(followUp.isLoopReplies());
            followUpLoopRepliesCheck.addActionListener(e -> followUp.setLoopReplies(followUpLoopRepliesCheck.isSelected()));
            ActionListener followUpReplyModeListener = e -> {
                followUp.setReplySelection(followUpSequentialReplyMode.isSelected()
                        ? ReplySelection.SEQUENTIAL
                        : ReplySelection.RANDOM);
                followUpLoopRepliesCheck.setEnabled(followUpSequentialReplyMode.isSelected() && followUpEnabledCheck.isSelected());
                updateFollowUpSequentialIndicator();
            };
            followUpRandomReplyMode.addActionListener(followUpReplyModeListener);
            followUpSequentialReplyMode.addActionListener(followUpReplyModeListener);

            JPanel followUpReplyModeRow = new JPanel(new GridBagLayout());
            followUpReplyModeRow.setOpaque(false);
            GridBagConstraints followModeGbc = new GridBagConstraints();
            followModeGbc.insets = new Insets(0, 4, 0, 4);
            followModeGbc.gridy = 0;
            followModeGbc.anchor = GridBagConstraints.WEST;
            followModeGbc.gridx = 0;
            followUpReplyModeRow.add(new JLabel(Language.getString("settings.autoReply.trigger.replyMode")), followModeGbc);
            followModeGbc.gridx = 1;
            followUpReplyModeRow.add(followUpRandomReplyMode, followModeGbc);
            followModeGbc.gridx = 2;
            followUpReplyModeRow.add(followUpSequentialReplyMode, followModeGbc);
            followModeGbc.gridx = 3;
            followModeGbc.weightx = 1;
            followUpReplyModeRow.add(followUpLoopRepliesCheck, followModeGbc);

            followGbc.gridx = 0;
            followGbc.gridy++;
            followGbc.gridwidth = 2;
            followGbc.weighty = 0;
            followGbc.fill = GridBagConstraints.HORIZONTAL;
            followUpPanel.add(followUpReplyModeRow, followGbc);

            followUpSequentialRow = new JPanel(new GridBagLayout());
            followUpSequentialRow.setOpaque(false);
            GridBagConstraints followSeqGbc = new GridBagConstraints();
            followSeqGbc.insets = new Insets(0, 4, 0, 4);
            followSeqGbc.gridy = 0;
            followSeqGbc.anchor = GridBagConstraints.WEST;
            followSeqGbc.gridx = 0;
            followUpSequentialNextLabel = new JLabel();
            followUpSequentialNextLabel.setForeground(Color.GRAY);
            followUpSequentialRow.add(followUpSequentialNextLabel, followSeqGbc);
            followSeqGbc.gridx = 1;
            followUpResetSequentialButton = new JButton(Language.getString("settings.autoReply.sequential.reset"));
            GuiUtil.smallButtonInsets(followUpResetSequentialButton);
            followUpResetSequentialButton.addActionListener(e -> {
                String channel = getSequentialChannel();
                String followUpTriggerId = AutoReplyManager.buildFollowUpTriggerId(trigger.getId());
                if (!StringUtil.isNullOrEmpty(channel) && !StringUtil.isNullOrEmpty(followUpTriggerId)) {
                    autoReplyManager.resetSequentialProgress(channel, followUpTriggerId);
                    updateFollowUpSequentialIndicator();
                }
            });
            followUpSequentialRow.add(followUpResetSequentialButton, followSeqGbc);

            followGbc.gridy++;
            followUpPanel.add(followUpSequentialRow, followGbc);

            SpinnerNumberModel followUpMinDelayModel = new SpinnerNumberModel(followUp.getMinDelayMillis(), 0L, 3600000L, 100L);
            SpinnerNumberModel followUpMaxDelayModel = new SpinnerNumberModel(
                    Math.max(followUp.getMaxDelayMillis(), followUp.getMinDelayMillis()),
                    followUp.getMinDelayMillis(), 3600000L, 100L);
            followUpChanceSpinner = new JSpinner(new SpinnerNumberModel(followUp.getChancePercent(), 0L, 100L, 1L));
            followUpMinDelaySpinner = new JSpinner(followUpMinDelayModel);
            followUpMaxDelaySpinner = new JSpinner(followUpMaxDelayModel);
            followUpCooldownSpinner = new JSpinner(new SpinnerNumberModel(followUp.getCooldown(), 0L, Long.MAX_VALUE, 1L));
            followUpChanceSpinner.addChangeListener(e -> followUp.setChancePercent(((Number) followUpChanceSpinner.getValue()).longValue()));
            followUpMinDelaySpinner.addChangeListener(e -> {
                long value = ((Number) followUpMinDelaySpinner.getValue()).longValue();
                followUp.setMinDelayMillis(value);
                followUpMaxDelayModel.setMinimum(value);
                if (((Number) followUpMaxDelaySpinner.getValue()).longValue() < value) {
                    followUpMaxDelaySpinner.setValue(value);
                }
                refreshValidation();
            });
            followUpMaxDelaySpinner.addChangeListener(e -> {
                followUp.setMaxDelayMillis(((Number) followUpMaxDelaySpinner.getValue()).longValue());
                refreshValidation();
            });
            followUpCooldownSpinner.addChangeListener(e -> followUp.setCooldown(((Number) followUpCooldownSpinner.getValue()).longValue()));

            JPanel followUpTimingRow = new JPanel(new GridBagLayout());
            followUpTimingRow.setOpaque(false);
            addLabeledSpinner(followUpTimingRow, Language.getString("settings.autoReply.followUp.chance"), followUpChanceSpinner, 0);
            addLabeledSpinner(followUpTimingRow, Language.getString("settings.autoReply.trigger.minDelay"), followUpMinDelaySpinner, 2);
            addLabeledSpinner(followUpTimingRow, Language.getString("settings.autoReply.trigger.maxDelay"), followUpMaxDelaySpinner, 4);
            addLabeledSpinner(followUpTimingRow, Language.getString("settings.autoReply.trigger.cooldown"), followUpCooldownSpinner, 6);

            followGbc.gridy++;
            followUpPanel.add(followUpTimingRow, followGbc);

            JPanel replyStagesRow = new JPanel(new GridBagLayout());
            replyStagesRow.setOpaque(false);
            GridBagConstraints stagesGbc = new GridBagConstraints();
            stagesGbc.gridx = 0;
            stagesGbc.gridy = 0;
            stagesGbc.weightx = 1;
            stagesGbc.fill = GridBagConstraints.BOTH;
            stagesGbc.anchor = GridBagConstraints.NORTHWEST;
            stagesGbc.insets = new Insets(0, 0, 0, 6);
            replyStagesRow.add(primaryReplyPanel, stagesGbc);
            stagesGbc.gridx = 1;
            stagesGbc.insets = new Insets(0, 6, 0, 0);
            replyStagesRow.add(followUpPanel, stagesGbc);

            gbc.gridy = 1;
            gbc.gridx = 0;
            gbc.gridwidth = 5;
            gbc.weightx = 1;
            gbc.fill = GridBagConstraints.BOTH;
            gbc.insets = new Insets(6, 0, 0, 0);
            add(replyStagesRow, gbc);

            updateFollowUpControls();
            updateSequentialIndicator();
        }

        private void updateSequentialIndicator() {
            boolean sequential = trigger.getReplySelection() == ReplySelection.SEQUENTIAL;
            sequentialRow.setVisible(sequential);
            sequentialNextLabel.setVisible(sequential);
            resetSequentialButton.setVisible(sequential);
            if (!sequential) {
                return;
            }
            sequentialNextLabel.setText(buildSequentialIndicatorText(trigger));
            resetSequentialButton.setEnabled(!StringUtil.isNullOrEmpty(getSequentialChannel()));
        }

        private void updateFollowUpControls() {
            AutoReplyManager.AutoReplyTrigger.FollowUpReply followUp = trigger.getFollowUpReply();
            boolean enabled = followUp != null && followUp.isEnabled();
            followUpRepliesArea.setEnabled(enabled);
            followUpChanceSpinner.setEnabled(enabled);
            followUpMinDelaySpinner.setEnabled(enabled);
            followUpMaxDelaySpinner.setEnabled(enabled);
            followUpCooldownSpinner.setEnabled(enabled);
            followUpRandomReplyMode.setEnabled(enabled);
            followUpSequentialReplyMode.setEnabled(enabled);
            followUpLoopRepliesCheck.setEnabled(enabled && followUpSequentialReplyMode.isSelected());
            updateFollowUpSequentialIndicator();
        }

        private void updateFollowUpSequentialIndicator() {
            AutoReplyManager.AutoReplyTrigger.FollowUpReply followUp = trigger.getFollowUpReply();
            boolean sequential = followUp != null
                    && followUp.isEnabled()
                    && followUp.getReplySelection() == ReplySelection.SEQUENTIAL;
            followUpSequentialRow.setVisible(sequential);
            followUpSequentialNextLabel.setVisible(sequential);
            followUpResetSequentialButton.setVisible(sequential);
            if (!sequential) {
                return;
            }
            String followUpTriggerId = AutoReplyManager.buildFollowUpTriggerId(trigger.getId());
            followUpSequentialNextLabel.setText(buildSequentialIndicatorText(followUpTriggerId, followUp.getReply()));
            followUpResetSequentialButton.setEnabled(!StringUtil.isNullOrEmpty(getSequentialChannel()));
        }

        private void addLabeledSpinner(JPanel panel, String label, JSpinner spinner, int gridx) {
            GridBagConstraints gbc = new GridBagConstraints();
            gbc.insets = new Insets(0, 4, 0, 4);
            gbc.gridy = 0;
            gbc.gridx = gridx;
            gbc.anchor = GridBagConstraints.WEST;
            panel.add(new JLabel(label), gbc);
            gbc.gridx = gridx + 1;
            gbc.fill = GridBagConstraints.HORIZONTAL;
            gbc.weightx = 1;
            spinner.setPreferredSize(new Dimension(92, spinner.getPreferredSize().height));
            panel.add(spinner, gbc);
        }

        private void updateSound() {
            String value = getComboValue(soundCombo);
            trigger.setSound(StringUtil.isNullOrEmpty(value) ? null : value);
        }

        private List<String> parseAllowList(String text) {
            List<String> result = new ArrayList<>();
            if (StringUtil.isNullOrEmpty(text)) {
                return result;
            }
            String normalized = text.replace('\n', ',');
            for (String part : normalized.split(",")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    result.add(trimmed);
                }
            }
            return result;
        }

    }

    private static class PatternRenderer extends DefaultListCellRenderer {

        @Override
        public Component getListCellRendererComponent(JList<?> list, Object value, int index, boolean isSelected, boolean cellHasFocus) {
            String label = value instanceof PatternType ? Language.getString(((PatternType) value).getLabelKey()) : "";
            return super.getListCellRendererComponent(list, label, index, isSelected, cellHasFocus);
        }
    }

    private static class SoundRenderer extends DefaultListCellRenderer {

        @Override
        public Component getListCellRendererComponent(JList<?> list, Object value, int index, boolean isSelected, boolean cellHasFocus) {
            String label;
            if (value == null || value.toString().trim().isEmpty()) {
                label = Language.getString("settings.autoReply.sound.inherit");
            } else if ("off".equalsIgnoreCase(value.toString().trim())) {
                label = Language.getString("settings.autoReply.sound.off");
            } else {
                label = value.toString();
            }
            return super.getListCellRendererComponent(list, label, index, isSelected, cellHasFocus);
        }
    }

    private static class ScrollableTriggerPanel extends JPanel implements Scrollable {

        @Override
        public Dimension getPreferredScrollableViewportSize() {
            return getPreferredSize();
        }

        @Override
        public int getScrollableUnitIncrement(Rectangle visibleRect, int orientation, int direction) {
            return 24;
        }

        @Override
        public int getScrollableBlockIncrement(Rectangle visibleRect, int orientation, int direction) {
            return orientation == javax.swing.SwingConstants.HORIZONTAL
                    ? Math.max(100, visibleRect.width - 20)
                    : Math.max(100, visibleRect.height - 20);
        }

        @Override
        public boolean getScrollableTracksViewportWidth() {
            return false;
        }

        @Override
        public boolean getScrollableTracksViewportHeight() {
            return false;
        }
    }
}
