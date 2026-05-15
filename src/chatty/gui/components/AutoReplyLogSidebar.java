package chatty.gui.components;

import chatty.Helper;
import chatty.gui.components.AutoReplyLogStore.AutoReplyLogEntry;
import chatty.util.DateTime;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Rectangle;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextField;
import javax.swing.ListCellRenderer;
import javax.swing.ListSelectionModel;
import javax.swing.ScrollPaneConstants;
import javax.swing.SwingUtilities;
import javax.swing.border.EmptyBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;

/**
 * Sidebar widget showing recent auto-reply activity with per-day headers.
 */
public class AutoReplyLogSidebar extends JPanel implements AutoReplyLogStore.Listener {

    private static final DateTimeFormatter HEADER_FORMATTER = DateTimeFormatter.ofPattern("EEEE, MMMM d, uuuu");
    private static final String ALL_CHANNELS_OPTION = "All Channels";

    private final AutoReplyLogStore store;
    private final DefaultListModel<LogListItem> model = new DefaultListModel<>();
    private final JList<LogListItem> list = new JList<>(model);
    private final JComboBox<String> channelSelector = new JComboBox<>();
    private final JTextField searchField = new JTextField();
    private boolean listening;
    private boolean updatingChannels;
    private List<AutoReplyLogEntry> lastEntries = new ArrayList<>();

    public AutoReplyLogSidebar(AutoReplyLogStore store) {
        this.store = store;
        setLayout(new BorderLayout());
        setOpaque(false);

        JPanel header = new JPanel(new BorderLayout());
        header.setOpaque(false);
        header.setBorder(new EmptyBorder(6, 8, 6, 8));

        JLabel title = new JLabel("Auto Reply Log");
        header.add(title, BorderLayout.WEST);

        JPanel controls = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
        controls.setOpaque(false);

        JButton clearButton = new JButton("Clear");
        clearButton.addActionListener(e -> store.clear());
        controls.add(clearButton);
        header.add(controls, BorderLayout.EAST);

        JPanel topPanel = new JPanel();
        topPanel.setLayout(new BoxLayout(topPanel, BoxLayout.Y_AXIS));
        topPanel.setOpaque(false);
        topPanel.add(header);

        JPanel searchPanel = new JPanel(new BorderLayout());
        searchPanel.setOpaque(false);
        searchPanel.setBorder(new EmptyBorder(0, 8, 6, 8));
        searchField.putClientProperty("JTextField.placeholderText", "Search log...");
        searchField.getDocument().addDocumentListener(new DocumentListener() {
            @Override public void insertUpdate(DocumentEvent e) { rebuild(lastEntries); }
            @Override public void removeUpdate(DocumentEvent e) { rebuild(lastEntries); }
            @Override public void changedUpdate(DocumentEvent e) { rebuild(lastEntries); }
        });
        searchPanel.add(searchField, BorderLayout.CENTER);
        topPanel.add(searchPanel);

        list.setCellRenderer(new LogListRenderer());
        list.setFocusable(false);
        list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);

        JScrollPane scroll = new JScrollPane(list);
        scroll.setBorder(BorderFactory.createEmptyBorder());
        scroll.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        scroll.getVerticalScrollBar().setUnitIncrement(20);

        add(topPanel, BorderLayout.NORTH);
        add(scroll, BorderLayout.CENTER);

        setPreferredSize(new Dimension(300, 360));
    }

    @Override
    public void addNotify() {
        super.addNotify();
        if (!listening) {
            store.addListener(this);
            listening = true;
        }
    }

    @Override
    public void removeNotify() {
        if (listening) {
            store.removeListener(this);
            listening = false;
        }
        super.removeNotify();
    }

    @Override
    public void onLogUpdated(List<AutoReplyLogEntry> entries, AutoReplyLogEntry newEntry) {
        List<AutoReplyLogEntry> snapshot = new ArrayList<>(entries);
        SwingUtilities.invokeLater(() -> {
            lastEntries = snapshot;
            rebuild(snapshot);
        });
    }

    private void rebuild(List<AutoReplyLogEntry> entries) {
        updateChannelSelector(entries);
        String filterChannel = getSelectedChannel();
        String searchText = searchField.getText().trim().toLowerCase(java.util.Locale.ENGLISH);
        model.clear();
        LocalDate lastDate = null;
        for (AutoReplyLogEntry entry : entries) {
            if (filterChannel != null && !entry.getChannel().equalsIgnoreCase(filterChannel)) {
                continue;
            }
            if (!searchText.isEmpty() && !matchesSearch(entry, searchText)) {
                continue;
            }
            LocalDate date = Instant.ofEpochMilli(entry.getDisplayTimeMillis())
                    .atZone(ZoneId.systemDefault())
                    .toLocalDate();
            if (!date.equals(lastDate)) {
                model.addElement(LogListItem.header(date.format(HEADER_FORMATTER)));
                lastDate = date;
            }
            model.addElement(LogListItem.entry(entry));
        }
        if (!model.isEmpty()) {
            scrollToLatest();
        }
    }

    private void scrollToLatest() {
        int lastIndex = model.getSize() - 1;
        if (lastIndex < 0) {
            return;
        }
        list.setSelectedIndex(lastIndex);
        list.revalidate();
        list.repaint();
        SwingUtilities.invokeLater(() -> {
            int index = model.getSize() - 1;
            if (index < 0) {
                return;
            }
            Rectangle bounds = list.getCellBounds(index, index);
            if (bounds != null) {
                list.scrollRectToVisible(bounds);
            }
            list.ensureIndexIsVisible(index);
        });
    }

    private boolean matchesSearch(AutoReplyLogEntry entry, String searchText) {
        return entry.getTrigger().toLowerCase(java.util.Locale.ENGLISH).contains(searchText)
                || entry.getReply().toLowerCase(java.util.Locale.ENGLISH).contains(searchText)
                || entry.getProfile().toLowerCase(java.util.Locale.ENGLISH).contains(searchText)
                || entry.getChannel().toLowerCase(java.util.Locale.ENGLISH).contains(searchText);
    }

    private void updateChannelSelector(List<AutoReplyLogEntry> entries) {
        updatingChannels = true;
        Map<String, String> channels = new LinkedHashMap<>();
        for (AutoReplyLogEntry entry : entries) {
            String channel = entry.getChannel();
            if (channel != null && !channel.isEmpty()) {
                channels.putIfAbsent(channel.toLowerCase(), channel);
            }
        }
        Object previous = channelSelector.getSelectedItem();
        Set<String> seen = new LinkedHashSet<>();

        channelSelector.removeAllItems();
        channelSelector.addItem(ALL_CHANNELS_OPTION);
        for (String key : channels.keySet()) {
            String channel = channels.get(key);
            if (seen.add(channel)) {
                channelSelector.addItem(channel);
            }
        }

        if (previous != null && hasChannel(previous.toString(), channels)) {
            channelSelector.setSelectedItem(previous.toString());
        }
        else {
            channelSelector.setSelectedItem(ALL_CHANNELS_OPTION);
        }
        updatingChannels = false;
    }

    private boolean hasChannel(String channel, Map<String, String> channels) {
        if (channel == null) {
            return false;
        }
        return channels.containsKey(channel.toLowerCase());
    }

    private String getSelectedChannel() {
        Object selected = channelSelector.getSelectedItem();
        if (selected == null) {
            return null;
        }
        String value = selected.toString();
        if (ALL_CHANNELS_OPTION.equals(value)) {
            return null;
        }
        return value;
    }

    private static class LogListItem {

        private final boolean header;
        private final String headerText;
        private final AutoReplyLogEntry entry;

        private LogListItem(boolean header, String headerText, AutoReplyLogEntry entry) {
            this.header = header;
            this.headerText = headerText;
            this.entry = entry;
        }

        static LogListItem header(String text) {
            return new LogListItem(true, text, null);
        }

        static LogListItem entry(AutoReplyLogEntry entry) {
            return new LogListItem(false, null, entry);
        }
    }

    private static class LogListRenderer implements ListCellRenderer<LogListItem> {

        private final JPanel headerPanel = new JPanel(new BorderLayout());
        private final JLabel headerLabel = new JLabel();
        private final JPanel entryPanel = new JPanel();
        private final JLabel titleLabel = new JLabel();
        private final JLabel detailLabel = new JLabel();

        LogListRenderer() {
            headerPanel.setOpaque(true);
            headerLabel.setBorder(new EmptyBorder(6, 10, 6, 10));
            headerLabel.setFont(headerLabel.getFont().deriveFont(Font.BOLD));
            headerPanel.add(headerLabel, BorderLayout.CENTER);

            entryPanel.setLayout(new BoxLayout(entryPanel, BoxLayout.Y_AXIS));
            entryPanel.setOpaque(true);
            entryPanel.setBorder(new EmptyBorder(6, 8, 6, 8));
            titleLabel.setOpaque(false);
            detailLabel.setOpaque(false);
            entryPanel.add(titleLabel);
            entryPanel.add(detailLabel);
        }

        @Override
        public Component getListCellRendererComponent(JList<? extends LogListItem> list, LogListItem value, int index, boolean isSelected, boolean cellHasFocus) {
            if (value.header) {
                headerLabel.setText(value.headerText);
                paintSelection(list, headerPanel, isSelected);
                return headerPanel;
            }

            AutoReplyLogEntry entry = value.entry;
            String time = DateTime.format(entry.getDisplayTimeMillis());
            String trigger = Helper.htmlspecialchars_encode(entry.getTrigger());
            String profile = Helper.htmlspecialchars_encode(entry.getProfile());
            String channel = Helper.htmlspecialchars_encode(entry.getChannel());
            // channel already includes the # prefix (e.g. "#streamer")
            String channelLabel = channel.isEmpty() ? "" : " • " + channel;
            String reply = Helper.htmlspecialchars_encode(entry.getReply());
            String note = Helper.htmlspecialchars_encode(entry.getNote());
            String actionLabel = entry.isSent() ? "Sent" : "Skipped";
            String actionText = entry.isSent() ? reply : note;
            int htmlWidth = Math.max(160, list.getWidth() - 28);

            titleLabel.setText(String.format(
                    "<html><body style='width:%dpx'><b>%s</b> • %s<br><span style='color:#aaaaaa'>Profile: %s%s</span></body></html>",
                    htmlWidth,
                    time,
                    trigger,
                    profile,
                    channelLabel));
            detailLabel.setText(String.format(
                    "<html><body style='width:%dpx'><span style='color:#dddddd'>%s: %s</span></body></html>",
                    htmlWidth,
                    actionLabel,
                    actionText));

            paintSelection(list, entryPanel, isSelected);
            return entryPanel;
        }

        private void paintSelection(JList<?> list, JComponent component, boolean isSelected) {
            if (isSelected) {
                component.setBackground(list.getSelectionBackground());
                component.setForeground(list.getSelectionForeground());
            }
            else {
                component.setBackground(list.getBackground());
                component.setForeground(list.getForeground());
            }
        }
    }
}
