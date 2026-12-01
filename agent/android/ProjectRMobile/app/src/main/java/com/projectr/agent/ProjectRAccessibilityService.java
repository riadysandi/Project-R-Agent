package com.projectr.agent;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Intent;
import android.graphics.Path;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.List;
import java.util.Locale;

public class ProjectRAccessibilityService extends AccessibilityService {
    private static final String TAG = "ProjectRAccess";
    private static final long STALE_DOWN_MS = 10_000L;
    private static final Object GESTURE_LOCK = new Object();

    private static volatile ProjectRAccessibilityService instance;
    private static float downX = -1f;
    private static float downY = -1f;
    private static long downAtMs = 0L;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        Log.i(TAG, "ProjectRAccessibilityService connected.");
        RemoteRelayClient.notifyTouchStatusIfInitialized();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public boolean onUnbind(Intent intent) {
        clearInstanceAndNotify();
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        clearInstanceAndNotify();
    }

    private void clearInstanceAndNotify() {
        boolean cleared = false;
        synchronized (ProjectRAccessibilityService.class) {
            if (instance == this) {
                instance = null;
                cleared = true;
            }
        }
        if (cleared) {
            Log.i(TAG, "ProjectRAccessibilityService disconnected.");
            RemoteRelayClient.notifyTouchStatusIfInitialized();
        }
    }

    public static boolean isAvailable() {
        return instance != null;
    }

    public static void handleMouseDown(float x, float y) {
        synchronized (GESTURE_LOCK) {
            downX = x;
            downY = y;
            downAtMs = System.currentTimeMillis();
        }
    }

    public static void handleMouseUp(float x, float y, int maxW, int maxH) {
        ProjectRAccessibilityService svc = instance;
        if (svc == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return;

        float sx;
        float sy;
        float ex = clamp(x, 0f, Math.max(1, maxW - 1));
        float ey = clamp(y, 0f, Math.max(1, maxH - 1));

        synchronized (GESTURE_LOCK) {
            long now = System.currentTimeMillis();
            boolean hasFreshDown = downX >= 0f && downY >= 0f && downAtMs > 0L && (now - downAtMs) <= STALE_DOWN_MS;
            if (!hasFreshDown && downAtMs > 0L) {
                Log.d(TAG, "Discarding stale mouse_down coordinates.");
            }
            sx = clamp(hasFreshDown ? downX : x, 0f, Math.max(1, maxW - 1));
            sy = clamp(hasFreshDown ? downY : y, 0f, Math.max(1, maxH - 1));
            downX = -1f;
            downY = -1f;
            downAtMs = 0L;
        }

        float dist = (float) Math.hypot(ex - sx, ey - sy);
        Path path = new Path();
        path.moveTo(sx, sy);
        long durationMs;
        String opName;
        if (dist < 18f) {
            durationMs = 60L;
            opName = "tap";
        } else {
            path.lineTo(ex, ey);
            durationMs = 220L;
            opName = "drag";
        }

        GestureDescription.StrokeDescription stroke = new GestureDescription.StrokeDescription(path, 0L, durationMs);
        svc.dispatchGesture(
                new GestureDescription.Builder().addStroke(stroke).build(),
                createGestureCallback(opName),
                null
        );
    }

    public static void handleWheel(int deltaY, int maxW, int maxH) {
        ProjectRAccessibilityService svc = instance;
        if (svc == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.N || deltaY == 0) return;

        float cx = maxW / 2f;
        float cy = maxH / 2f;
        float step = Math.min(350f, Math.max(140f, maxH * 0.25f));
        float toY = deltaY > 0 ? Math.max(20f, cy - step) : Math.min(maxH - 20f, cy + step);

        Path path = new Path();
        path.moveTo(cx, cy);
        path.lineTo(cx, toY);

        GestureDescription.StrokeDescription stroke = new GestureDescription.StrokeDescription(path, 0L, 180L);
        svc.dispatchGesture(
                new GestureDescription.Builder().addStroke(stroke).build(),
                createGestureCallback("wheel"),
                null
        );
    }

    public static boolean performNavAction(String action) {
        ProjectRAccessibilityService svc = instance;
        if (svc == null || action == null) return false;
        String norm = action.trim().toLowerCase(Locale.US);
        switch (norm) {
            case "back":
                return svc.performGlobalAction(GLOBAL_ACTION_BACK);
            case "home":
                return svc.performGlobalAction(GLOBAL_ACTION_HOME);
            case "recents":
                return svc.performGlobalAction(GLOBAL_ACTION_RECENTS);
            case "notifications":
                return svc.performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS);
            case "lock":
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    return svc.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN);
                }
                Log.w(TAG, "GLOBAL_ACTION_LOCK_SCREEN requires API 28+");
                return false;
            default:
                Log.w(TAG, "Unsupported nav_action: " + norm);
                return false;
        }
    }

    public static void handleKeyDown(String key) {
        ProjectRAccessibilityService svc = instance;
        if (svc == null || key == null || key.isEmpty()) return;

        if ("Escape".equalsIgnoreCase(key) || "GoBack".equalsIgnoreCase(key)) {
            svc.performGlobalAction(GLOBAL_ACTION_BACK);
            return;
        }
        if ("Home".equalsIgnoreCase(key)) {
            svc.performGlobalAction(GLOBAL_ACTION_HOME);
            return;
        }

        if ("Backspace".equalsIgnoreCase(key)) {
            AccessibilityNodeInfo editable = findFocusedEditableNode(svc);
            if (editable != null) {
                try {
                    deleteCharInNode(editable);
                } finally {
                    safeRecycle(editable);
                }
            } else {
                svc.performGlobalAction(GLOBAL_ACTION_BACK);
            }
            return;
        }

        if ("Enter".equalsIgnoreCase(key) || "Return".equalsIgnoreCase(key) || "\n".equals(key)) {
            AccessibilityNodeInfo editable = findFocusedEditableNode(svc);
            if (editable != null) {
                try {
                    boolean handled = false;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        handled = editable.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
                    }
                    if (!handled) {
                        insertTextInNode(editable, "\n");
                    }
                } finally {
                    safeRecycle(editable);
                }
            }
            return;
        }

        if (key.length() == 1 && !Character.isISOControl(key.charAt(0))) {
            AccessibilityNodeInfo editable = findFocusedEditableNode(svc);
            if (editable != null) {
                try {
                    insertTextInNode(editable, key);
                } finally {
                    safeRecycle(editable);
                }
            } else {
                Log.d(TAG, "No focused editable node for character input.");
            }
        }
    }

    private static AccessibilityService.GestureResultCallback createGestureCallback(String opName) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return null;
        return new AccessibilityService.GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription gestureDescription) {
                Log.d(TAG, "Gesture completed: " + opName);
            }

            @Override
            public void onCancelled(GestureDescription gestureDescription) {
                Log.w(TAG, "Gesture cancelled: " + opName);
            }
        };
    }

    private static AccessibilityNodeInfo findFocusedEditableNode(AccessibilityService svc) {
        try {
            AccessibilityNodeInfo direct = svc.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (direct != null) {
                if (direct.isEditable()) {
                    return direct;
                }
                safeRecycle(direct);
            }
        } catch (Exception e) {
            Log.w(TAG, "findFocus failed: " + e.getMessage());
        }

        try {
            AccessibilityNodeInfo root = svc.getRootInActiveWindow();
            if (root != null) {
                try {
                    AccessibilityNodeInfo found = findFocusedEditableRecursive(root);
                    if (found != null) return found;
                } finally {
                    safeRecycle(root);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "getRootInActiveWindow search failed: " + e.getMessage());
        }

        try {
            List<AccessibilityWindowInfo> windows = svc.getWindows();
            if (windows != null) {
                for (AccessibilityWindowInfo win : windows) {
                    if (win == null || win.getType() == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                        continue;
                    }
                    AccessibilityNodeInfo root = win.getRoot();
                    if (root != null) {
                        try {
                            AccessibilityNodeInfo found = findFocusedEditableRecursive(root);
                            if (found != null) return found;
                        } finally {
                            safeRecycle(root);
                        }
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "getWindows search failed: " + e.getMessage());
        }
        return null;
    }

    private static AccessibilityNodeInfo findFocusedEditableRecursive(AccessibilityNodeInfo node) {
        if (node == null) return null;
        AccessibilityNodeInfo focus = node.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (focus != null) {
            if (focus.isEditable()) {
                return focus;
            }
            safeRecycle(focus);
        }
        if (node.isFocused() && node.isEditable()) {
            return AccessibilityNodeInfo.obtain(node);
        }
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                try {
                    AccessibilityNodeInfo match = findFocusedEditableRecursive(child);
                    if (match != null) return match;
                } finally {
                    safeRecycle(child);
                }
            }
        }
        return null;
    }

    private static String getEditableText(AccessibilityNodeInfo node) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText()) {
            return "";
        }
        CharSequence cs = node.getText();
        return cs != null ? cs.toString() : "";
    }

    private static void insertTextInNode(AccessibilityNodeInfo node, String textToInsert) {
        String current = getEditableText(node);
        int len = current.length();
        int rawStart = node.getTextSelectionStart();
        int rawEnd = node.getTextSelectionEnd();

        String updated;
        int nextCursor;
        if (rawStart >= 0 && rawEnd >= 0 && rawStart <= len && rawEnd <= len) {
            int start = Math.min(rawStart, rawEnd);
            int end = Math.max(rawStart, rawEnd);
            updated = current.substring(0, start) + textToInsert + current.substring(end);
            nextCursor = start + textToInsert.length();
        } else {
            updated = current + textToInsert;
            nextCursor = updated.length();
        }

        applyNodeText(node, updated, nextCursor);
    }

    private static void deleteCharInNode(AccessibilityNodeInfo node) {
        String current = getEditableText(node);
        int len = current.length();
        if (len == 0) return;

        int rawStart = node.getTextSelectionStart();
        int rawEnd = node.getTextSelectionEnd();

        String updated;
        int nextCursor;
        if (rawStart >= 0 && rawEnd >= 0 && rawStart <= len && rawEnd <= len) {
            int start = Math.min(rawStart, rawEnd);
            int end = Math.max(rawStart, rawEnd);
            if (start != end) {
                updated = current.substring(0, start) + current.substring(end);
                nextCursor = start;
            } else if (start > 0) {
                updated = current.substring(0, start - 1) + current.substring(start);
                nextCursor = start - 1;
            } else {
                return;
            }
        } else {
            updated = current.substring(0, len - 1);
            nextCursor = updated.length();
        }

        applyNodeText(node, updated, nextCursor);
    }

    private static void applyNodeText(AccessibilityNodeInfo node, String newText, int cursorPos) {
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, newText);
        boolean ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        if (ok && cursorPos >= 0) {
            Bundle sel = new Bundle();
            sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursorPos);
            sel.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursorPos);
            node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, sel);
        }
    }

    private static void safeRecycle(AccessibilityNodeInfo node) {
        if (node != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                node.recycle();
            } catch (Exception ignored) {}
        }
    }

    private static float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }
}
