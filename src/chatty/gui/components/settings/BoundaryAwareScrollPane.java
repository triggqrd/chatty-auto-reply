package chatty.gui.components.settings;

import java.awt.Component;
import java.awt.Point;
import java.awt.event.MouseWheelEvent;
import javax.swing.JScrollPane;
import javax.swing.SwingUtilities;

/**
 * Keeps wheel input inside nested settings controls until the user starts a
 * new scroll gesture at the boundary.
 */
class BoundaryAwareScrollPane extends JScrollPane {

    private static final long GESTURE_RESET_MS = 300L;

    private long lastLocalWheelTime;
    private long lastBoundaryGuardTime;
    private int lastLocalWheelDirection;
    private int lastBoundaryGuardDirection;

    BoundaryAwareScrollPane(Component view) {
        super(view);
    }

    @Override
    protected void processMouseWheelEvent(MouseWheelEvent e) {
        int direction = wheelDirection(e);
        if (shouldHandleLocally(e)) {
            super.processMouseWheelEvent(e);
            if (direction != 0) {
                lastLocalWheelTime = eventTime(e);
                lastLocalWheelDirection = direction;
            }
            return;
        }
        if (direction != 0 && shouldHoldBoundary(e, direction)) {
            e.consume();
            lastBoundaryGuardTime = eventTime(e);
            lastBoundaryGuardDirection = direction;
            return;
        }
        JScrollPane parentScrollPane = findParentScrollPane();
        if (parentScrollPane != null) {
            e.consume();
            dispatchToParent(parentScrollPane, e);
            return;
        }
        super.processMouseWheelEvent(e);
    }

    private boolean shouldHandleLocally(MouseWheelEvent e) {
        if (!isWheelScrollingEnabled()) {
            return false;
        }
        double rotation = e.getPreciseWheelRotation();
        if (rotation == 0d) {
            return true;
        }
        if (!getVerticalScrollBar().isVisible()) {
            return false;
        }
        return canScrollVertically(rotation);
    }

    private boolean shouldHoldBoundary(MouseWheelEvent e, int direction) {
        long now = eventTime(e);
        if (direction == lastLocalWheelDirection
                && now - lastLocalWheelTime <= GESTURE_RESET_MS) {
            return true;
        }
        return direction == lastBoundaryGuardDirection
                && now - lastBoundaryGuardTime <= GESTURE_RESET_MS;
    }

    private boolean canScrollVertically(double rotation) {
        int value = getVerticalScrollBar().getValue();
        int minimum = getVerticalScrollBar().getMinimum();
        int extent = getVerticalScrollBar().getModel().getExtent();
        int maximum = getVerticalScrollBar().getMaximum();
        if (rotation < 0d) {
            return value > minimum;
        }
        return value + extent < maximum;
    }

    private int wheelDirection(MouseWheelEvent e) {
        double rotation = e.getPreciseWheelRotation();
        if (rotation < 0d) {
            return -1;
        }
        if (rotation > 0d) {
            return 1;
        }
        return 0;
    }

    private long eventTime(MouseWheelEvent e) {
        long when = e.getWhen();
        return when > 0L ? when : System.currentTimeMillis();
    }

    private JScrollPane findParentScrollPane() {
        Component current = getParent();
        while (current != null) {
            if (current instanceof JScrollPane && current != this) {
                return (JScrollPane) current;
            }
            current = current.getParent();
        }
        return null;
    }

    private void dispatchToParent(JScrollPane parent, MouseWheelEvent originalEvent) {
        Point parentPoint = SwingUtilities.convertPoint(this, originalEvent.getPoint(), parent);
        MouseWheelEvent parentEvent = new MouseWheelEvent(parent,
                originalEvent.getID(),
                originalEvent.getWhen(),
                originalEvent.getModifiersEx(),
                parentPoint.x,
                parentPoint.y,
                originalEvent.getXOnScreen(),
                originalEvent.getYOnScreen(),
                originalEvent.getClickCount(),
                originalEvent.isPopupTrigger(),
                originalEvent.getScrollType(),
                originalEvent.getScrollAmount(),
                originalEvent.getWheelRotation(),
                originalEvent.getPreciseWheelRotation());
        parent.dispatchEvent(parentEvent);
    }
}
