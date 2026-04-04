package chatty;

/**
 * Marker interface for components that can be suspended when Chatty is
 * minimized to tray (low-power mode).  Suspended components should skip
 * their periodic work (API polling, cache cleanup, etc.) while still
 * keeping their timers/threads alive so they can resume instantly.
 */
public interface Suspendable {

    void setSuspended(boolean suspended);

    boolean isSuspended();
}
