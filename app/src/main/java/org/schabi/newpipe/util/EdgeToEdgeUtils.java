/*
 * SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.util;

import android.app.Activity;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;

import org.schabi.newpipe.R;

/**
 * Small helpers for the Android 15+ edge-to-edge world (the app's minSdk is 35, so the window is
 * always laid out behind the system bars and no SDK version checks are needed).
 *
 * <p>All helpers only add the system bar / display cutout insets. IME insets are handled
 * separately by the screens that contain text input, because only those need them.</p>
 */
public final class EdgeToEdgeUtils {
    private EdgeToEdgeUtils() {
        // Utility class.
    }

    /**
     * Types whose insets are added by the helpers of this class: the system bars and the
     * display cutout. Note that {@code displayCutout()} is needed for devices where the cutout
     * is not covered by a system bar.
     *
     * @return the combined system bar and cutout inset types
     */
    private static int contentInsetTypes() {
        return WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout();
    }

    /**
     * Opts the activity's window into edge-to-edge layout: the content is drawn behind the
     * status bar, the navigation bar and the display cutout, and the activity is responsible for
     * applying the corresponding insets to its views (see the helpers below).
     *
     * @param activity the activity whose window should be laid out edge-to-edge
     */
    public static void enableEdgeToEdge(@NonNull final Activity activity) {
        WindowCompat.setDecorFitsSystemWindows(activity.getWindow(), false);
    }

    /**
     * Applies the system bars and display cutout insets as padding to the given view, preserving
     * the padding the view already has. The view's background still extends behind the system
     * bars (padding is inside the view), so this is the right tool for content containers whose
     * background must stay edge-to-edge.
     *
     * <p>The insets are consumed, so children of the view do not apply them a second time.</p>
     *
     * @param view the view to pad
     */
    public static void applySystemBarPadding(@NonNull final View view) {
        applySystemBarPadding(view, true);
    }

    /**
     * Applies the system bars and display cutout insets as padding to the given view, preserving
     * the padding the view already has. The insets are consumed.
     *
     * @param view          the view to pad
     * @param includeBottom whether the bottom inset should be added as bottom padding
     */
    public static void applySystemBarPadding(@NonNull final View view,
                                             final boolean includeBottom) {
        final int initialLeft = view.getPaddingLeft();
        final int initialTop = view.getPaddingTop();
        final int initialRight = view.getPaddingRight();
        final int initialBottom = view.getPaddingBottom();

        ViewCompat.setOnApplyWindowInsetsListener(view, (v, windowInsets) -> {
            final Insets insets = windowInsets.getInsets(contentInsetTypes());
            final int bottom = includeBottom
                    ? insets.bottom + getExtraBottomPadding(v)
                    : 0;
            v.setPadding(initialLeft + insets.left,
                    initialTop + insets.top,
                    initialRight + insets.right,
                    initialBottom + bottom);
            return WindowInsetsCompat.CONSUMED;
        });
        ViewCompat.requestApplyInsets(view);
    }

    /**
     * Applies the system bars and display cutout insets as padding to the given view, and uses
     * the IME inset for the bottom padding while the soft keyboard is visible (whichever is
     * larger). The view's background still extends behind the system bars.
     *
     * <p>Use this for screens with text input whose content should stay above the keyboard.
     * The insets are consumed, so children of the view do not apply them a second time.</p>
     *
     * @param view the view to pad
     */
    public static void applySystemBarAndImePadding(@NonNull final View view) {
        final int initialLeft = view.getPaddingLeft();
        final int initialTop = view.getPaddingTop();
        final int initialRight = view.getPaddingRight();
        final int initialBottom = view.getPaddingBottom();

        ViewCompat.setOnApplyWindowInsetsListener(view, (v, windowInsets) -> {
            final Insets insets = windowInsets.getInsets(contentInsetTypes());
            final Insets ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime());
            final int bottom = Math.max(insets.bottom, ime.bottom) + getExtraBottomPadding(v);
            v.setPadding(initialLeft + insets.left,
                    initialTop + insets.top,
                    initialRight + insets.right,
                    initialBottom + bottom);
            return WindowInsetsCompat.CONSUMED;
        });
        ViewCompat.requestApplyInsets(view);
    }

    /**
     * Returns the extra bottom padding that was set with {@link #setExtraBottomPadding(View, int)}.
     *
     * @param view the view to read the value from
     * @return the extra bottom padding in pixels, or 0 if none was set
     */
    public static int getExtraBottomPadding(@NonNull final View view) {
        final Object tag = view.getTag(R.id.edge_to_edge_extra_bottom_padding);
        return tag instanceof Integer ? (Integer) tag : 0;
    }

    /**
     * Sets an extra bottom padding (in addition to the bottom system bar inset) that is applied
     * by {@link #applySystemBarPadding(View)} and by the main activity's content inset listener.
     * This is used to reserve the space of the mini player above the navigation bar without
     * overwriting the system bar inset.
     *
     * @param view          the view whose extra bottom padding should be changed
     * @param extraBottomPx the extra bottom padding in pixels
     */
    public static void setExtraBottomPadding(@NonNull final View view, final int extraBottomPx) {
        view.setTag(R.id.edge_to_edge_extra_bottom_padding, extraBottomPx);
        ViewCompat.requestApplyInsets(view);
    }

    /**
     * Returns the current bottom inset of the system bars and the display cutout for the given
     * activity's window. Returns 0 when the window insets are not available yet.
     *
     * @param activity the activity whose window insets should be read
     * @return the bottom inset in pixels
     */
    public static int getSystemBarBottomInset(@NonNull final Activity activity) {
        final WindowInsetsCompat windowInsets =
                ViewCompat.getRootWindowInsets(activity.getWindow().getDecorView());
        if (windowInsets == null) {
            return 0;
        }
        return windowInsets.getInsets(contentInsetTypes()).bottom;
    }
}
