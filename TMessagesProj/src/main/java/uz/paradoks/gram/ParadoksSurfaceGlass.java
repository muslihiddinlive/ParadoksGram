package uz.paradoks.gram;

import android.content.Context;
import android.os.Build;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.LiteMode;

/** Translucent + blurred background for menus, dialogs and bottom sheets while Liquid Glass is on. */
public final class ParadoksSurfaceGlass {

    /** Without a real blur, text becomes unreadable above this. */
    private static final int MAX_WITHOUT_BLUR = 35;

    public static boolean active() {
        return ParadoksGlassSections.active(ParadoksGlassSections.MENUS);
    }

    public static boolean canBlur() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return false;
        }
        WindowManager wm = (WindowManager) ApplicationLoader.applicationContext.getSystemService(Context.WINDOW_SERVICE);
        return wm != null && wm.isCrossWindowBlurEnabled();
    }

    /** Background alpha, 0..255. */
    public static int alpha() {
        if (!active()) {
            return 255;
        }
        int t = ParadoksConfig.glassTransparency();
        if (!canBlur()) {
            t = Math.min(t, MAX_WITHOUT_BLUR);
        }
        return Math.round(255 * (100 - t) / 100f);
    }

    public static void blurBehind(Window window) {
        if (window == null || !active() || !canBlur() || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return;
        }
        WindowManager.LayoutParams params = window.getAttributes();
        params.flags |= WindowManager.LayoutParams.FLAG_BLUR_BEHIND;
        params.setBlurBehindRadius(AndroidUtilities.dp(16));
        window.setAttributes(params);
    }

    /** Same for a PopupWindow, which has no Window object. */
    public static void blurBehind(View content) {
        if (content == null || !active() || !canBlur() || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return;
        }
        View root = content.getRootView();
        ViewGroup.LayoutParams lp = root.getLayoutParams();
        if (!(lp instanceof WindowManager.LayoutParams)) {
            return;
        }
        WindowManager.LayoutParams params = (WindowManager.LayoutParams) lp;
        params.flags |= WindowManager.LayoutParams.FLAG_BLUR_BEHIND;
        params.setBlurBehindRadius(AndroidUtilities.dp(16));
        WindowManager wm = (WindowManager) content.getContext().getSystemService(Context.WINDOW_SERVICE);
        try {
            wm.updateViewLayout(root, params);
        } catch (Exception e) {
            org.telegram.messenger.FileLog.e(e);
        }
    }
}
