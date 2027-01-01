package uz.paradoks.gram;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.view.Window;
import android.view.WindowManager;

import androidx.core.graphics.ColorUtils;

import org.telegram.messenger.ApplicationLoader;

/** Per-section Liquid Glass switches (everything except message bubbles) and the shared glass surface. */
public final class ParadoksGlassSections {

    public static final String MENUS = "menus";
    public static final String SIDE_MENU = "side_menu";
    public static final String SETTINGS = "settings";
    public static final String DATE_PICKER = "date_picker";
    public static final String CHAT_LIST = "chat_list";
    public static final String PROFILE = "profile";

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("paradoks_glass_sections", Context.MODE_PRIVATE);
    }

    public static boolean isOn(String section) {
        return prefs().getBoolean(section, false);
    }

    public static void set(String section, boolean on) {
        prefs().edit().putBoolean(section, on).apply();
    }

    /** Translucent surface with a light rim. Kept fairly opaque so text stays readable. */
    public static GradientDrawable surface(int baseColor, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(ColorUtils.setAlphaComponent(baseColor, 0xC0));
        d.setCornerRadius(dp(radiusDp));
        d.setStroke(Math.max(1, dp(1)), 0x40FFFFFF);
        return d;
    }

    /** Real blur of what is behind a dialog window (Android 12+; older versions keep the translucent surface). */
    public static void blurBehind(Window window) {
        if (window == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return;
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND);
        WindowManager.LayoutParams params = window.getAttributes();
        params.setBlurBehindRadius(dp(24));
        window.setAttributes(params);
    }
}
