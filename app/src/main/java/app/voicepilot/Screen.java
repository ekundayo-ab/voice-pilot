package app.voicepilot;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.util.Base64;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * What Claude sees each step: a numbered text list of on-screen elements (cheap and fast),
 * plus a scaled-down screenshot when needed. Coordinates are in screenshot pixels; SCALE converts back.
 */
class Screen {
    static final float SCALE = 0.5f;
    private static final int MAX_ELEMENTS = 150;

    final int width, height;
    final String elements;
    final List<AccessibilityNodeInfo> nodes; // index = element number
    final int count;
    private final Bitmap full;

    private Screen(Bitmap full, int fullW, int fullH, String elements, List<AccessibilityNodeInfo> nodes) {
        this.full = full; // null when only the element list was read
        this.width = Math.round(fullW * SCALE);
        this.height = Math.round(fullH * SCALE);
        this.elements = elements;
        this.nodes = nodes;
        this.count = nodes.size();
    }

    static Screen of(Bitmap full, int fullW, int fullH, List<AccessibilityWindowInfo> windows) {
        List<AccessibilityNodeInfo> nodes = new ArrayList<>();
        StringBuilder out = new StringBuilder();
        for (AccessibilityWindowInfo w : windows) {
            AccessibilityNodeInfo root = w.getRoot();
            if (root != null) walk(root, out, nodes);
        }
        return new Screen(full, fullW, fullH, out.length() == 0 ? "(no readable elements; look at the screenshot)" : out.toString(), nodes);
    }

    /** JPEG, base64. Made only when Claude needs to see pixels. */
    boolean hasPicture() { return full != null; }

    String jpegBase64() {
        Bitmap small = Bitmap.createScaledBitmap(full, width, height, true);
        ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
        small.compress(Bitmap.CompressFormat.JPEG, 70, jpeg);
        return Base64.encodeToString(jpeg.toByteArray(), Base64.NO_WRAP);
    }

    /** One line per useful element: #n [left,top,right,bottom] "label" flags. */
    private static void walk(AccessibilityNodeInfo node, StringBuilder out, List<AccessibilityNodeInfo> nodes) {
        if (nodes.size() >= MAX_ELEMENTS || !node.isVisibleToUser()) return;
        CharSequence label = node.getText() != null ? node.getText() : node.getContentDescription();
        boolean useful = node.isClickable() || node.isEditable() || node.isScrollable() || (label != null && label.length() > 0);
        if (useful) {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            out.append('#').append(nodes.size()).append(" [").append(s(r.left)).append(',').append(s(r.top)).append(',')
               .append(s(r.right)).append(',').append(s(r.bottom)).append("] ");
            if (label != null) out.append('"').append(trim(label)).append("\" ");
            if (node.isEditable()) out.append("editable ");
            if (node.isClickable()) out.append("clickable ");
            if (node.isScrollable()) out.append("scrollable ");
            if (node.isFocused()) out.append("focused ");
            out.append('\n');
            nodes.add(node);
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) walk(child, out, nodes);
        }
    }

    /** The element's text, or null. Used to record a step by what it says, not by its number. */
    String label(int n) {
        if (n < 0 || n >= count) return null;
        AccessibilityNodeInfo node = nodes.get(n);
        CharSequence l = node.getText() != null ? node.getText() : node.getContentDescription();
        return l == null || l.length() == 0 ? null : l.toString();
    }

    /** The number of the element showing this text (exact match first), or -1. */
    int find(String label) {
        for (int i = 0; i < count; i++) if (label.equals(label(i))) return i;
        for (int i = 0; i < count; i++) { String l = label(i); if (l != null && l.contains(label)) return i; }
        return -1;
    }

    private static int s(int px) { return Math.round(px * SCALE); }

    private static String trim(CharSequence text) {
        String t = text.toString().replace('\n', ' ');
        return t.length() > 80 ? t.substring(0, 80) + "…" : t;
    }
}
