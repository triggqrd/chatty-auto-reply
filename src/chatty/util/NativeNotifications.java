package chatty.util;

import java.io.IOException;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Small helper for native operating system notifications where supported.
 */
public class NativeNotifications {

    private static final Logger LOGGER = Logger.getLogger(NativeNotifications.class.getName());

    private NativeNotifications() {
    }

    public static boolean show(String title, String message) {
        if (!MiscUtil.OS_MAC) {
            return false;
        }
        try {
            String script = String.format("display notification \"%s\" with title \"%s\"",
                    escapeAppleScript(message),
                    escapeAppleScript(title));
            new ProcessBuilder("osascript", "-e", script).start();
            return true;
        } catch (IOException ex) {
            LOGGER.log(Level.WARNING, "Failed to show native macOS notification", ex);
            return false;
        }
    }

    private static String escapeAppleScript(String input) {
        if (input == null) {
            return "";
        }
        return input
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\r", " ")
                .replace("\n", " ");
    }
}
